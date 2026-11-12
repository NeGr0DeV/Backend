package ru.kubsu.payments.support;

import ru.kubsu.payments.application.port.OutboxEvent;
import ru.kubsu.payments.application.port.TransferStore;
import ru.kubsu.payments.domain.StatusChange;
import ru.kubsu.payments.domain.Transfer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Хранилище переводов в памяти для unit-тестов.
 *
 * Ведёт себя как настоящее в главном: хранит копии (а не сами объекты),
 * проверяет версию при сохранении, пишет историю и outbox.
 * Так тест оркестратора проверяет и логику оптимистической блокировки.
 */
public class InMemoryTransferStore implements TransferStore {

    private final Map<UUID, Transfer> rows = new HashMap<>();
    private final Map<UUID, Instant> leases = new HashMap<>();
    public final List<StatusChange> history = new ArrayList<>();
    public final List<OutboxEvent> outbox = new ArrayList<>();
    public int releaseCalls;

    /** Положить перевод «в БД» и вернуть рабочую копию, как после чтения. */
    public Transfer put(Transfer transfer) {
        rows.put(transfer.getId(), copy(transfer));
        return copy(transfer);
    }

    /** Актуальное состояние «в БД». */
    public Transfer get(UUID id) {
        return copy(rows.get(id));
    }

    /** Имитирует изменение строки другим подом: версия в БД уходит вперёд. */
    public void bumpVersion(UUID id) {
        Transfer stored = rows.get(id);
        stored.incrementVersion();
    }

    @Override
    public CreateResult createIfAbsent(Transfer transfer) {
        for (Transfer t : rows.values()) {
            if (t.getUserId().equals(transfer.getUserId())
                    && t.getIdempotencyKey().equals(transfer.getIdempotencyKey())) {
                return new CreateResult(copy(t), false);
            }
        }
        put(transfer);
        return new CreateResult(transfer, true);
    }

    @Override
    public Optional<Transfer> findByIdAndUser(UUID id, UUID userId) {
        Transfer t = rows.get(id);
        return t != null && t.getUserId().equals(userId) ? Optional.of(copy(t)) : Optional.empty();
    }

    @Override
    public List<Transfer> claimDue(int limit, Instant now, Instant leaseUntil, String owner) {
        return rows.values().stream()
                .filter(t -> !t.getStatus().isTerminal())
                .filter(t -> !t.getNextAttemptAt().isAfter(now))
                .limit(limit)
                .map(t -> {
                    t.incrementVersion();
                    leases.put(t.getId(), leaseUntil);
                    return copy(t);
                })
                .toList();
    }

    @Override
    public Optional<Transfer> claimById(UUID id, Instant now, Instant leaseUntil, String owner) {
        Transfer t = rows.get(id);
        if (t == null || t.getStatus().isTerminal()) {
            return Optional.empty();
        }
        t.incrementVersion();
        leases.put(id, leaseUntil);
        return Optional.of(copy(t));
    }

    @Override
    public boolean save(Transfer transfer, StatusChange change, OutboxEvent event, Instant leaseUntil) {
        Transfer stored = rows.get(transfer.getId());
        if (stored.getVersion() != transfer.getVersion()) {
            return false;
        }
        transfer.incrementVersion();
        rows.put(transfer.getId(), copy(transfer));
        leases.put(transfer.getId(), leaseUntil);
        if (change != null) {
            history.add(change);
        }
        if (event != null) {
            outbox.add(event);
        }
        return true;
    }

    @Override
    public void releaseLease(UUID id, long version) {
        releaseCalls++;
        leases.remove(id);
    }

    @Override
    public long countInProgress() {
        return rows.values().stream().filter(t -> !t.getStatus().isTerminal()).count();
    }

    @Override
    public long countOverdue(Instant now) {
        return rows.values().stream()
                .filter(t -> !t.getStatus().isTerminal() && t.isDeadlineExceeded(now))
                .count();
    }

    public Instant leaseOf(UUID id) {
        return leases.get(id);
    }

    public static Transfer copy(Transfer t) {
        return new Transfer(t.getId(), t.getUserId(), t.getIdempotencyKey(), t.getRequestHash(),
                t.getFromAccountId(), t.getToAccountId(), t.getAmount(), t.getStatus(), t.getReason(),
                t.getFraudDecisionSource(), t.isOutcomeUnknown(), t.getAttempts(), t.getNextAttemptAt(),
                t.getCreatedAt(), t.getUpdatedAt(), t.getDeadlineAt(), t.getFinishedAt(), t.getVersion());
    }
}
