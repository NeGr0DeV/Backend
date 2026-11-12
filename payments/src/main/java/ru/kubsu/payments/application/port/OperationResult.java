package ru.kubsu.payments.application.port;

/**
 * Окончательный ответ accounts на операцию.
 *
 * Обрати внимание: здесь нет варианта «неизвестно». Неизвестный исход
 * (таймаут, обрыв, 5xx) выражается исключением {@link ExternalServiceUnavailableException},
 * а не значением. Так его невозможно случайно спутать с отказом.
 *
 * @param outcome результат
 * @param code    машиночитаемый код отказа от accounts (например INSUFFICIENT_FUNDS), иначе null
 */
public record OperationResult(Outcome outcome, String code) {

    public enum Outcome {
        /** Операция проведена. */
        SUCCEEDED,
        /** Операция отклонена по бизнес-причине (в {@code code}). */
        REJECTED,
        /** Операции с таким id accounts не знает (только для getOperation). */
        NOT_FOUND
    }

    public static OperationResult succeeded() {
        return new OperationResult(Outcome.SUCCEEDED, null);
    }

    public static OperationResult rejected(String code) {
        return new OperationResult(Outcome.REJECTED, code);
    }

    public static OperationResult notFound() {
        return new OperationResult(Outcome.NOT_FOUND, null);
    }

    public boolean isSucceeded() {
        return outcome == Outcome.SUCCEEDED;
    }

    public boolean isNotFound() {
        return outcome == Outcome.NOT_FOUND;
    }
}
