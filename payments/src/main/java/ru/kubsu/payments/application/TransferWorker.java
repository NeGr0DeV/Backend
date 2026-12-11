package ru.kubsu.payments.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import ru.kubsu.payments.application.port.TransferStore;
import ru.kubsu.payments.config.PaymentsProperties;
import ru.kubsu.payments.domain.Transfer;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Запускает обработку переводов в пуле потоков.
 *
 * Два пути запуска:
 * <ul>
 *   <li>{@link #kick} — сразу после создания перевода. Быстрый путь, чтобы перевод
 *       не ждал очередного опроса.</li>
 *   <li>{@link #pollDue} — периодический опрос БД. Подбирает всё, что «застряло»:
 *       переводы, отложенные до повтора, и переводы, чей под упал
 *       (у них истекла аренда). Это и обеспечивает восстановление без участия человека.</li>
 * </ul>
 * Какой бы под ни подхватил перевод, двойной обработки не будет: перевод сначала
 * атомарно арендуется в БД, и арендовать его может только один под.
 */
@Component
public class TransferWorker {

    private static final Logger log = LoggerFactory.getLogger(TransferWorker.class);

    private final TransferStore store;
    private final TransferProcessor processor;
    private final ThreadPoolTaskExecutor executor;
    private final Clock clock;
    private final String owner;
    private final Duration lease;
    private final int batchSize;

    public TransferWorker(TransferStore store,
                          TransferProcessor processor,
                          @Qualifier("transferExecutor") ThreadPoolTaskExecutor executor,
                          Clock clock,
                          PaymentsProperties properties) {
        this.store = store;
        this.processor = processor;
        this.executor = executor;
        this.clock = clock;
        this.owner = properties.instanceId();
        this.lease = properties.worker().lease();
        this.batchSize = properties.worker().batchSize();
    }

    /** Быстрый путь: попробовать сразу обработать только что созданный перевод. */
    public void kick(UUID transferId) {
        try {
            executor.execute(() -> {
                Instant now = clock.instant();
                store.claimById(transferId, now, now.plus(lease), owner)
                        .ifPresent(this::driveSafely);
            });
        } catch (TaskRejectedException e) {
            // Все потоки заняты. Не страшно: перевод уже в БД, его подберёт опрос.
            log.debug("Нет свободного потока, перевод {} подберёт фоновый опрос", transferId);
        }
    }

    /**
     * Периодический опрос. fixedDelay: следующий запуск через N мс после окончания
     * предыдущего, так опросы не накладываются друг на друга.
     */
    @Scheduled(fixedDelayString = "${payments.worker.poll-interval-ms}")
    public void pollDue() {
        // Берём не больше переводов, чем есть свободных потоков,
        // иначе арендуем переводы, которые не сможем обработать.
        int free = executor.getMaxPoolSize() - executor.getActiveCount();
        if (free <= 0) {
            return;
        }
        Instant now = clock.instant();
        List<Transfer> claimed = store.claimDue(Math.min(free, batchSize), now, now.plus(lease), owner);
        for (Transfer transfer : claimed) {
            submit(transfer);
        }
    }

    private void submit(Transfer transfer) {
        try {
            executor.execute(() -> driveSafely(transfer));
        } catch (TaskRejectedException e) {
            // Потоки кончились между подсчётом и отправкой. Отпускаем аренду,
            // чтобы перевод не ждал её истечения.
            store.releaseLease(transfer.getId(), transfer.getVersion());
        }
    }

    private void driveSafely(Transfer transfer) {
        try {
            processor.drive(transfer);
        } catch (RuntimeException e) {
            // Например, БД недоступна при сохранении. Аренда истечёт сама,
            // и перевод будет подхвачен снова, когда БД вернётся.
            log.error("Ошибка при обработке перевода {}", transfer.getId(), e);
        }
    }
}
