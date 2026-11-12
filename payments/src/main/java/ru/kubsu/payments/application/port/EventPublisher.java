package ru.kubsu.payments.application.port;

/**
 * Отправка события в брокер.
 * Метод должен вернуться только тогда, когда брокер подтвердил приём,
 * а при любой проблеме — бросить исключение.
 */
public interface EventPublisher {
    void publish(OutboxEvent event);
}
