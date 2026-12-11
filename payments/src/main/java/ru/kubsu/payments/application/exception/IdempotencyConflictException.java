package ru.kubsu.payments.application.exception;

/** Ключ идемпотентности уже использован для перевода с другими данными. */
public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException() {
        super("Ключ идемпотентности уже использован для другого перевода");
    }
}
