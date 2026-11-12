package ru.kubsu.payments.adapter.web.dto;

/**
 * Единый формат ошибки для всех ответов 4xx/5xx.
 *
 * @param code    машиночитаемый код (по нему клиент принимает решения)
 * @param message понятное человеку описание без внутренних деталей
 */
public record ErrorResponse(String code, String message) {
}
