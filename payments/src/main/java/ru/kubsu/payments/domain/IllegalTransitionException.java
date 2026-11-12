package ru.kubsu.payments.domain;

/** Попытка выполнить переход, которого нет в стейт-машине. Это всегда ошибка в коде. */
public class IllegalTransitionException extends RuntimeException {
    public IllegalTransitionException(TransferStatus from, TransferStatus to) {
        super("Переход " + from + " -> " + to + " запрещён");
    }
}
