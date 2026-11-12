package ru.kubsu.payments.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.kubsu.payments.application.port.OutboxStore;
import ru.kubsu.payments.application.port.TransferStore;

import java.time.Clock;

/**
 * Раз в 15 секунд обновляет метрики «сколько всего накопилось»:
 * незавершённые переводы, просроченные переводы, неотправленные события.
 * Считать это на каждый запрос Prometheus дорого, поэтому кешируем в gauge.
 */
@Component
public class BacklogMonitor {

    private static final Logger log = LoggerFactory.getLogger(BacklogMonitor.class);

    private final TransferStore transfers;
    private final OutboxStore outbox;
    private final PaymentsMetrics metrics;
    private final Clock clock;

    public BacklogMonitor(TransferStore transfers, OutboxStore outbox, PaymentsMetrics metrics, Clock clock) {
        this.transfers = transfers;
        this.outbox = outbox;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 15_000)
    public void refresh() {
        try {
            metrics.updateBacklog(
                    transfers.countInProgress(),
                    transfers.countOverdue(clock.instant()),
                    outbox.countPending());
        } catch (RuntimeException e) {
            // БД недоступна — просто пропускаем обновление, метрика покажет старое значение.
            log.warn("Не удалось обновить метрики очередей: {}", e.getMessage());
        }
    }
}
