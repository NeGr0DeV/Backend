package ru.kubsu.payments.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import ru.kubsu.payments.application.port.OutboxEvent;
import ru.kubsu.payments.domain.Transfer;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Строит события о завершении перевода для outbox.
 *
 * Событий три: TransferCompleted, TransferRejected, TransferRefunded.
 * Тело — плоский JSON, его формат нужно согласовать с потребителями
 * (ledger, notification, cashback). Пример в docs/contracts.md.
 */
@Component
public class TransferEventFactory {

    private final ObjectMapper objectMapper;

    public TransferEventFactory(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Событие о терминальном состоянии перевода. */
    public OutboxEvent terminalEvent(Transfer transfer) {
        String eventType;
        String routingKey;
        switch (transfer.getStatus()) {
            case COMPLETED -> {
                eventType = "TransferCompleted";
                routingKey = "transfer.completed";
            }
            case REJECTED -> {
                eventType = "TransferRejected";
                routingKey = "transfer.rejected";
            }
            case REFUNDED -> {
                eventType = "TransferRefunded";
                routingKey = "transfer.refunded";
            }
            default -> throw new IllegalArgumentException(
                    "Событие строится только для терминального состояния, а не " + transfer.getStatus());
        }

        // id события вычисляется из id перевода и типа. Даже если событие по ошибке
        // попытаются создать дважды, оно получит тот же id, и дубль отсечётся
        // первичным ключом outbox (а у потребителя — по eventId).
        UUID eventId = UUID.nameUUIDFromBytes(
                (transfer.getId() + ":" + eventType).getBytes(StandardCharsets.UTF_8));

        Payload payload = new Payload(
                eventId.toString(),
                eventType,
                transfer.getFinishedAt().toString(),
                transfer.getId().toString(),
                transfer.getUserId().toString(),
                transfer.getFromAccountId().toString(),
                transfer.getToAccountId().toString(),
                transfer.getAmount(),
                "RUB",
                transfer.getStatus().name(),
                transfer.getReason() == null ? null : transfer.getReason().name());

        return new OutboxEvent(eventId, transfer.getId(), eventType, routingKey,
                toJson(payload), transfer.getFinishedAt());
    }

    private String toJson(Payload payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            // Сериализация простого record не может упасть; если упала — это баг.
            throw new IllegalStateException("Не удалось сериализовать событие", e);
        }
    }

    /**
     * Тело события. Время и id передаём строками, чтобы формат не зависел
     * от настроек ObjectMapper. amount — в копейках.
     */
    public record Payload(String eventId,
                   String eventType,
                   String occurredAt,
                   String transferId,
                   String userId,
                   String fromAccountId,
                   String toAccountId,
                   long amount,
                   String currency,
                   String status,
                   String reason) {
    }
}
