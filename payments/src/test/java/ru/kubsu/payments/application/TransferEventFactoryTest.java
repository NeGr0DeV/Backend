package ru.kubsu.payments.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import ru.kubsu.payments.application.port.OutboxEvent;
import ru.kubsu.payments.domain.RejectReason;
import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.domain.TransferStatus;
import ru.kubsu.payments.support.Transfers;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransferEventFactoryTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper();
    private final TransferEventFactory factory = new TransferEventFactory(mapper);

    @Test
    void completedEvent() throws Exception {
        Transfer t = Transfers.newTransfer(NOW, 1234);
        t.transitionTo(TransferStatus.RESERVED, null, NOW);
        t.transitionTo(TransferStatus.APPROVED, null, NOW);
        t.transitionTo(TransferStatus.DEBITED, null, NOW);
        t.transitionTo(TransferStatus.COMPLETED, null, NOW.plusSeconds(1));

        OutboxEvent event = factory.terminalEvent(t);

        assertThat(event.eventType()).isEqualTo("TransferCompleted");
        assertThat(event.routingKey()).isEqualTo("transfer.completed");
        assertThat(event.aggregateId()).isEqualTo(t.getId());
        assertThat(event.createdAt()).isEqualTo(NOW.plusSeconds(1));

        JsonNode json = mapper.readTree(event.payload());
        assertThat(json.get("eventId").asText()).isEqualTo(event.id().toString());
        assertThat(json.get("transferId").asText()).isEqualTo(t.getId().toString());
        assertThat(json.get("amount").asLong()).isEqualTo(1234);
        assertThat(json.get("currency").asText()).isEqualTo("RUB");
        assertThat(json.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(json.get("occurredAt").asText()).isEqualTo("2026-01-01T10:00:01Z");
    }

    @Test
    void rejectedEventCarriesReason() throws Exception {
        Transfer t = Transfers.newTransfer(NOW);
        t.transitionTo(TransferStatus.REJECTED, RejectReason.INSUFFICIENT_FUNDS, NOW);

        OutboxEvent event = factory.terminalEvent(t);

        assertThat(event.routingKey()).isEqualTo("transfer.rejected");
        assertThat(mapper.readTree(event.payload()).get("reason").asText()).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void refundedEvent() {
        Transfer t = Transfers.newTransfer(NOW);
        t.transitionTo(TransferStatus.RESERVED, null, NOW);
        t.transitionTo(TransferStatus.APPROVED, null, NOW);
        t.transitionTo(TransferStatus.DEBITED, null, NOW);
        t.transitionTo(TransferStatus.REFUNDING, RejectReason.CREDIT_FAILED, NOW);
        t.transitionTo(TransferStatus.REFUNDED, null, NOW);

        assertThat(factory.terminalEvent(t).routingKey()).isEqualTo("transfer.refunded");
    }

    @Test
    void eventIdIsDeterministic() {
        Transfer t = Transfers.newTransfer(NOW);
        t.transitionTo(TransferStatus.REJECTED, RejectReason.FRAUD_DENIED, NOW);
        assertThat(factory.terminalEvent(t).id()).isEqualTo(factory.terminalEvent(t).id());
    }

    @Test
    void nonTerminalStatusIsAnError() {
        Transfer t = Transfers.newTransfer(NOW);
        assertThatThrownBy(() -> factory.terminalEvent(t)).isInstanceOf(IllegalArgumentException.class);
    }
}
