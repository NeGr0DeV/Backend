package ru.kubsu.payments.application.exception;

/** Запрос корректен по форме, но нарушает бизнес-правило (например, перевод самому себе). */
public class BusinessValidationException extends RuntimeException {

    private final String code;

    public BusinessValidationException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
