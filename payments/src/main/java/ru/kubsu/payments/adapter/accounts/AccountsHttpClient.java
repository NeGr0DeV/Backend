package ru.kubsu.payments.adapter.accounts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse;
import org.springframework.web.client.RestClientException;
import ru.kubsu.payments.application.port.AccountInfo;
import ru.kubsu.payments.application.port.AccountsPort;
import ru.kubsu.payments.application.port.ExternalServiceUnavailableException;
import ru.kubsu.payments.application.port.OperationResult;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * HTTP-реализация {@link AccountsPort}.
 *
 * Контракт с accounts предложен в docs/contracts.md и должен быть согласован
 * с командой accounts. Если они сделают иначе, меняется только этот класс:
 * сценарии перевода знают лишь интерфейс AccountsPort.
 *
 * Как трактуем ответы:
 * <ul>
 *   <li>2xx — окончательный ответ, разбираем тело;</li>
 *   <li>404 — счёт / операция / резерв не найдены (окончательный ответ);</li>
 *   <li>400, 409, 422 — бизнес-отказ с кодом (окончательный ответ);</li>
 *   <li>всё остальное (5xx, 429, таймаут, обрыв) — ответа нет, бросаем
 *       {@link ExternalServiceUnavailableException}.</li>
 * </ul>
 *
 * Каждый вызов идёт через circuit breaker. Если accounts стабильно не отвечает,
 * breaker «размыкается», и мы какое-то время даже не пытаемся звонить,
 * сразу получая ошибку. Это экономит наши потоки и не добивает лежащий сервис.
 */
public class AccountsHttpClient implements AccountsPort {

    private static final String SERVICE = "accounts";

    private final RestClient restClient;
    private final CircuitBreaker circuitBreaker;

    public AccountsHttpClient(RestClient restClient, CircuitBreaker circuitBreaker) {
        this.restClient = restClient;
        this.circuitBreaker = circuitBreaker;
    }

    @Override
    public Optional<AccountInfo> getAccount(UUID accountId) {
        return call(() -> restClient.get()
                .uri("/api/v1/accounts/{id}", accountId)
                .accept(MediaType.APPLICATION_JSON)
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    if (status.is2xxSuccessful()) {
                        AccountDto dto = response.bodyTo(AccountDto.class);
                        if (dto == null) {
                            throw unavailable("пустой ответ на чтение счёта");
                        }
                        return Optional.of(new AccountInfo(dto.id(), dto.ownerId(), dto.status()));
                    }
                    if (status.value() == 404) {
                        return Optional.<AccountInfo>empty();
                    }
                    throw unavailable("HTTP " + status.value() + " при чтении счёта");
                }));
    }

    @Override
    public OperationResult reserve(UUID operationId, UUID accountId, long amount) {
        return mutate(operationId, "/api/v1/accounts/{id}/reserves", accountId,
                new AmountOperationRequest(operationId, amount));
    }

    @Override
    public OperationResult commitReserve(UUID operationId, UUID reserveOperationId) {
        return mutate(operationId, "/api/v1/reserves/{id}/commit", reserveOperationId,
                new OperationRequest(operationId));
    }

    @Override
    public OperationResult cancelReserve(UUID operationId, UUID reserveOperationId) {
        return mutate(operationId, "/api/v1/reserves/{id}/cancel", reserveOperationId,
                new OperationRequest(operationId));
    }

    @Override
    public OperationResult credit(UUID operationId, UUID accountId, long amount) {
        return mutate(operationId, "/api/v1/accounts/{id}/credits", accountId,
                new AmountOperationRequest(operationId, amount));
    }

    @Override
    public OperationResult getOperation(UUID operationId) {
        return call(() -> restClient.get()
                .uri("/api/v1/operations/{id}", operationId)
                .accept(MediaType.APPLICATION_JSON)
                .exchange((request, response) -> {
                    if (response.getStatusCode().value() == 404) {
                        return OperationResult.notFound();   // операции accounts не получал
                    }
                    return toOperationResult(response);
                }));
    }

    // ------------------------------------------------------------------

    /** Изменяющий POST. operationId дублируем в заголовке Idempotency-Key. */
    private OperationResult mutate(UUID operationId, String uri, UUID pathId, Object body) {
        return call(() -> restClient.post()
                .uri(uri, pathId)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", operationId.toString())
                .body(body)
                .exchange((request, response) -> {
                    if (response.getStatusCode().value() == 404) {
                        // Для изменяющего запроса 404 — окончательный отказ
                        // (нет счёта или резерва). Код берём из тела, если он там есть.
                        String code = readErrorCode(response);
                        return OperationResult.rejected(code != null ? code : "NOT_FOUND");
                    }
                    return toOperationResult(response);
                }));
    }

    /** Общий разбор ответа на операцию. */
    private OperationResult toOperationResult(ConvertibleClientHttpResponse response) throws IOException {
        HttpStatusCode status = response.getStatusCode();
        if (status.is2xxSuccessful()) {
            OperationDto dto = response.bodyTo(OperationDto.class);
            if (dto == null || dto.status() == null) {
                throw unavailable("пустой ответ на операцию");
            }
            return switch (dto.status()) {
                case SUCCEEDED -> OperationResult.succeeded();
                case REJECTED -> OperationResult.rejected(dto.code());
            };
        }
        int code = status.value();
        if (code == 400 || code == 409 || code == 422) {
            return OperationResult.rejected(readErrorCode(response));
        }
        // 5xx, 429 и прочее: окончательного ответа нет
        throw unavailable("HTTP " + code);
    }

    /** Код ошибки из тела {"code": "..."}; null, если тело не разобрать. */
    private static String readErrorCode(ConvertibleClientHttpResponse response) {
        try {
            ErrorDto error = response.bodyTo(ErrorDto.class);
            return error == null ? null : error.code();
        } catch (Exception e) {
            // Тело не JSON или пустое — код просто неизвестен.
            return null;
        }
    }

    /**
     * Выполнить вызов через circuit breaker и привести все сетевые ошибки
     * к одному исключению {@link ExternalServiceUnavailableException}.
     */
    private <T> T call(Supplier<T> httpCall) {
        try {
            return circuitBreaker.executeSupplier(() -> {
                try {
                    return httpCall.get();
                } catch (RestClientException e) {
                    // ResourceAccessException (таймаут, обрыв, отказ в соединении)
                    // и ошибки разбора ответа.
                    throw new ExternalServiceUnavailableException(SERVICE, e.getMessage(), e);
                }
            });
        } catch (CallNotPermittedException e) {
            throw new ExternalServiceUnavailableException(SERVICE, "circuit breaker открыт", e);
        }
    }

    private static ExternalServiceUnavailableException unavailable(String message) {
        return new ExternalServiceUnavailableException(SERVICE, message);
    }

    // ---------- DTO протокола accounts ----------
    // @JsonIgnoreProperties(ignoreUnknown = true): если accounts добавит в ответ новые поля
    // (например, остаток), наш клиент не сломается. Это правило «терпимого читателя».

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AccountDto(UUID id, UUID ownerId, AccountInfo.Status status) {
    }

    public record AmountOperationRequest(UUID operationId, long amount) {
    }

    public record OperationRequest(UUID operationId) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OperationDto(UUID operationId, Status status, String code) {
        public enum Status { SUCCEEDED, REJECTED }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ErrorDto(String code, String message) {
    }
}
