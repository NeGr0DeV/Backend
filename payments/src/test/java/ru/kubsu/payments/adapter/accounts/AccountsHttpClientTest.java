package ru.kubsu.payments.adapter.accounts;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import ru.kubsu.payments.application.port.AccountInfo;
import ru.kubsu.payments.application.port.ExternalServiceUnavailableException;
import ru.kubsu.payments.application.port.OperationResult;

import java.net.SocketTimeoutException;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Тесты HTTP-клиента без настоящего сервера: MockRestServiceServer подменяет
 * сетевой уровень RestClient и отвечает так, как мы попросим, включая ошибки и таймауты.
 */
class AccountsHttpClientTest {

    private static final String BASE = "http://accounts";

    private MockRestServiceServer server;
    private CircuitBreaker breaker;
    private AccountsHttpClient client;

    private final UUID accountId = UUID.randomUUID();
    private final UUID operationId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        breaker = CircuitBreaker.ofDefaults("accounts-test");
        client = new AccountsHttpClient(builder.baseUrl(BASE).build(), breaker);
    }

    private static String operationJson(String status, String code) {
        return "{\"operationId\":\"" + UUID.randomUUID() + "\",\"status\":\"" + status + "\""
                + (code == null ? "" : ",\"code\":\"" + code + "\"") + "}";
    }

    // ---------- чтение счёта ----------

    @Test
    void getAccount() {
        UUID owner = UUID.randomUUID();
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"id\":\"" + accountId + "\",\"ownerId\":\"" + owner
                        + "\",\"status\":\"ACTIVE\",\"balance\":100}", MediaType.APPLICATION_JSON));

        Optional<AccountInfo> account = client.getAccount(accountId);

        assertThat(account).contains(new AccountInfo(accountId, owner, AccountInfo.Status.ACTIVE));
        server.verify();
    }

    @Test
    void getMissingAccount() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId)).andRespond(withResourceNotFound());
        assertThat(client.getAccount(accountId)).isEmpty();
    }

    @Test
    void getAccountServerError() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId)).andRespond(withServerError());
        assertThatThrownBy(() -> client.getAccount(accountId))
                .isInstanceOf(ExternalServiceUnavailableException.class);
    }

    @Test
    void getAccountEmptyBody() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId))
                .andRespond(withSuccess());
        assertThatThrownBy(() -> client.getAccount(accountId))
                .isInstanceOf(ExternalServiceUnavailableException.class);
    }

    // ---------- изменяющие операции ----------

    @Test
    void reserveSucceeded() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/reserves"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Idempotency-Key", operationId.toString()))
                .andExpect(jsonPath("$.operationId").value(operationId.toString()))
                .andExpect(jsonPath("$.amount").value(500))
                .andRespond(withSuccess(operationJson("SUCCEEDED", null), MediaType.APPLICATION_JSON));

        OperationResult result = client.reserve(operationId, accountId, 500);

        assertThat(result.isSucceeded()).isTrue();
        server.verify();
    }

    @Test
    void reserveRejectedInBody() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/reserves"))
                .andRespond(withSuccess(operationJson("REJECTED", "INSUFFICIENT_FUNDS"),
                        MediaType.APPLICATION_JSON));

        assertThat(client.reserve(operationId, accountId, 500))
                .isEqualTo(OperationResult.rejected("INSUFFICIENT_FUNDS"));
    }

    @Test
    void reserveRejectedWith422() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/reserves"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":\"ACCOUNT_BLOCKED\",\"message\":\"blocked\"}"));

        assertThat(client.reserve(operationId, accountId, 500))
                .isEqualTo(OperationResult.rejected("ACCOUNT_BLOCKED"));
    }

    @Test
    void conflictWithoutBodyIsRejectionWithoutCode() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/reserves"))
                .andRespond(withStatus(HttpStatus.CONFLICT));

        OperationResult result = client.reserve(operationId, accountId, 500);
        assertThat(result.outcome()).isEqualTo(OperationResult.Outcome.REJECTED);
        assertThat(result.code()).isNull();
    }

    @Test
    void notFoundOnMutationIsRejection() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/credits"))
                .andRespond(withResourceNotFound());
        assertThat(client.credit(operationId, accountId, 1))
                .isEqualTo(OperationResult.rejected("NOT_FOUND"));
    }

    @Test
    void notFoundWithCodeOnMutation() {
        UUID reserveId = UUID.randomUUID();
        server.expect(requestTo(BASE + "/api/v1/reserves/" + reserveId + "/cancel"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":\"RESERVE_NOT_FOUND\"}"));
        assertThat(client.cancelReserve(operationId, reserveId))
                .isEqualTo(OperationResult.rejected("RESERVE_NOT_FOUND"));
    }

    @Test
    void commitAndCreditUseOwnUrls() {
        UUID reserveId = UUID.randomUUID();
        server.expect(requestTo(BASE + "/api/v1/reserves/" + reserveId + "/commit"))
                .andExpect(jsonPath("$.operationId").value(operationId.toString()))
                .andRespond(withSuccess(operationJson("SUCCEEDED", null), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/credits"))
                .andRespond(withSuccess(operationJson("SUCCEEDED", null), MediaType.APPLICATION_JSON));

        assertThat(client.commitReserve(operationId, reserveId).isSucceeded()).isTrue();
        assertThat(client.credit(operationId, accountId, 100).isSucceeded()).isTrue();
        server.verify();
    }

    @Test
    void serverErrorMeansUnknownOutcome() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/reserves"))
                .andRespond(withServerError());
        assertThatThrownBy(() -> client.reserve(operationId, accountId, 1))
                .isInstanceOf(ExternalServiceUnavailableException.class);
    }

    @Test
    void tooManyRequestsMeansUnavailable() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/reserves"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        assertThatThrownBy(() -> client.reserve(operationId, accountId, 1))
                .isInstanceOf(ExternalServiceUnavailableException.class);
    }

    @Test
    void timeoutMeansUnknownOutcome() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/reserves"))
                .andRespond(request -> {
                    throw new SocketTimeoutException("Read timed out");
                });
        assertThatThrownBy(() -> client.reserve(operationId, accountId, 1))
                .isInstanceOf(ExternalServiceUnavailableException.class)
                .hasMessageContaining("accounts");
    }

    @Test
    void emptySuccessBodyIsNotTrusted() {
        server.expect(requestTo(BASE + "/api/v1/accounts/" + accountId + "/reserves"))
                .andRespond(withSuccess());
        assertThatThrownBy(() -> client.reserve(operationId, accountId, 1))
                .isInstanceOf(ExternalServiceUnavailableException.class);
    }

    // ---------- выяснение исхода ----------

    @Test
    void getOperationFound() {
        server.expect(requestTo(BASE + "/api/v1/operations/" + operationId))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(operationJson("SUCCEEDED", null), MediaType.APPLICATION_JSON));
        assertThat(client.getOperation(operationId).isSucceeded()).isTrue();
    }

    @Test
    void getOperationNotFound() {
        server.expect(requestTo(BASE + "/api/v1/operations/" + operationId)).andRespond(withResourceNotFound());
        assertThat(client.getOperation(operationId).isNotFound()).isTrue();
    }

    // ---------- circuit breaker ----------

    @Test
    void openCircuitBreakerFailsFastWithoutCall() {
        breaker.transitionToOpenState();
        // Ни одного ожидаемого запроса: если клиент всё же позвонит, тест упадёт
        assertThatThrownBy(() -> client.getAccount(accountId))
                .isInstanceOf(ExternalServiceUnavailableException.class)
                .hasMessageContaining("circuit breaker");
        server.verify();
    }
}
