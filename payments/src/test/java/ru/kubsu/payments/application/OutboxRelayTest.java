package ru.kubsu.payments.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ru.kubsu.payments.application.port.EventPublisher;
import ru.kubsu.payments.application.port.OutboxEvent;
import ru.kubsu.payments.application.port.OutboxStore;
import ru.kubsu.payments.support.MutableClock;
import ru.kubsu.payments.support.TestProperties;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxRelayTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    private OutboxStore store;
    private EventPublisher publisher;
    private SimpleMeterRegistry registry;
    private OutboxRelay relay;

    @BeforeEach
    void setUp() {
        store = mock(OutboxStore.class);
        publisher = mock(EventPublisher.class);
        registry = new SimpleMeterRegistry();
        relay = new OutboxRelay(store, publisher, new PaymentsMetrics(registry),
                new MutableClock(NOW), TestProperties.properties());
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventsArePassedToPublisher() {
        OutboxEvent event = new OutboxEvent(UUID.randomUUID(), UUID.randomUUID(), "TransferCompleted",
                "transfer.completed", "{}", NOW);
        // Хранилище вызывает переданный ему Consumer: проверяем, что это publisher.publish
        when(store.publishBatch(eq(100), any())).thenAnswer(inv -> {
            ((Consumer<OutboxEvent>) inv.getArgument(1)).accept(event);
            return 1;
        });

        relay.relay();

        verify(publisher).publish(event);
        assertThat(registry.counter("payments.outbox.published").count()).isEqualTo(1);
    }

    @Test
    void fullBatchTriggersNextBatchImmediately() {
        when(store.publishBatch(eq(100), any())).thenReturn(100, 100, 3);

        relay.relay();

        verify(store, times(3)).publishBatch(eq(100), any());
        assertThat(registry.counter("payments.outbox.published").count()).isEqualTo(203);
    }

    @Test
    void cleanupDeletesOldPublishedEvents() {
        when(store.deletePublishedBefore(any())).thenReturn(5);
        relay.cleanup();
        verify(store).deletePublishedBefore(NOW.minus(Duration.ofDays(7)));
    }
}
