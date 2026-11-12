package ru.kubsu.payments.adapter.postgres;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import ru.kubsu.payments.application.port.OutboxEvent;
import ru.kubsu.payments.application.port.TransferStore;
import ru.kubsu.payments.domain.FraudDecisionSource;
import ru.kubsu.payments.domain.RejectReason;
import ru.kubsu.payments.domain.StatusChange;
import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.domain.TransferStatus;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Хранилище переводов на PostgreSQL через обычный SQL.
 *
 * Ключевые приёмы, ради которых не взят ORM:
 * <ul>
 *   <li>{@code INSERT ... ON CONFLICT DO NOTHING} — идемпотентное создание без гонок;</li>
 *   <li>{@code FOR UPDATE SKIP LOCKED} — несколько подов разбирают очередь,
 *       не мешая друг другу и не беря одну строку дважды;</li>
 *   <li>{@code UPDATE ... WHERE version = ?} — оптимистическая блокировка:
 *       сохранение проходит, только если строку никто не изменил после нас.</li>
 * </ul>
 *
 * Время храним в timestamptz, в Java передаём как OffsetDateTime в UTC:
 * драйвер PostgreSQL умеет работать с OffsetDateTime, а с Instant напрямую — нет.
 */
@Repository
public class PostgresTransferStore implements TransferStore {

    /** Терминальные статусы для SQL. Должны совпадать с TransferStatus.isTerminal(). */
    private static final String TERMINAL = "('COMPLETED', 'REJECTED', 'REFUNDED')";

