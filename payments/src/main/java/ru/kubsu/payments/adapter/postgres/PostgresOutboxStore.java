package ru.kubsu.payments.adapter.postgres;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import ru.kubsu.payments.application.port.OutboxEvent;
import ru.kubsu.payments.application.port.OutboxStore;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Таблица outbox в PostgreSQL.
 */
@Repository
public class PostgresOutboxStore implements OutboxStore {

    private static final Logger log = LoggerFactory.getLogger(PostgresOutboxStore.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public PostgresOutboxStore(NamedParameterJdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    @Override
    public int publishBatch(int limit, Consumer<OutboxEvent> publisher) {
        Integer published = tx.execute(status -> {
            // Блокируем пачку строк до конца транзакции. Другой под с SKIP LOCKED
            // эти строки не увидит и возьмёт следующие: одно событие не отправляется
            // двумя подами одновременно.
            List<OutboxEvent> batch = jdbc.query("""
                    SELECT id, aggregate_id, event_type, routing_key,
                           CAST(payload AS text) AS payload, created_at
                      FROM outbox
                     WHERE published_at IS NULL
                     ORDER BY created_at
                     LIMIT :limit
                     FOR UPDATE SKIP LOCKED
                    """, new MapSqlParameterSource("limit", limit), ROW_MAPPER);

            List<UUID> sent = new ArrayList<>();
            for (OutboxEvent event : batch) {
                try {
                    publisher.accept(event);
                    sent.add(event.id());
                } catch (RuntimeException e) {
                    // Брокер недоступен. Останавливаемся: остальные события
                    // всё равно не уйдут. Отправленные до этого пометим ниже.
                    log.warn("Не удалось отправить событие {} в брокер: {}", event.id(), e.getMessage());
                    break;
                }
            }
            if (!sent.isEmpty()) {
                // IN (:ids) — Spring сам развернёт список в (?, ?, ...)
                jdbc.update("UPDATE outbox SET published_at = now() WHERE id IN (:ids)",
                        new MapSqlParameterSource("ids", sent));
            }
            return sent.size();
        });
        return published == null ? 0 : published;
    }

    @Override
    public long countPending() {
        Long count = jdbc.getJdbcTemplate().queryForObject(
                "SELECT count(*) FROM outbox WHERE published_at IS NULL", Long.class);
        return count == null ? 0 : count;
    }

    @Override
    public int deletePublishedBefore(Instant threshold) {
        return jdbc.update("DELETE FROM outbox WHERE published_at < :threshold",
                new MapSqlParameterSource("threshold", threshold.atOffset(ZoneOffset.UTC)));
    }

    private static final RowMapper<OutboxEvent> ROW_MAPPER = (rs, rowNum) -> new OutboxEvent(
            rs.getObject("id", UUID.class),
            rs.getObject("aggregate_id", UUID.class),
            rs.getString("event_type"),
            rs.getString("routing_key"),
            rs.getString("payload"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant());
}
