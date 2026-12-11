package ru.kubsu.payments.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import ru.kubsu.payments.application.port.AntifraudPort;
import ru.kubsu.payments.application.port.ExternalServiceUnavailableException;
import ru.kubsu.payments.domain.FraudDecisionSource;
import ru.kubsu.payments.domain.RejectReason;
import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.support.TestProperties;
import ru.kubsu.payments.support.Transfers;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AntifraudDeciderTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    private AntifraudPort port;
    private SimpleMeterRegistry registry;
    private AntifraudDecider decider;

    @BeforeEach
    void setUp() {
        port = mock(AntifraudPort.class);
        registry = new SimpleMeterRegistry();
        decider = new AntifraudDecider(port, new PaymentsMetrics(registry), TestProperties.properties());
    }

    @Test
    void allowFromAntifraud() {
        when(port.check(any())).thenReturn(new AntifraudPort.CheckResult(true, List.of()));
        Transfer t = Transfers.newTransfer(NOW);

        AntifraudDecider.Decision decision = decider.decide(t);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.source()).isEqualTo(FraudDecisionSource.ANTIFRAUD);
        // В антифрод уходит id перевода как id транзакции: повтор он узнает
        ArgumentCaptor<AntifraudPort.CheckRequest> captor = ArgumentCaptor.forClass(AntifraudPort.CheckRequest.class);
        verify(port).check(captor.capture());
        assertThat(captor.getValue().transactionId()).isEqualTo(t.getId());
        assertThat(captor.getValue().amount()).isEqualTo(t.getAmount());
    }

    @Test
    void denyFromAntifraud() {
        when(port.check(any())).thenReturn(new AntifraudPort.CheckResult(false, List.of("BLACKLIST")));

        AntifraudDecider.Decision decision = decider.decide(Transfers.newTransfer(NOW));

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).isEqualTo(RejectReason.FRAUD_DENIED);
        assertThat(registry.find("payments.antifraud.decisions")
                .tags("source", "ANTIFRAUD", "decision", "DENY").counter().count()).isEqualTo(1);
    }

    @Test
    void fallbackAllowsUpToLimitInclusive() {
        when(port.check(any())).thenThrow(new ExternalServiceUnavailableException("antifraud", "timeout"));

        AntifraudDecider.Decision decision = decider.decide(Transfers.newTransfer(NOW, TestProperties.FALLBACK_LIMIT));

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.source()).isEqualTo(FraudDecisionSource.FALLBACK);
    }

    @Test
    void fallbackRejectsAboveLimit() {
        when(port.check(any())).thenThrow(new ExternalServiceUnavailableException("antifraud", "timeout"));

        AntifraudDecider.Decision decision =
                decider.decide(Transfers.newTransfer(NOW, TestProperties.FALLBACK_LIMIT + 1));

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.source()).isEqualTo(FraudDecisionSource.FALLBACK);
        assertThat(decision.reason()).isEqualTo(RejectReason.ANTIFRAUD_UNAVAILABLE);
        assertThat(registry.find("payments.antifraud.decisions")
                .tags("source", "FALLBACK", "decision", "DENY").counter().count()).isEqualTo(1);
    }
}
