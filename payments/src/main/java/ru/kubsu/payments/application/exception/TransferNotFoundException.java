package ru.kubsu.payments.application.exception;

/** Перевод не найден (или принадлежит другому пользователю — снаружи это неотличимо). */
public class TransferNotFoundException extends RuntimeException {
    public TransferNotFoundException() {
        super("Перевод не найден");
    }
}
