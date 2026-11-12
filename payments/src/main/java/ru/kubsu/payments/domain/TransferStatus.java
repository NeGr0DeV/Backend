package ru.kubsu.payments.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Состояния перевода — это узлы стейт-машины.
 *
 * <pre>
 *  CREATED ──► RESERVED ──► APPROVED ──► DEBITED ──► COMPLETED
 *     │           │            │            │
 *     │           ▼            │            ▼
 *     ├──────► CANCELLING ◄────┘        REFUNDING ──► REFUNDED
 *     │           │    └───────────────────►┘
 *     ▼           ▼
 *  REJECTED ◄─────┘
 * </pre>
 *
 * Смысл состояний:
 * <ul>
 *   <li>CREATED    — перевод принят, деньги ещё не трогали;</li>
 *   <li>RESERVED   — сумма зарезервирована на счёте отправителя;</li>
 *   <li>APPROVED   — антифрод разрешил перевод;</li>
 *   <li>DEBITED    — резерв подтверждён, деньги списаны у отправителя;</li>
 *   <li>COMPLETED  — деньги зачислены получателю (успех);</li>
 *   <li>CANCELLING — отменяем резерв, после чего перевод будет отклонён;</li>
 *   <li>REJECTED   — перевод отклонён, деньги отправителя не списаны;</li>
 *   <li>REFUNDING  — зачисление не удалось, возвращаем деньги отправителю;</li>
 *   <li>REFUNDED   — деньги вернулись отправителю.</li>
 * </ul>
 *
 * Важное правило: после DEBITED перевод нельзя «просто отклонить», ведь деньги уже ушли
 * со счёта. Из DEBITED есть только два пути: дозачислить (COMPLETED) или вернуть (REFUNDED).
 */
public enum TransferStatus {
    CREATED,
    RESERVED,
    APPROVED,
    DEBITED,
    COMPLETED,
    CANCELLING,
    REJECTED,
    REFUNDING,
    REFUNDED;

    /**
     * Таблица разрешённых переходов. Всё, чего здесь нет, запрещено.
     * Хранится в одном месте, поэтому стейт-машину легко прочитать и протестировать.
     */
    private static final Map<TransferStatus, Set<TransferStatus>> ALLOWED = Map.of(
            // CREATED -> REJECTED: счета не прошли проверку или резерв отклонён,
            // денег не трогали, отменять нечего.
            CREATED, EnumSet.of(RESERVED, REJECTED, CANCELLING),
            RESERVED, EnumSet.of(APPROVED, CANCELLING),
            APPROVED, EnumSet.of(DEBITED, CANCELLING),
            DEBITED, EnumSet.of(COMPLETED, REFUNDING),
            // CANCELLING -> REFUNDING: редкая гонка. Отменяли резерв, а accounts ответил,
            // что резерв уже подтверждён (например, «зависший» под успел отправить подтверждение).
            // Значит, деньги списаны, и их нужно вернуть.
            CANCELLING, EnumSet.of(REJECTED, REFUNDING),
            REFUNDING, EnumSet.of(REFUNDED),
            COMPLETED, EnumSet.noneOf(TransferStatus.class),
            REJECTED, EnumSet.noneOf(TransferStatus.class),
            REFUNDED, EnumSet.noneOf(TransferStatus.class)
    );

    /** Можно ли перейти из текущего состояния в {@code next}. */
    public boolean canTransitionTo(TransferStatus next) {
        return ALLOWED.get(this).contains(next);
    }

    /** Терминальное состояние: перевод завершён, больше с ним ничего не происходит. */
    public boolean isTerminal() {
        return this == COMPLETED || this == REJECTED || this == REFUNDED;
    }

    /**
     * Состояния, в которых истечение дедлайна приводит к отмене перевода.
     * В DEBITED, REFUNDING и CANCELLING отменять уже нечего: их нужно довести до конца.
     */
    public boolean isCancellableOnDeadline() {
        return this == CREATED || this == RESERVED || this == APPROVED;
    }

    /**
     * Статус для пользователя. Внутренние шаги ему не интересны,
     * он видит «в процессе» или итог.
     */
    public PublicStatus toPublic() {
        return switch (this) {
            case COMPLETED -> PublicStatus.COMPLETED;
            case REJECTED -> PublicStatus.REJECTED;
            case REFUNDED -> PublicStatus.REFUNDED;
            default -> PublicStatus.PROCESSING;
        };
    }

    /** Статус перевода, который видит клиент API. */
    public enum PublicStatus {
        PROCESSING, COMPLETED, REJECTED, REFUNDED
    }
}
