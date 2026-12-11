package ru.kubsu.payments.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransferTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");
    private static final UUID A = UUID.randomUUID();
    private static final UUID B = UUID.randomUUID();

    private Transfer newTransfer() {
        return Transfer.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "h",
                A, B, 500, NOW, NOW.plusSeconds(30));
    }

    @Test
    void createdTransferStartsInCreated() {
        Transfer t = newTransfer();
        assertThat(t.getStatus()).isEqualTo(TransferStatus.CREATED);
        assertThat(t.getAttempts()).isZero();
        assertThat(t.isOutcomeUnknown()).isFalse();
        assertThat(t.getNextAttemptAt()).isEqualTo(NOW);
        assertThat(t.getFinishedAt()).isNull();
        assertThat(t.getVersion()).isZero();
    }

    @Test
    void cannotTransferToSameAccount() {
        assertThatThrownBy(() -> Transfer.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "h", A, A, 100, NOW, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void amountMustBePositive() {
        assertThatThrownBy(() -> Transfer.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "h", A, B, 0, NOW, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void transitionResetsRetryStateAndReturnsChange() {
        Transfer t = newTransfer();
        t.scheduleRetry(NOW.plusSeconds(5), true, NOW);
        assertThat(t.getAttempts()).isEqualTo(1);
        assertThat(t.isOutcomeUnknown()).isTrue();

        Instant later = NOW.plusSeconds(1);
        StatusChange change = t.transitionTo(TransferStatus.RESERVED, null, later);

        assertThat(change.from()).isEqualTo(TransferStatus.CREATED);
        assertThat(change.to()).isEqualTo(TransferStatus.RESERVED);
        assertThat(change.transferId()).isEqualTo(t.getId());
        assertThat(t.getAttempts()).isZero();
        assertThat(t.isOutcomeUnknown()).isFalse();
        assertThat(t.getNextAttemptAt()).isEqualTo(later);
        assertThat(t.getUpdatedAt()).isEqualTo(later);
        assertThat(t.getFinishedAt()).isNull();
    }

    @Test
    void reasonIsKeptWhenNextTransitionHasNoReason() {
        Transfer t = newTransfer();
        t.transitionTo(TransferStatus.RESERVED, null, NOW);
        t.transitionTo(TransferStatus.CANCELLING, RejectReason.FRAUD_DENIED, NOW);
        StatusChange change = t.transitionTo(TransferStatus.REJECTED, null, NOW);

        assertThat(t.getReason()).isEqualTo(RejectReason.FRAUD_DENIED);
        assertThat(change.reason()).isEqualTo(RejectReason.FRAUD_DENIED);
    }

    @Test
    void terminalTransitionSetsFinishedAt() {
        Transfer t = newTransfer();
        Instant at = NOW.plusSeconds(2);
        t.transitionTo(TransferStatus.REJECTED, RejectReason.INSUFFICIENT_FUNDS, at);
        assertThat(t.getFinishedAt()).isEqualTo(at);
    }

    @Test
    void illegalTransitionThrows() {
        Transfer t = newTransfer();
        assertThatThrownBy(() -> t.transitionTo(TransferStatus.COMPLETED, null, NOW))
                .isInstanceOf(IllegalTransitionException.class)
                .hasMessageContaining("CREATED -> COMPLETED");
    }

    @Test
    void deadline() {
        Transfer t = newTransfer();
        assertThat(t.isDeadlineExceeded(NOW.plusSeconds(30))).isFalse();
        assertThat(t.isDeadlineExceeded(NOW.plus(Duration.ofSeconds(31)))).isTrue();
    }

    @Test
    void fraudSourceAndVersion() {
        Transfer t = newTransfer();
        t.recordFraudDecisionSource(FraudDecisionSource.FALLBACK);
        t.incrementVersion();
        assertThat(t.getFraudDecisionSource()).isEqualTo(FraudDecisionSource.FALLBACK);
        assertThat(t.getVersion()).isEqualTo(1);
    }
}
