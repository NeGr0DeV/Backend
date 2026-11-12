package ru.kubsu.payments.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.kubsu.payments.application.port.EventPublisher;
import ru.kubsu.payments.application.port.OutboxStore;
import ru.kubsu.payments.config.PaymentsProperties;

import java.time.Clock;
import java.time.Duration;

/**
 * Переносит события из таблицы outbox в RabbitMQ (паттерн Transactional Outbox).
 *
 * Зачем такая сложность. Наивный вариант «сохранили статус в БД, потом отправили в брокер»
 * теряет событие, если брокер лежит или под упал между этими двумя действиями.
 * Обратный порядок даёт событие о переводе, которого в БД нет.
 *
 * Решение: событие пишется в таблицу outbox в той же транзакции, что и статус.
 * Либо записалось и то и другое, либо ничего. А этот класс отдельно и терпеливо
 * доставляет записанное в брокер. Брокер лежит — события копятся в таблице
 * и уйдут, когда он поднимется.
 *
 * Гарантия доставки — «как минимум один раз» (at-least-once): если под упал после
 * отправки, но до пометки «отправлено», событие уйдёт повторно. Потребители
 * отсекают дубли по eventId.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxStore outbox;
    private final EventPublisher publisher;
    private final PaymentsMetrics metrics;
    private final Clock clock;
    private final int batchSize;
    private final Duration retention;

    public OutboxRelay(OutboxStore outbox,
                       EventPublisher publisher,
                       PaymentsMetrics metrics,
                       Clock clock,
                       PaymentsProperties properties) {
        this.outbox = outbox;
        this.publisher = publisher;
        this.metrics = metrics;
        this.clock = clock;
        this.batchSize = properties.outbox().batchSize();
        this.retention = properties.outbox().retention();
    }

    @Scheduled(fixedDelayString = "${payments.outbox.poll-interval-ms}")
    public void relay() {
        int published;
        do {
            published = outbox.publishBatch(batchSize, publisher::publish);
            metrics.outboxPublished(published);
            // Пачка заполнена целиком — скорее всего, есть ещё. Не ждём следующего тика.
        } while (published == batchSize);
    }

    /** Раз в час чистим давно отправленные события. */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 60_000)
    public void cleanup() {
        int deleted = outbox.deletePublishedBefore(clock.instant().minus(retention));
        if (deleted > 0) {
            log.info("Удалено {} отправленных событий из outbox", deleted);
        }
    }
}
