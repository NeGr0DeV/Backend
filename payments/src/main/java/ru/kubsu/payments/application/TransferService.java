package ru.kubsu.payments.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import ru.kubsu.payments.application.exception.BusinessValidationException;
import ru.kubsu.payments.application.exception.IdempotencyConflictException;
import ru.kubsu.payments.application.exception.TransferNotFoundException;
import ru.kubsu.payments.application.port.TransferStore;
import ru.kubsu.payments.config.PaymentsProperties;
import ru.kubsu.payments.domain.Transfer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Сценарии, которые вызывает HTTP API: создать перевод и узнать его статус.
 *
 * Создание НЕ выполняет перевод. Оно только надёжно записывает намерение в БД
 * и сразу отвечает клиенту. Сам перевод идёт в фоне (TransferWorker + TransferProcessor).
 * Так клиент не ждёт медленных accounts и antifraud, а следит за статусом через GET.
 */
@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);

    private final TransferStore store;
    private final TransferWorker worker;
    private final PaymentsMetrics metrics;
    private final Clock clock;
    private final Duration deadline;

    public TransferService(TransferStore store,
                           TransferWorker worker,
                           PaymentsMetrics metrics,
                           Clock clock,
                           PaymentsProperties properties) {
        this.store = store;
        this.worker = worker;
        this.metrics = metrics;
        this.clock = clock;
        this.deadline = properties.transferDeadline();
    }

    /**
     * Создать перевод или вернуть уже созданный с тем же ключом идемпотентности.
     *
     * @throws BusinessValidationException  перевод на тот же счёт
     * @throws IdempotencyConflictException ключ уже использован для другого перевода
     */
    public CreateResult create(CreateTransferCommand command) {
        if (command.fromAccountId().equals(command.toAccountId())) {
            throw new BusinessValidationException("SELF_TRANSFER", "Нельзя переводить на тот же счёт");
        }
        if (command.amount() <= 0) {
            throw new BusinessValidationException("INVALID_AMOUNT", "Сумма перевода должна быть больше нуля");
        }

        Instant now = clock.instant();
        Transfer candidate = Transfer.create(
                UUID.randomUUID(),
                command.userId(),
                command.idempotencyKey(),
                requestHash(command),
                command.fromAccountId(),
                command.toAccountId(),
                command.amount(),
                now,
                now.plus(deadline));

        TransferStore.CreateResult result = store.createIfAbsent(candidate);
        Transfer stored = result.transfer();

        if (!result.created()) {
            // Повтор запроса. Если данные те же — это честный повтор (например, клиент
            // не дождался ответа), возвращаем тот же перевод. Если данные другие —
            // клиент переиспользовал ключ по ошибке, это нельзя молча проглотить.
            if (!stored.getRequestHash().equals(candidate.getRequestHash())) {
                throw new IdempotencyConflictException();
            }
            log.info("Повторный запрос с ключом {}, возвращаем перевод {}",
                    command.idempotencyKey(), stored.getId());
            return new CreateResult(stored, false);
        }

        metrics.transferCreated();
        log.info("Создан перевод {}", stored.getId());
        // Сразу начинаем обработку в фоне, чтобы не ждать очередного опроса воркера.
        worker.kick(stored.getId());
        return new CreateResult(stored, true);
    }

    /** Перевод пользователя. Чужой перевод выглядит так же, как несуществующий. */
    public Transfer get(UUID transferId, UUID userId) {
        return store.findByIdAndUser(transferId, userId)
                .orElseThrow(TransferNotFoundException::new);
    }

    /**
     * Отпечаток содержимого запроса (SHA-256 от значимых полей).
     * Нужен, чтобы отличить честный повтор от повторного использования ключа.
     */
    static String requestHash(CreateTransferCommand command) {
        String canonical = command.fromAccountId() + "|" + command.toAccountId() + "|" + command.amount();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 обязан быть в любой JVM
            throw new IllegalStateException(e);
        }
    }

    public record CreateTransferCommand(UUID userId,
                                        UUID idempotencyKey,
                                        UUID fromAccountId,
                                        UUID toAccountId,
                                        long amount) {
    }

    /**
     * @param created true — перевод создан этим запросом; false — вернули ранее созданный
     */
    public record CreateResult(Transfer transfer, boolean created) {
    }
}
