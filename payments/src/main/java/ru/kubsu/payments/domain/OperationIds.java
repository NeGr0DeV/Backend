package ru.kubsu.payments.domain;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Детерминированные идентификаторы операций в сервисе счетов.
 *
 * Зачем: каждый изменяющий вызов в accounts несёт operationId. Accounts по нему
 * не проводит операцию дважды и умеет ответить «чем закончилась операция X».
 *
 * Если бы id был случайным, после падения пода мы бы его потеряли и не смогли
 * ни повторить запрос безопасно, ни спросить о его судьбе.
 * Поэтому id вычисляется из id перевода и названия шага: тот же перевод
 * и тот же шаг всегда дают один и тот же UUID, на любом поде, после любого рестарта.
 *
 * {@link UUID#nameUUIDFromBytes} строит UUID версии 3 (на основе MD5 от строки).
 */
public final class OperationIds {

    private OperationIds() {
    }

    /** Резерв суммы на счёте отправителя. */
    public static UUID reserve(UUID transferId) {
        return derive(transferId, "reserve");
    }

    /** Подтверждение резерва — фактическое списание. */
    public static UUID commit(UUID transferId) {
        return derive(transferId, "commit");
    }

    /** Отмена резерва. */
    public static UUID cancel(UUID transferId) {
        return derive(transferId, "cancel");
    }

    /** Зачисление получателю. */
    public static UUID credit(UUID transferId) {
        return derive(transferId, "credit");
    }

    /** Возврат денег отправителю. */
    public static UUID refund(UUID transferId) {
        return derive(transferId, "refund");
    }

    private static UUID derive(UUID transferId, String step) {
        return UUID.nameUUIDFromBytes((transferId + ":" + step).getBytes(StandardCharsets.UTF_8));
    }
}
