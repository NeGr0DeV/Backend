package ru.kubsu.payments.adapter.antifraud;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import ru.kubsu.payments.application.port.AntifraudPort;
import ru.kubsu.payments.application.port.ExternalServiceUnavailableException;

import java.net.SocketTimeoutException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AntifraudHttpClientTest {

    private static final String URL = "http://antifraud/api/v1/checks";

    private MockRestServiceServer server;
    private CircuitBreaker breaker;
    private AntifraudHttpClient client;
    private final AntifraudPort.CheckRequest request = new AntifraudPort.CheckRequest(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 700);

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        breaker = CircuitBreaker.ofDefaults("antifraud-test");
        client = new AntifraudHttpClient(builder.baseUrl("http://antifraud").build(), breaker);
    }

    @Test
    void allow() {
        server.expect(requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.transactionId").value(request.transactionId().toString()))
                .andExpect(jsonPath("$.amount").value(700))
                .andRespond(withSuccess("{\"decision\":\"ALLOW\"}", MediaType.APPLICATION_JSON));

        AntifraudPort.CheckResult result = client.check(request);

        assertThat(result.allowed()).isTrue();
        assertThat(result.reasons()).isEmpty();
        server.verify();
    }

    @Test
    void denyWithReasons() {
        server.expect(requestTo(URL)).andRespond(withSuccess(
                "{\"decision\":\"DENY\",\"reasons\":[\"ACCOUNT_115FZ\"]}", MediaType.APPLICATION_JSON));

        AntifraudPort.CheckResult result = client.check(request);

        assertThat(result.allowed()).isFalse();
        assertThat(result.reasons()).containsExactly("ACCOUNT_115FZ");
    }

    @Test
    void serverError() {
        server.expect(requestTo(URL)).andRespond(withServerError());
        assertThatThrownBy(() -> client.check(request)).isInstanceOf(ExternalServiceUnavailableException.class);
    }

    @Test
    void responseWithoutDecision() {
        server.expect(requestTo(URL)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.check(request)).isInstanceOf(ExternalServiceUnavailableException.class);
    }

    @Test
    void timeout() {
        server.expect(requestTo(URL)).andRespond(req -> {
            throw new SocketTimeoutException("Read timed out");
        });
        assertThatThrownBy(() -> client.check(request)).isInstanceOf(ExternalServiceUnavailableException.class);
    }

    @Test
    void openBreaker() {
        breaker.transitionToOpenState();
        assertThatThrownBy(() -> client.check(request))
                .isInstanceOf(ExternalServiceUnavailableException.class)
                .hasMessageContaining("circuit breaker");
    }
}
