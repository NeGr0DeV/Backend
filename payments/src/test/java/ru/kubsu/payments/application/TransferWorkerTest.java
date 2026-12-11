package ru.kubsu.payments.application;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import ru.kubsu.payments.application.port.TransferStore;
import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.support.MutableClock;
import ru.kubsu.payments.support.TestProperties;
import ru.kubsu.payments.support.Transfers;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TransferWorkerTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    private TransferStore store;
    private TransferProcessor processor;
    private ThreadPoolTaskExecutor executor;
    private TransferWorker worker;

    @BeforeEach
    void setUp() {
        store = mock(TransferStore.class);
        processor = mock(TransferProcessor.class);
        executor = mock(ThreadPoolTaskExecutor.class);
        // Исполнитель выполняет задачу сразу в потоке теста: проще проверять
        doAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        when(executor.getMaxPoolSize()).thenReturn(4);
        worker = new TransferWorker(store, processor, executor, new MutableClock(NOW), TestProperties.properties());
    }

    @Test
    void kickClaimsAndDrivesTransfer() {
        Transfer t = Transfers.newTransfer(NOW);
        when(store.claimById(t.getId(), NOW, NOW.plus(TestProperties.LEASE), "test-instance"))
                .thenReturn(Optional.of(t));

        worker.kick(t.getId());

        verify(processor).drive(t);
    }

    @Test
    void kickDoesNothingWhenTransferIsBusy() {
        Transfer t = Transfers.newTransfer(NOW);
        when(store.claimById(any(), any(), any(), any())).thenReturn(Optional.empty());

        worker.kick(t.getId());

        verify(processor, never()).drive(any());
    }

    @Test
    void kickSurvivesFullPool() {
        doThrow(new TaskRejectedException("full")).when(executor).execute(any(Runnable.class));
        assertThatCode(() -> worker.kick(Transfers.newTransfer(NOW).getId())).doesNotThrowAnyException();
    }

    @Test
    void pollClaimsNoMoreThanFreeThreads() {
        when(executor.getActiveCount()).thenReturn(1);   // 4 - 1 = 3 свободных
        Transfer a = Transfers.newTransfer(NOW);
        Transfer b = Transfers.newTransfer(NOW);
        when(store.claimDue(eq(3), any(), any(), any())).thenReturn(List.of(a, b));

        worker.pollDue();

        verify(processor).drive(a);
        verify(processor).drive(b);
    }

    @Test
    void pollSkipsWhenNoFreeThreads() {
        when(executor.getActiveCount()).thenReturn(4);
        worker.pollDue();
        verify(store, never()).claimDue(anyInt(), any(), any(), any());
    }

    @Test
    void pollReleasesLeaseWhenPoolRejects() {
        Transfer t = Transfers.newTransfer(NOW);
        when(store.claimDue(anyInt(), any(), any(), any())).thenReturn(List.of(t));
        doThrow(new TaskRejectedException("full")).when(executor).execute(any(Runnable.class));

        worker.pollDue();

        verify(store).releaseLease(t.getId(), t.getVersion());
    }

    @Test
    void processingErrorDoesNotBreakWorker() {
        Transfer t = Transfers.newTransfer(NOW);
        when(store.claimDue(anyInt(), any(), any(), any())).thenReturn(List.of(t));
        doThrow(new IllegalStateException("db down")).when(processor).drive(t);

        assertThatCode(worker::pollDue).doesNotThrowAnyException();
    }
}
