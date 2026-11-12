package ru.kubsu.payments.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import ru.kubsu.payments.application.port.OutboxStore;
import ru.kubsu.payments.application.port.TransferStore;
import ru.kubsu.payments.support.MutableClock;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BacklogMonitorTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    @Test
    void refreshUpdatesGauges() {
        TransferStore transfers = mock(TransferStore.class);
        OutboxStore outbox = mock(OutboxStore.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        when(transfers.countInProgress()).thenReturn(7L);
        when(transfers.countOverdue(NOW)).thenReturn(2L);
        when(outbox.countPending()).thenReturn(11L);

        new BacklogMonitor(transfers, outbox, new PaymentsMetrics(registry), new MutableClock(NOW)).refresh();

        assertThat(registry.get("payments.transfers.in_progress").gauge().value()).isEqualTo(7);
        assertThat(registry.get("payments.transfers.overdue").gauge().value()).isEqualTo(2);
        assertThat(registry.get("payments.outbox.pending").gauge().value()).isEqualTo(11);
    }

    @Test
    void databaseFailureIsSwallowed() {
        TransferStore transfers = mock(TransferStore.class);
        when(transfers.countInProgress()).thenThrow(new IllegalStateException("db down"));
        when(transfers.countOverdue(any())).thenReturn(0L);
        BacklogMonitor monitor = new BacklogMonitor(transfers, mock(OutboxStore.class),
                new PaymentsMetrics(new SimpleMeterRegistry()), new MutableClock(NOW));

        assertThatCode(monitor::refresh).doesNotThrowAnyException();
    }
}