    private static final String COLUMNS = """
            id, user_id, idempotency_key, request_hash, from_account_id, to_account_id, amount,
            status, reject_reason, fraud_decision_source, outcome_unknown, attempts,
            next_attempt_at, deadline_at, version, created_at, updated_at, finished_at
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public PostgresTransferStore(NamedParameterJdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @Override
    public CreateResult createIfAbsent(Transfer t) {
        // Если перевод с такой парой (user_id, idempotency_key) уже есть,
        // INSERT ничего не сделает и вернёт 0 строк. Даже при одновременных запросах:
        // второй INSERT дождётся фиксации первого и увидит конфликт.
        int inserted = jdbc.update("""
                INSERT INTO transfers (id, user_id, idempotency_key, request_hash,
                                       from_account_id, to_account_id, amount, status,
                                       outcome_unknown, attempts, next_attempt_at, deadline_at,
                                       version, created_at, updated_at)
                VALUES (:id, :userId, :idempotencyKey, :requestHash,
                        :fromAccountId, :toAccountId, :amount, :status,
                        false, 0, :nextAttemptAt, :deadlineAt,
                        0, :createdAt, :updatedAt)
                ON CONFLICT (user_id, idempotency_key) DO NOTHING
                """, new MapSqlParameterSource()
                .addValue("id", t.getId())
                .addValue("userId", t.getUserId())
                .addValue("idempotencyKey", t.getIdempotencyKey())
                .addValue("requestHash", t.getRequestHash())
                .addValue("fromAccountId", t.getFromAccountId())
                .addValue("toAccountId", t.getToAccountId())
                .addValue("amount", t.getAmount())
                .addValue("status", t.getStatus().name())
                .addValue("nextAttemptAt", ts(t.getNextAttemptAt()))
                .addValue("deadlineAt", ts(t.getDeadlineAt()))
                .addValue("createdAt", ts(t.getCreatedAt()))
                .addValue("updatedAt", ts(t.getUpdatedAt())));

        if (inserted == 1) {
            return new CreateResult(t, true);
        }
        Transfer existing = jdbc.queryForObject(
                "SELECT " + COLUMNS + " FROM transfers WHERE user_id = :userId AND idempotency_key = :key",
                new MapSqlParameterSource()
                        .addValue("userId", t.getUserId())
                        .addValue("key", t.getIdempotencyKey()),
                ROW_MAPPER);
        return new CreateResult(existing, false);
    }

    @Override
    public Optional<Transfer> findByIdAndUser(UUID id, UUID userId) {
        List<Transfer> rows = jdbc.query(
                "SELECT " + COLUMNS + " FROM transfers WHERE id = :id AND user_id = :userId",
                new MapSqlParameterSource().addValue("id", id).addValue("userId", userId),
                ROW_MAPPER);
        return rows.stream().findFirst();
    }

    @Override
    public List<Transfer> claimDue(int limit, Instant now, Instant leaseUntil, String owner) {
        // Внутренний SELECT находит подходящие строки и блокирует их (FOR UPDATE).
        // RETURNING без префикса t. — в UPDATE имена колонок относятся к обновляемой таблице.
        // SKIP LOCKED: строки, уже заблокированные другим подом в этот момент, пропускаются,
        // а не ждут. Внешний UPDATE ставит аренду и возвращает обновлённые строки.
        // Всё это один оператор, то есть одна атомарная транзакция.
        return jdbc.query("""
                UPDATE transfers t
                   SET locked_by = :owner,
                       locked_until = :leaseUntil,
                       version = t.version + 1
                 WHERE t.id IN (
                        SELECT id FROM transfers
                         WHERE status NOT IN %s
                           AND next_attempt_at <= :now
                           AND (locked_until IS NULL OR locked_until < :now)
                         ORDER BY next_attempt_at
                         LIMIT :limit
                         FOR UPDATE SKIP LOCKED)
                RETURNING %s
                """.formatted(TERMINAL, COLUMNS),
                new MapSqlParameterSource()
                        .addValue("owner", owner)
                        .addValue("leaseUntil", ts(leaseUntil))
                        .addValue("now", ts(now))
                        .addValue("limit", limit),
                ROW_MAPPER);
    }

    @Override
    public Optional<Transfer> claimById(UUID id, Instant now, Instant leaseUntil, String owner) {
        List<Transfer> rows = jdbc.query("""
                UPDATE transfers t
                   SET locked_by = :owner,
                       locked_until = :leaseUntil,
                       version = t.version + 1
                 WHERE t.id = :id
                   AND t.status NOT IN %s
                   AND (t.locked_until IS NULL OR t.locked_until < :now)
                RETURNING %s
                """.formatted(TERMINAL, COLUMNS),
                new MapSqlParameterSource()
                        .addValue("id", id)
                        .addValue("owner", owner)
                        .addValue("leaseUntil", ts(leaseUntil))
                        .addValue("now", ts(now)),
                ROW_MAPPER);
        return rows.stream().findFirst();
    }

    @Override
    public boolean save(Transfer t, StatusChange change, OutboxEvent event, Instant leaseUntil) {
        // Три записи в одной транзакции: либо все, либо ни одной.
        Boolean saved = tx.execute(status -> {
            int updated = jdbc.update("""
                    UPDATE transfers
                       SET status = :status,
                           reject_reason = :reason,
                           fraud_decision_source = :fraudSource,
                           outcome_unknown = :outcomeUnknown,
                           attempts = :attempts,
                           next_attempt_at = :nextAttemptAt,
                           updated_at = :updatedAt,
                           finished_at = :finishedAt,
                           locked_until = :leaseUntil,
                           -- аренду сняли — стираем и владельца; продлили — оставляем
                           locked_by = CASE WHEN CAST(:leaseUntil AS timestamptz) IS NULL
                                            THEN NULL ELSE locked_by END,
                           version = version + 1
                     WHERE id = :id AND version = :version
                    """, new MapSqlParameterSource()
                    .addValue("id", t.getId())
                    .addValue("version", t.getVersion())
                    .addValue("status", t.getStatus().name())
                    .addValue("reason", t.getReason() == null ? null : t.getReason().name(), Types.VARCHAR)
                    .addValue("fraudSource", t.getFraudDecisionSource() == null
                            ? null : t.getFraudDecisionSource().name(), Types.VARCHAR)
                    .addValue("outcomeUnknown", t.isOutcomeUnknown())
                    .addValue("attempts", t.getAttempts())
                    .addValue("nextAttemptAt", ts(t.getNextAttemptAt()))
                    .addValue("updatedAt", ts(t.getUpdatedAt()))
                    .addValue("finishedAt", ts(t.getFinishedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                    .addValue("leaseUntil", ts(leaseUntil), Types.TIMESTAMP_WITH_TIMEZONE));

            if (updated == 0) {
                // Версия не совпала: строку изменили после того, как мы её прочитали.
                return false;
            }
            if (change != null) {
                insertHistory(change);
            }
            if (event != null) {
                insertOutbox(event);
            }
            return true;
        });
        if (Boolean.TRUE.equals(saved)) {
            t.incrementVersion();   // в БД версия выросла, синхронизируем объект
            return true;
        }
        return false;
    }

    private void insertHistory(StatusChange change) {
        jdbc.update("""
                INSERT INTO transfer_history (id, transfer_id, from_status, to_status, reason, created_at)
                VALUES (:id, :transferId, :from, :to, :reason, :at)
                """, new MapSqlParameterSource()
                .addValue("id", UUID.randomUUID())
                .addValue("transferId", change.transferId())
                .addValue("from", change.from().name())
                .addValue("to", change.to().name())
                .addValue("reason", change.reason() == null ? null : change.reason().name(), Types.VARCHAR)
                .addValue("at", ts(change.at())));
    }

    private void insertOutbox(OutboxEvent event) {
        // ON CONFLICT: id события детерминирован, повторная вставка того же события
        // молча игнорируется.
        jdbc.update("""
                INSERT INTO outbox (id, aggregate_id, event_type, routing_key, payload, created_at)
                VALUES (:id, :aggregateId, :eventType, :routingKey, CAST(:payload AS jsonb), :createdAt)
                ON CONFLICT (id) DO NOTHING
                """, new MapSqlParameterSource()
                .addValue("id", event.id())
                .addValue("aggregateId", event.aggregateId())
                .addValue("eventType", event.eventType())
                .addValue("routingKey", event.routingKey())
                .addValue("payload", event.payload())
                .addValue("createdAt", ts(event.createdAt())));
    }

    @Override
    public void releaseLease(UUID id, long version) {
        jdbc.update("""
                UPDATE transfers SET locked_by = NULL, locked_until = NULL
                 WHERE id = :id AND version = :version
                """, new MapSqlParameterSource().addValue("id", id).addValue("version", version));
    }

    @Override
    public long countInProgress() {
        Long count = jdbc.getJdbcTemplate().queryForObject(
                "SELECT count(*) FROM transfers WHERE status NOT IN " + TERMINAL, Long.class);
        return count == null ? 0 : count;
    }

    @Override
    public long countOverdue(Instant now) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM transfers WHERE status NOT IN " + TERMINAL + " AND deadline_at < :now",
                new MapSqlParameterSource().addValue("now", ts(now)), Long.class);
        return count == null ? 0 : count;
    }

    // ------------------------------------------------------------------

    private static OffsetDateTime ts(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** Строка таблицы -> доменный объект. */
    private static final RowMapper<Transfer> ROW_MAPPER = (rs, rowNum) -> {
        String reason = rs.getString("reject_reason");
        String fraudSource = rs.getString("fraud_decision_source");
        return new Transfer(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getObject("idempotency_key", UUID.class),
                rs.getString("request_hash"),
                rs.getObject("from_account_id", UUID.class),
                rs.getObject("to_account_id", UUID.class),
                rs.getLong("amount"),
                TransferStatus.valueOf(rs.getString("status")),
                reason == null ? null : RejectReason.valueOf(reason),
                fraudSource == null ? null : FraudDecisionSource.valueOf(fraudSource),
                rs.getBoolean("outcome_unknown"),
                rs.getInt("attempts"),
                instant(rs, "next_attempt_at"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"),
                instant(rs, "deadline_at"),
                instant(rs, "finished_at"),
                rs.getLong("version"));
    };
}
