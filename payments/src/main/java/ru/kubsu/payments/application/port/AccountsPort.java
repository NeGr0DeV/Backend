package ru.kubsu.payments.application.port;

import java.util.Optional;
import java.util.UUID;

/**
 * Что payments нужно от сервиса счетов.
 *
 * Это «порт» — интерфейс, описанный с точки зрения нашего сервиса.
 * Реализация (HTTP-клиент) лежит в adapter/accounts. Сценарии перевода
 * зависят только от интерфейса, поэтому в тестах вместо HTTP подставляется фейк.
 *
 * Все изменяющие методы принимают {@code operationId}: accounts по нему
 * не проводит операцию повторно и умеет сказать, чем она закончилась.
 *
 * Любой метод может бросить {@link ExternalServiceUnavailableException}:
 * сервис не ответил, ответил 5xx или circuit breaker открыт.
 * Для изменяющих методов это значит «результат неизвестен», а не «не получилось».
 */
public interface AccountsPort {

    /** Счёт по id. Пусто, если счёта нет. */
    Optional<AccountInfo> getAccount(UUID accountId);

    /** Зарезервировать сумму на счёте. */
    OperationResult reserve(UUID operationId, UUID accountId, long amount);

    /** Подтвердить резерв, то есть списать зарезервированные деньги. */
    OperationResult commitReserve(UUID operationId, UUID reserveOperationId);

    /** Отменить резерв, деньги снова доступны владельцу. */
    OperationResult cancelReserve(UUID operationId, UUID reserveOperationId);

    /** Зачислить деньги на счёт (приходная операция). */
    OperationResult credit(UUID operationId, UUID accountId, long amount);

    /**
     * Чем закончилась операция с данным id.
     * NOT_FOUND означает, что accounts такую операцию не получал.
     */
    OperationResult getOperation(UUID operationId);
}
