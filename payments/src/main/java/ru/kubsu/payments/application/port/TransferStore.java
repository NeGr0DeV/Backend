package ru.kubsu.payments.application.port;

import ru.kubsu.payments.domain.StatusChange;
import ru.kubsu.payments.domain.Transfer;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Хранилище переводов. Реализация — PostgresTransferStore.
 *
 * Про «аренду» (lease). Чтобы один перевод не обрабатывали два пода одновременно,
 * под сначала «арендует» перевод: пишет в строку своё имя и время окончания аренды.
 * Пока аренда не истекла, другие поды перевод не берут. Если под упал, аренда
 * истечёт сама, и перевод подхватит другой под. Это и есть восстановление после падения.
 */
public interface TransferStore {

    /**
     * Сохранить новый перевод, если перевода с таким (userId, idempotencyKey) ещё нет.
     * Если есть, вернуть существующий. Атомарно, безопасно при одновременных запросах.
     */
    CreateResult createIfAbsent(Transfer transfer);

    Optional<Transfer> findByIdAndUser(UUID id, UUID userId);

    /**
     * Арендовать до {@code limit} незавершённых переводов, у которых подошло время
     * следующей попытки и нет действующей аренды.
     */
    List<Transfer> claimDue(int limit, Instant now, Instant leaseUntil, String owner);

    /** Арендовать конкретный перевод (если он не завершён и не арендован другим). */
    Optional<Transfer> claimById(UUID id, Instant now, Instant leaseUntil, String owner);

    /**
     * Сохранить новое состояние перевода. В одной транзакции:
     * обновить строку перевода, записать переход в историю и событие в outbox.
     *
     * Сохраняет, только если версия в БД совпадает с версией объекта
     * (оптимистическая блокировка). Не совпала — значит, перевод тем временем
     * изменил кто-то другой, и наше состояние устарело.
     *
     * @param change     переход для истории или null
     * @param event      событие для outbox или null
     * @param leaseUntil продлить аренду до этого момента; null — снять аренду
     * @return true — сохранено; false — версия устарела, ничего не записано
     */
    boolean save(Transfer transfer, StatusChange change, OutboxEvent event, Instant leaseUntil);

    /** Снять аренду, ничего не меняя (например, когда не нашлось свободного потока). */
    void releaseLease(UUID id, long version);

    /** Сколько переводов сейчас не завершено. */
    long countInProgress();

    /** Сколько незавершённых переводов пережили свой дедлайн (повод для алерта). */
    long countOverdue(Instant now);

    record CreateResult(Transfer transfer, boolean created) {
    }
}
