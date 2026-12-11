package ru.kubsu.payments.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ru.kubsu.payments.application.exception.BusinessValidationException;
import ru.kubsu.payments.application.exception.IdempotencyConflictException;
import ru.kubsu.payments.application.exception.TransferNotFoundException;
import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.domain.TransferStatus;
import ru.kubsu.payments.support.InMemoryTransferStore;
import ru.kubsu.payments.support.MutableClock;
import ru.kubsu.payments.support.TestProperties;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class TransferServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");
    private static final UUID USER = UUID.randomUUID();
    private static final UUID FROM = UUID.randomUUID();
    private static final UUID TO = UUID.randomUUID();

    private InMemoryTransferStore store;
    private TransferWorker worker;
    private SimpleMeterRegistry registry;
    private TransferService service;

    @BeforeEach
    void setUp() {
        store = new InMemoryTransferStore();
        worker = mock(TransferWorker.class);
        registry = new SimpleMeterRegistry();
        service = new TransferService(store, worker, new PaymentsMetrics(registry),
                new MutableClock(NOW), TestProperties.properties());
    }

    private TransferService.CreateTransferCommand command(UUID key, long amount) {
        return new TransferService.CreateTransferCommand(USER, key, FROM, TO, amount);
    }

    @Test
    void createsTransferAndStartsProcessing() {
        TransferService.CreateResult result = service.create(command(UUID.randomUUID(), 500));

        Transfer t = result.transfer();
        assertThat(result.created()).isTrue();
        assertThat(t.getStatus()).isEqualTo(TransferStatus.CREATED);
        assertThat(t.getUserId()).isEqualTo(USER);
        assertThat(t.getAmount()).isEqualTo(500);
        assertThat(t.getDeadlineAt()).isEqualTo(NOW.plus(TestProperties.DEADLINE));
        verify(worker).kick(t.getId());
        assertThat(registry.counter("payments.transfers.created").count()).isEqualTo(1);
    }

    @Test
    void repeatedRequestReturnsSameTransfer() {
        UUID key = UUID.randomUUID();
        Transfer first = service.create(command(key, 500)).transfer();

        TransferService.CreateResult second = service.create(command(key, 500));

        assertThat(second.created()).isFalse();
        assertThat(second.transfer().getId()).isEqualTo(first.getId());
        // Обработка запускается только один раз
        verify(worker, times(1)).kick(any());
    }

    @Test
    void sameKeyWithDifferentBodyIsConflict() {
        UUID key = UUID.randomUUID();
        service.create(command(key, 500));

        assertThatThrownBy(() -> service.create(command(key, 700)))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void selfTransferIsRejected() {
        var cmd = new TransferService.CreateTransferCommand(USER, UUID.randomUUID(), FROM, FROM, 100);
        assertThatThrownBy(() -> service.create(cmd))
                .isInstanceOf(BusinessValidationException.class)
                .extracting("code").isEqualTo("SELF_TRANSFER");
        verify(worker, never()).kick(any());
    }

    @Test
    void nonPositiveAmountIsRejected() {
        assertThatThrownBy(() -> service.create(command(UUID.randomUUID(), 0)))
                .isInstanceOf(BusinessValidationException.class)
                .extracting("code").isEqualTo("INVALID_AMOUNT");
    }

    @Test
    void getReturnsOwnTransfer() {
        Transfer created = service.create(command(UUID.randomUUID(), 500)).transfer();
        assertThat(service.get(created.getId(), USER).getId()).isEqualTo(created.getId());
    }

    @Test
    void foreignTransferLooksNotFound() {
        Transfer created = service.create(command(UUID.randomUUID(), 500)).transfer();
        assertThatThrownBy(() -> service.get(created.getId(), UUID.randomUUID()))
                .isInstanceOf(TransferNotFoundException.class);
        assertThatThrownBy(() -> service.get(UUID.randomUUID(), USER))
                .isInstanceOf(TransferNotFoundException.class);
    }

    @Test
    void requestHashDependsOnContent() {
        String a = TransferService.requestHash(command(UUID.randomUUID(), 500));
        String b = TransferService.requestHash(command(UUID.randomUUID(), 500));
        String c = TransferService.requestHash(command(UUID.randomUUID(), 501));
        // Ключ идемпотентности в хэш не входит, только содержимое
        assertThat(a).isEqualTo(b).hasSize(64);
        assertThat(a).isNotEqualTo(c);
    }
}
