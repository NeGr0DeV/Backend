package ru.kubsu.payments.application.port;

import java.time.Instant;
import java.util.UUID;

/**
 * Событие, которое нужно доставить в брокер.
 *
 * @param id          id события; потребители по нему отсекают дубли
 * @param aggregateId id перевода, к которому относится событие
 * @param eventType   тип события, например TransferCompleted
 * @param routingKey  ключ маршрутизации в RabbitMQ, например transfer.completed
 * @param payload     тело события в JSON
 * @param createdAt   когда событие произошло
 */
public record OutboxEvent(UUID id,
                          UUID aggregateId,
                          String eventType,
                          String routingKey,
                          String payload,
                          Instant createdAt) {
}
