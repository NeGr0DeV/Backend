package ru.kubsu.payments.adapter.web.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.util.UUID;

/**
 * Тело POST /api/v1/transfers.
 *
 * Аннотации проверяет Spring (@Valid в контроллере) ещё до вызова сервиса.
 * amount — Long, а не long: иначе отсутствующее поле молча стало бы нулём,
 * а так @NotNull честно скажет, что его забыли.
 *
 * @param amount сумма в копейках (100 = 1 рубль)
 */
public record CreateTransferRequest(@NotNull UUID fromAccountId,
                                    @NotNull UUID toAccountId,
                                    @NotNull @Positive Long amount) {
}
