package ru.kubsu.payments.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Перевод — главная сущность сервиса.
 *
 * Класс намеренно не знает ни про БД, ни про HTTP: только данные и правила
 * изменения состояния. Благодаря этому его легко тестировать обычными unit-тестами.
 *
 * Деньги храним в копейках в {@code long}. Никаких double/float для денег:
 * 0.1 + 0.2 в двоичной арифметике не равно 0.3.
 */
public class Transfer {

    private final UUID id;
    private final UUID userId;
    /** Ключ идемпотентности от клиента: повторный POST с тем же ключом вернёт этот же перевод. */
    private final UUID idempotencyKey;
    /** Хэш тела запроса: ловим ситуацию «тот же ключ, но другие данные». */
    private final String requestHash;
    private final UUID fromAccountId;
    private final UUID toAccountId;
    private final long amount;
    private final Instant createdAt;
    /** Предельное время обработки: после него ещё не списанный перевод отменяется. */
    private final Instant deadlineAt;

    private TransferStatus status;
    /** Причина отказа или возврата. Заполняется при уходе в CANCELLING/REJECTED/REFUNDING. */
    private RejectReason reason;
    private FraudDecisionSource fraudDecisionSource;
    /**
     * true, если последний изменяющий вызов в accounts закончился без ответа
     * (таймаут, обрыв). Тогда перед повтором мы обязаны спросить у accounts,
     * чем на самом деле закончилась операция.
     */
    private boolean outcomeUnknown;
    /** Сколько раз подряд не удалось выполнить текущий шаг (для экспоненциальной паузы). */
    private int attempts;
    /** Не раньше этого времени воркер возьмёт перевод в работу. */
    private Instant nextAttemptAt;
    private Instant updatedAt;
    private Instant finishedAt;
    /** Версия строки в БД для оптимистической блокировки. */
    private long version;

    /**
     * Полный конструктор. Используется репозиторием при чтении из БД
     * и фабричным методом {@link #create}.
     */
    public Transfer(UUID id, UUID userId, UUID idempotencyKey, String requestHash,
                    UUID fromAccountId, UUID toAccountId, long amount,
                    TransferStatus status, RejectReason reason, FraudDecisionSource fraudDecisionSource,
                    boolean outcomeUnknown, int attempts, Instant nextAttemptAt,
                    Instant createdAt, Instant updatedAt, Instant deadlineAt, Instant finishedAt,
                    long version) {
        this.id = Objects.requireNonNull(id);
        this.userId = Objects.requireNonNull(userId);
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey);
        this.requestHash = Objects.requireNonNull(requestHash);
        this.fromAccountId = Objects.requireNonNull(fromAccountId);
        this.toAccountId = Objects.requireNonNull(toAccountId);
        this.amount = amount;
        this.status = Objects.requireNonNull(status);
        this.reason = reason;
        this.fraudDecisionSource = fraudDecisionSource;
        this.outcomeUnknown = outcomeUnknown;
        this.attempts = attempts;
        this.nextAttemptAt = Objects.requireNonNull(nextAttemptAt);
        this.createdAt = Objects.requireNonNull(createdAt);
        this.updatedAt = Objects.requireNonNull(updatedAt);
        this.deadlineAt = Objects.requireNonNull(deadlineAt);
        this.finishedAt = finishedAt;
        this.version = version;
    }

    /**
     * Создаёт новый перевод в состоянии CREATED.
     * Проверки «сам себе» и «сумма больше нуля» делаем здесь: это инварианты
     * самого перевода, им не нужны внешние сервисы.
     */
    public static Transfer create(UUID id, UUID userId, UUID idempotencyKey, String requestHash,
                                  UUID fromAccountId, UUID toAccountId, long amount,
                                  Instant now, Instant deadlineAt) {
        if (amount <= 0) {
            throw new IllegalArgumentException("Сумма перевода должна быть больше нуля");
        }
        if (fromAccountId.equals(toAccountId)) {
            throw new IllegalArgumentException("Нельзя переводить на тот же счёт");
        }
        return new Transfer(id, userId, idempotencyKey, requestHash, fromAccountId, toAccountId, amount,
                TransferStatus.CREATED, null, null, false, 0, now, now, now, deadlineAt, null, 0);
    }

    /**
     * Единственный способ поменять состояние.
     * Проверяет переход по таблице стейт-машины и сбрасывает счётчик попыток:
     * новый шаг начинается «с чистого листа».
     *
     * @param reason причина (для отказа/отмены/возврата); null, если причины нет
     * @return описание перехода, его кладём в историю переводов
     */
    public StatusChange transitionTo(TransferStatus next, RejectReason reason, Instant now) {
        if (!status.canTransitionTo(next)) {
            throw new IllegalTransitionException(status, next);
        }
        TransferStatus previous = this.status;
        this.status = next;
        if (reason != null) {
            this.reason = reason;
        }
        this.attempts = 0;
        this.outcomeUnknown = false;
        this.nextAttemptAt = now;   // следующий шаг можно делать сразу
        this.updatedAt = now;
        if (next.isTerminal()) {
            this.finishedAt = now;
        }
        return new StatusChange(id, previous, next, this.reason, now);
    }

    /**
     * Текущий шаг не удался (сервис недоступен). Остаёмся в том же состоянии,
     * запоминаем, когда пробовать снова.
     *
     * @param outcomeUnknown true — запрос мог дойти до accounts, ответа мы не знаем
     */
    public void scheduleRetry(Instant nextAttemptAt, boolean outcomeUnknown, Instant now) {
        this.attempts++;
        this.nextAttemptAt = nextAttemptAt;
        this.outcomeUnknown = outcomeUnknown;
        this.updatedAt = now;
    }

    /** Истёк ли предельный срок обработки. */
    public boolean isDeadlineExceeded(Instant now) {
        return now.isAfter(deadlineAt);
    }

    public void recordFraudDecisionSource(FraudDecisionSource source) {
        this.fraudDecisionSource = source;
    }

    /** Репозиторий вызывает после успешного сохранения: версия в БД выросла на 1. */
    public void incrementVersion() {
        this.version++;
    }

    // ---------- геттеры ----------

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public UUID getIdempotencyKey() { return idempotencyKey; }
    public String getRequestHash() { return requestHash; }
    public UUID getFromAccountId() { return fromAccountId; }
    public UUID getToAccountId() { return toAccountId; }
    public long getAmount() { return amount; }
    public TransferStatus getStatus() { return status; }
    public RejectReason getReason() { return reason; }
    public FraudDecisionSource getFraudDecisionSource() { return fraudDecisionSource; }
    public boolean isOutcomeUnknown() { return outcomeUnknown; }
    public int getAttempts() { return attempts; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getDeadlineAt() { return deadlineAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public long getVersion() { return version; }
}
