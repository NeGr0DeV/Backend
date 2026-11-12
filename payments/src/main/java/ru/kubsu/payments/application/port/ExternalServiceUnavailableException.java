package ru.kubsu.payments.application.port;

/**
 * Внешний сервис не дал окончательного ответа: таймаут, обрыв соединения,
 * 5xx, 429 или открытый circuit breaker.
 *
 * Для изменяющего запроса это означает «неизвестно, выполнилась ли операция».
 * Предполагать результат нельзя, его нужно выяснить.
 */
public class ExternalServiceUnavailableException extends RuntimeException {

    private final String service;

    public ExternalServiceUnavailableException(String service, String message) {
        super(service + ": " + message);
        this.service = service;
    }

    public ExternalServiceUnavailableException(String service, String message, Throwable cause) {
        super(service + ": " + message, cause);
        this.service = service;
    }

    public String getService() {
        return service;
    }
}
