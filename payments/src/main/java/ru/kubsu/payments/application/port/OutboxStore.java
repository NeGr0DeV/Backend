package ru.kubsu.payments.application.port;

import java.time.Instant;
import java.util.function.Consumer;

/**
 * Таблица outbox: события, которые записаны в БД вместе с изменением перевода
 * и ждут отправки в брокер.
 */
public interface OutboxStore {

    /**
     * Взять пачку неотправленных событий и передать каждое в {@code publisher}.
     * Успешно отправленные помечаются как отправленные.
     * На первой ошибке отправки обработка пачки останавливается
     * (брокер, скорее всего, недоступен; остальное попробуем в следующий раз).
     *
     * Несколько подов могут вызывать метод одновременно: каждый получит свою пачку.
     *
     * @return сколько событий отправлено
     */
    int publishBatch(int limit, Consumer<OutboxEvent> publisher);

    /** Сколько событий ждут отправки. */
    long countPending();

    /** Удалить давно отправленные события, чтобы таблица не росла бесконечно. */
    int deletePublishedBefore(Instant threshold);
}
