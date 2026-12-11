package ru.kubsu.payments.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;
import ru.kubsu.payments.domain.FraudDecisionSource;
import ru.kubsu.payments.domain.StatusChange;
import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.domain.TransferStatus;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Бизнес-метрики сервиса. Попадают в /actuator/prometheus, оттуда в Grafana.
 *
 * Micrometer переводит имена в стиль Prometheus: точки становятся подчёркиваниями,
 * у счётчиков появляется суффикс _total, у таймеров _seconds.
 * Например, payments.transfers.finished превращается в payments_transfers_finished_total.
 *
 * Важно: в теги (метки) кладём только значения из маленького закрытого набора
 * (статус, причина). Никаких id переводов и счетов: каждое уникальное значение
 * метки — отдельный временной ряд, и Prometheus от этого «взорвётся».
 */
@Component
public class PaymentsMetrics {

    private final MeterRegistry registry;
    private final AtomicLong inProgress = new AtomicLong();
    private final AtomicLong overdue = new AtomicLong();
    private final AtomicLong outboxPending = new AtomicLong();

    public PaymentsMetrics(MeterRegistry registry) {
        this.registry = registry;
        // Gauge — «текущее значение». Micrometer сам читает AtomicLong при каждом сборе метрик.
        Gauge.builder("payments.transfers.in_progress", inProgress, AtomicLong::get)
                .description("Переводы, которые ещё не завершены")
                .register(registry);
        Gauge.builder("payments.transfers.overdue", overdue, AtomicLong::get)
                .description("Незавершённые переводы, пережившие дедлайн")
                .register(registry);
        Gauge.builder("payments.outbox.pending", outboxPending, AtomicLong::get)
                .description("События, ещё не отправленные в брокер")
                .register(registry);
    }

    public void transferCreated() {
        registry.counter("payments.transfers.created").increment();
    }

    public void transition(StatusChange change) {
        Counter.builder("payments.transfers.transitions")
                .tag("from", change.from().name())
                .tag("to", change.to().name())
                .register(registry)
                .increment();
    }

    /** Перевод дошёл до терминального состояния: считаем итог и длительность. */
    public void transferFinished(Transfer transfer) {
        String status = transfer.getStatus().name();
        String reason = transfer.getReason() == null ? "none" : transfer.getReason().name();
        Counter.builder("payments.transfers.finished")
                .tag("status", status)
                .tag("reason", reason)
                .register(registry)
                .increment();
        if (transfer.getFinishedAt() != null) {
            Timer.builder("payments.transfer.duration")
                    .description("Время от создания перевода до итогового статуса")
                    .tag("status", status)
                    .publishPercentileHistogram()   // нужно для histogram_quantile в Grafana
                    .register(registry)
                    .record(Duration.between(transfer.getCreatedAt(), transfer.getFinishedAt()));
        }
    }

    public void stepRetry(TransferStatus status, boolean outcomeUnknown) {
        Counter.builder("payments.transfers.step_retries")
                .tag("status", status.name())
                .tag("outcome_unknown", String.valueOf(outcomeUnknown))
                .register(registry)
                .increment();
    }

    public void antifraudDecision(FraudDecisionSource source, boolean allowed) {
        Counter.builder("payments.antifraud.decisions")
                .tag("source", source.name())
                .tag("decision", allowed ? "ALLOW" : "DENY")
                .register(registry)
                .increment();
    }

    /** Другой под успел изменить перевод раньше нас: наша работа отброшена. */
    public void lostLease() {
        registry.counter("payments.transfers.lost_lease").increment();
    }

    public void outboxPublished(int count) {
        if (count > 0) {
            registry.counter("payments.outbox.published").increment(count);
        }
    }

    public void updateBacklog(long inProgressCount, long overdueCount, long outboxPendingCount) {
        inProgress.set(inProgressCount);
        overdue.set(overdueCount);
        outboxPending.set(outboxPendingCount);
    }
}
