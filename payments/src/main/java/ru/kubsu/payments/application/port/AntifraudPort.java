package ru.kubsu.payments.application.port;

import java.util.List;
import java.util.UUID;

/**
 * Что payments нужно от антифрода: одно решение по одной транзакции.
 *
 * Бросает {@link ExternalServiceUnavailableException}, если антифрод не ответил вовремя.
 * Решать, что делать в таком случае, будет вызывающий код (см. AntifraudDecider).
 */
public interface AntifraudPort {

    CheckResult check(CheckRequest request);

    /**
     * @param transactionId id перевода. Антифрод по нему узнаёт повторный запрос
     *                      и не считает его новой транзакцией в правилах на частоту.
     */
    record CheckRequest(UUID transactionId, UUID userId, UUID fromAccountId, UUID toAccountId, long amount) {
    }

    /**
     * @param allowed разрешено ли
     * @param reasons машиночитаемые причины отказа (для логов и разбора)
     */
    record CheckResult(boolean allowed, List<String> reasons) {
    }
}
