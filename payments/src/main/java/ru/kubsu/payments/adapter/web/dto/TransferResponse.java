package ru.kubsu.payments.adapter.web.dto;

import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.domain.TransferStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * Перевод в ответе API.
 *
 * Внутренний статус (RESERVED, DEBITED...) наружу не отдаём: клиенту он ничего
 * не даёт, а нам связал бы руки при изменении стейт-машины. Клиент видит
 * PROCESSING / COMPLETED / REJECTED / REFUNDED и причину.
 */
public record TransferResponse(UUID id,
                               TransferStatus.PublicStatus status,
                               String reason,
                               UUID fromAccountId,
                               UUID toAccountId,
                               long amount,
                               Instant createdAt,
                               Instant updatedAt,
                               Instant finishedAt) {

    public static TransferResponse from(Transfer t) {
        TransferStatus.PublicStatus status = t.getStatus().toPublic();
        // Пока перевод в процессе, причины нет (даже если идёт отмена: итог ещё не ясен).
        String reason = status == TransferStatus.PublicStatus.PROCESSING || t.getReason() == null
                ? null
                : t.getReason().name();
        return new TransferResponse(t.getId(), status, reason,
                t.getFromAccountId(), t.getToAccountId(), t.getAmount(),
                t.getCreatedAt(), t.getUpdatedAt(), t.getFinishedAt());
    }
}
