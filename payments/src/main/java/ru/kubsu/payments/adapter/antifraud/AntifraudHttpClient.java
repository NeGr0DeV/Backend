package ru.kubsu.payments.adapter.antifraud;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import ru.kubsu.payments.application.port.AntifraudPort;
import ru.kubsu.payments.application.port.ExternalServiceUnavailableException;

import java.util.List;
import java.util.UUID;

/**
 * HTTP-реализация {@link AntifraudPort}.
 *
 * Любой ответ, кроме 2xx с понятным решением, считаем «антифрод недоступен».
 * Решение, что делать в таком случае, принимает AntifraudDecider (fallback по лимиту).
 * Таймаут на чтение короткий (см. payments.antifraud.read-timeout): по SLA
 * вовремя получить запасное решение лучше, чем долго ждать точного.
 */
public class AntifraudHttpClient implements AntifraudPort {

    private static final String SERVICE = "antifraud";

    private final RestClient restClient;
    private final CircuitBreaker circuitBreaker;

    public AntifraudHttpClient(RestClient restClient, CircuitBreaker circuitBreaker) {
        this.restClient = restClient;
        this.circuitBreaker = circuitBreaker;
    }

    @Override
    public CheckResult check(CheckRequest request) {
        try {
            return circuitBreaker.executeSupplier(() -> doCheck(request));
        } catch (CallNotPermittedException e) {
            throw new ExternalServiceUnavailableException(SERVICE, "circuit breaker открыт", e);
        }
    }

    private CheckResult doCheck(CheckRequest request) {
        CheckDto body = new CheckDto(request.transactionId(), request.userId(),
                request.fromAccountId(), request.toAccountId(), request.amount());
        try {
            return restClient.post()
                    .uri("/api/v1/checks")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((req, response) -> {
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            throw new ExternalServiceUnavailableException(SERVICE,
                                    "HTTP " + response.getStatusCode().value());
                        }
                        DecisionDto decision = response.bodyTo(DecisionDto.class);
                        if (decision == null || decision.decision() == null) {
                            throw new ExternalServiceUnavailableException(SERVICE, "ответ без решения");
                        }
                        List<String> reasons = decision.reasons() == null ? List.of() : decision.reasons();
                        return new CheckResult(decision.decision() == DecisionDto.Decision.ALLOW, reasons);
                    });
        } catch (RestClientException e) {
            throw new ExternalServiceUnavailableException(SERVICE, e.getMessage(), e);
        }
    }

    /** Тело запроса. transactionId = id перевода: повтор запроса антифрод узнает по нему. */
    public record CheckDto(UUID transactionId, UUID userId, UUID fromAccountId, UUID toAccountId, long amount) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DecisionDto(Decision decision, List<String> reasons) {
        public enum Decision { ALLOW, DENY }
    }
}
