package ru.kubsu.payments.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import ru.kubsu.payments.application.port.AccountInfo;
import ru.kubsu.payments.application.port.AccountsErrorCodes;
import ru.kubsu.payments.application.port.AccountsPort;
import ru.kubsu.payments.application.port.AntifraudPort;
import ru.kubsu.payments.application.port.ExternalServiceUnavailableException;
import ru.kubsu.payments.application.port.OperationResult;
import ru.kubsu.payments.config.PaymentsProperties;
import ru.kubsu.payments.domain.FraudDecisionSource;
import ru.kubsu.payments.domain.OperationIds;
import ru.kubsu.payments.domain.RejectReason;
import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.domain.TransferStatus;
import ru.kubsu.payments.support.InMemoryTransferStore;
import ru.kubsu.payments.support.MutableClock;
import ru.kubsu.payments.support.TestProperties;
import ru.kubsu.payments.support.Transfers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static ru.kubsu.payments.support.Transfers.FROM;
import static ru.kubsu.payments.support.Transfers.TO;
import static ru.kubsu.payments.support.Transfers.USER;

/**
 * Тесты оркестратора перевода — главные тесты сервиса.
 *
 * Accounts и antifraud заменены моками Mockito, БД — хранилищем в памяти,
 * время — часами, которые двигает сам тест. Поэтому любой сценарий сбоя
 * (таймаут, отказ, истёкший дедлайн, падение пода) воспроизводится
 * детерминированно и за миллисекунды.
 */
class TransferProcessorTest {

    private static final Instant START = Instant.parse("2026-01-01T10:00:00Z");

    private AccountsPort accounts;
    private AntifraudPort antifraudPort;
    private InMemoryTransferStore store;
    private MutableClock clock;
    private SimpleMeterRegistry registry;
    private TransferProcessor processor;

    @BeforeEach
    void setUp() {
        createProcessor(TestProperties.properties());
    }

    private void createProcessor(PaymentsProperties props) {
        accounts = mock(AccountsPort.class);
        antifraudPort = mock(AntifraudPort.class);
        store = new InMemoryTransferStore();
        clock = new MutableClock(START);
        registry = new SimpleMeterRegistry();
        PaymentsMetrics metrics = new PaymentsMetrics(registry);
        // Генератор, всегда возвращающий 0: пауза предсказуема (ровно половина от расчётной)
        BackoffPolicy backoff = new BackoffPolicy(props.retry().baseDelay(), props.retry().maxDelay(),
                () -> fixedRandom());
        processor = new TransferProcessor(accounts,
                new AntifraudDecider(antifraudPort, metrics, props),
                store,
                new TransferEventFactory(new ObjectMapper()),
                backoff,
                metrics,
                clock,
                props);
    }

    private static RandomGenerator fixedRandom() {
        return new RandomGenerator() {
            @Override
            public long nextLong() {
                return 0;
            }

            @Override
            public long nextLong(long bound) {
                return 0;
            }
        };
    }

    // ---------- вспомогательные методы ----------

    private Transfer givenTransfer(long amount) {
        return store.put(Transfers.newTransfer(clock.instant(), amount));
    }

    private Transfer givenTransfer() {
        return givenTransfer(10_000);
    }

    /** Повторно «подхватить» перевод из БД, как это сделал бы воркер. */
    private Transfer reload(Transfer t) {
        return store.get(t.getId());
    }

    private void accountsAreFine() {
        when(accounts.getAccount(FROM)).thenReturn(Optional.of(
                new AccountInfo(FROM, USER, AccountInfo.Status.ACTIVE)));
        when(accounts.getAccount(TO)).thenReturn(Optional.of(
                new AccountInfo(TO, UUID.randomUUID(), AccountInfo.Status.ACTIVE)));
        when(accounts.reserve(any(), any(), anyLong())).thenReturn(OperationResult.succeeded());
        when(accounts.commitReserve(any(), any())).thenReturn(OperationResult.succeeded());
        when(accounts.cancelReserve(any(), any())).thenReturn(OperationResult.succeeded());
        when(accounts.credit(any(), any(), anyLong())).thenReturn(OperationResult.succeeded());
    }

    private void antifraudAllows() {
        when(antifraudPort.check(any())).thenReturn(new AntifraudPort.CheckResult(true, List.of()));
    }

    private double counter(String name, String... tags) {
        var c = registry.find(name).tags(tags).counter();
        return c == null ? 0 : c.count();
    }

    // ------------------------------------------------------------------

    @Test
    void happyPathCompletesTransfer() {
        accountsAreFine();
        antifraudAllows();
        Transfer t = givenTransfer();

        processor.drive(t);

        Transfer saved = reload(t);
        assertThat(saved.getStatus()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(saved.getFraudDecisionSource()).isEqualTo(FraudDecisionSource.ANTIFRAUD);
        assertThat(saved.getFinishedAt()).isNotNull();

        // Каждый шаг — своя операция со своим детерминированным id
        UUID id = t.getId();
        verify(accounts).reserve(OperationIds.reserve(id), FROM, 10_000);
        verify(accounts).commitReserve(OperationIds.commit(id), OperationIds.reserve(id));
        verify(accounts).credit(OperationIds.credit(id), TO, 10_000);

        assertThat(store.history).extracting(c -> c.to()).containsExactly(
                TransferStatus.RESERVED, TransferStatus.APPROVED, TransferStatus.DEBITED, TransferStatus.COMPLETED);
        assertThat(store.outbox).hasSize(1);
        assertThat(store.outbox.get(0).eventType()).isEqualTo("TransferCompleted");
        // Завершённый перевод отпускает аренду
        assertThat(store.leaseOf(id)).isNull();

        assertThat(counter("payments.transfers.finished", "status", "COMPLETED")).isEqualTo(1);
        assertThat(registry.find("payments.transfer.duration").timer()).isNotNull();
    }

    @Nested
    class AccountValidation {

        @Test
        void foreignSenderAccountIsRejectedAsNotFound() {
            when(accounts.getAccount(FROM)).thenReturn(Optional.of(
                    new AccountInfo(FROM, UUID.randomUUID(), AccountInfo.Status.ACTIVE)));
            Transfer t = givenTransfer();

            processor.drive(t);

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.REJECTED);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.SENDER_ACCOUNT_NOT_FOUND);
            verify(accounts, never()).reserve(any(), any(), anyLong());
            assertThat(store.outbox.get(0).eventType()).isEqualTo("TransferRejected");
        }

        @Test
        void missingSenderAccount() {
            when(accounts.getAccount(FROM)).thenReturn(Optional.empty());
            Transfer t = givenTransfer();
            processor.drive(t);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.SENDER_ACCOUNT_NOT_FOUND);
        }

        @Test
        void blockedSenderAccount() {
            when(accounts.getAccount(FROM)).thenReturn(Optional.of(
                    new AccountInfo(FROM, USER, AccountInfo.Status.BLOCKED)));
            Transfer t = givenTransfer();
            processor.drive(t);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.SENDER_ACCOUNT_UNAVAILABLE);
        }

        @Test
        void closedReceiverAccount() {
            accountsAreFine();
            when(accounts.getAccount(TO)).thenReturn(Optional.of(
                    new AccountInfo(TO, UUID.randomUUID(), AccountInfo.Status.CLOSED)));
            Transfer t = givenTransfer();
            processor.drive(t);
            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.REJECTED);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.RECEIVER_ACCOUNT_UNAVAILABLE);
        }

        @Test
        void blockedReceiverAccount() {
            accountsAreFine();
            when(accounts.getAccount(TO)).thenReturn(Optional.of(
                    new AccountInfo(TO, UUID.randomUUID(), AccountInfo.Status.BLOCKED)));
            Transfer t = givenTransfer();
            processor.drive(t);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.RECEIVER_ACCOUNT_UNAVAILABLE);
        }

        @Test
        void missingReceiverAccount() {
            accountsAreFine();
            when(accounts.getAccount(TO)).thenReturn(Optional.empty());
            Transfer t = givenTransfer();
            processor.drive(t);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.RECEIVER_ACCOUNT_NOT_FOUND);
        }
    }

    @Test
    void insufficientFundsRejectsWithoutCancel() {
        accountsAreFine();
        when(accounts.reserve(any(), any(), anyLong()))
                .thenReturn(OperationResult.rejected(AccountsErrorCodes.INSUFFICIENT_FUNDS));
        Transfer t = givenTransfer();

        processor.drive(t);

        assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.REJECTED);
        assertThat(reload(t).getReason()).isEqualTo(RejectReason.INSUFFICIENT_FUNDS);
        // Резерв не создан — отменять нечего
        verify(accounts, never()).cancelReserve(any(), any());
    }

    @Test
    void unknownReserveRejectionCodeMapsToAccountsRejected() {
        accountsAreFine();
        when(accounts.reserve(any(), any(), anyLong())).thenReturn(OperationResult.rejected("SOMETHING_NEW"));
        Transfer t = givenTransfer();
        processor.drive(t);
        assertThat(reload(t).getReason()).isEqualTo(RejectReason.ACCOUNTS_REJECTED);
    }

    @Test
    void reserveRejectedBecauseAccountBlocked() {
        accountsAreFine();
        when(accounts.reserve(any(), any(), anyLong()))
                .thenReturn(OperationResult.rejected(AccountsErrorCodes.ACCOUNT_BLOCKED));
        Transfer t = givenTransfer();
        processor.drive(t);
        assertThat(reload(t).getReason()).isEqualTo(RejectReason.SENDER_ACCOUNT_UNAVAILABLE);
    }

    @Nested
    class Antifraud {

        @Test
        void denyCancelsReserve() {
            accountsAreFine();
            when(antifraudPort.check(any())).thenReturn(new AntifraudPort.CheckResult(false, List.of("TOO_OFTEN")));
            Transfer t = givenTransfer();

            processor.drive(t);

            Transfer saved = reload(t);
            assertThat(saved.getStatus()).isEqualTo(TransferStatus.REJECTED);
            assertThat(saved.getReason()).isEqualTo(RejectReason.FRAUD_DENIED);
            verify(accounts).cancelReserve(OperationIds.cancel(t.getId()), OperationIds.reserve(t.getId()));
            verify(accounts, never()).commitReserve(any(), any());
        }

        @Test
        void unavailableAntifraudAllowsSmallAmount() {
            accountsAreFine();
            when(antifraudPort.check(any())).thenThrow(new ExternalServiceUnavailableException("antifraud", "timeout"));
            Transfer t = givenTransfer(TestProperties.FALLBACK_LIMIT);

            processor.drive(t);

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.COMPLETED);
            assertThat(reload(t).getFraudDecisionSource()).isEqualTo(FraudDecisionSource.FALLBACK);
        }

        @Test
        void unavailableAntifraudRejectsLargeAmount() {
            accountsAreFine();
            when(antifraudPort.check(any())).thenThrow(new ExternalServiceUnavailableException("antifraud", "timeout"));
            Transfer t = givenTransfer(TestProperties.FALLBACK_LIMIT + 1);

            processor.drive(t);

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.REJECTED);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.ANTIFRAUD_UNAVAILABLE);
            verify(accounts).cancelReserve(any(), any());
        }
    }

    @Nested
    class UnknownOutcome {

        @Test
        void reserveTimeoutIsRetriedLaterWithOutcomeCheck() {
            accountsAreFine();
            antifraudAllows();
            when(accounts.reserve(any(), any(), anyLong()))
                    .thenThrow(new ExternalServiceUnavailableException("accounts", "read timeout"));
            Transfer t = givenTransfer();

            processor.drive(t);

            Transfer saved = reload(t);
            assertThat(saved.getStatus()).isEqualTo(TransferStatus.CREATED);
            assertThat(saved.isOutcomeUnknown()).isTrue();
            assertThat(saved.getAttempts()).isEqualTo(1);
            // base 200 мс, jitter = 0 -> пауза 100 мс
            assertThat(saved.getNextAttemptAt()).isEqualTo(START.plusMillis(100));
            assertThat(store.leaseOf(t.getId())).isNull();
            assertThat(counter("payments.transfers.step_retries",
                    "status", "CREATED", "outcome_unknown", "true")).isEqualTo(1);

            // Следующая попытка: accounts говорит, что резерв на самом деле прошёл.
            when(accounts.getOperation(OperationIds.reserve(t.getId()))).thenReturn(OperationResult.succeeded());
            clock.advance(Duration.ofSeconds(1));
            processor.drive(reload(t));

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.COMPLETED);
            // Резерв отправлялся один раз: второй раз мы спросили, а не отправили.
            verify(accounts, times(1)).reserve(any(), any(), anyLong());
            // Счета при выяснении исхода повторно не проверяем
            verify(accounts, times(1)).getAccount(FROM);
        }

        @Test
        void operationNotReceivedIsResentWithSameId() {
            accountsAreFine();
            antifraudAllows();
            UUID[] seen = new UUID[2];
            when(accounts.reserve(any(), any(), anyLong()))
                    .thenAnswer(inv -> {
                        seen[0] = inv.getArgument(0);
                        throw new ExternalServiceUnavailableException("accounts", "connection reset");
                    })
                    .thenAnswer(inv -> {
                        seen[1] = inv.getArgument(0);
                        return OperationResult.succeeded();
                    });
            Transfer t = givenTransfer();
            processor.drive(t);

            when(accounts.getOperation(any())).thenReturn(OperationResult.notFound());
            processor.drive(reload(t));

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.COMPLETED);
            assertThat(seen[0]).isEqualTo(seen[1]).isEqualTo(OperationIds.reserve(t.getId()));
        }

        @Test
        void knownRejectionFromOperationCheckIsUsed() {
            accountsAreFine();
            when(accounts.reserve(any(), any(), anyLong()))
                    .thenThrow(new ExternalServiceUnavailableException("accounts", "timeout"));
            Transfer t = givenTransfer();
            processor.drive(t);

            when(accounts.getOperation(any()))
                    .thenReturn(OperationResult.rejected(AccountsErrorCodes.INSUFFICIENT_FUNDS));
            processor.drive(reload(t));

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.REJECTED);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.INSUFFICIENT_FUNDS);
        }

        @Test
        void unavailableOperationCheckKeepsOutcomeUnknown() {
            accountsAreFine();
            when(accounts.reserve(any(), any(), anyLong()))
                    .thenThrow(new ExternalServiceUnavailableException("accounts", "timeout"));
            Transfer t = givenTransfer();
            processor.drive(t);

            when(accounts.getOperation(any()))
                    .thenThrow(new ExternalServiceUnavailableException("accounts", "still down"));
            processor.drive(reload(t));

            Transfer saved = reload(t);
            assertThat(saved.getStatus()).isEqualTo(TransferStatus.CREATED);
            assertThat(saved.isOutcomeUnknown()).isTrue();
            assertThat(saved.getAttempts()).isEqualTo(2);
            // Вторая пауза в два раза длиннее первой (экспонента)
            assertThat(saved.getNextAttemptAt()).isEqualTo(START.plusMillis(200));
        }

        @Test
        void creditTimeoutResolvedAsSucceeded() {
            accountsAreFine();
            antifraudAllows();
            when(accounts.credit(any(), any(), anyLong()))
                    .thenThrow(new ExternalServiceUnavailableException("accounts", "timeout"));
            Transfer t = givenTransfer();
            processor.drive(t);
            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.DEBITED);

            when(accounts.getOperation(OperationIds.credit(t.getId()))).thenReturn(OperationResult.succeeded());
            processor.drive(reload(t));

            // Не возвращаем деньги вслепую: зачисление на самом деле прошло
            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.COMPLETED);
        }
    }

    @Test
    void readFailureRetriesWithoutUnknownOutcome() {
        when(accounts.getAccount(any())).thenThrow(new ExternalServiceUnavailableException("accounts", "503"));
        Transfer t = givenTransfer();

        processor.drive(t);

        Transfer saved = reload(t);
        assertThat(saved.getStatus()).isEqualTo(TransferStatus.CREATED);
        assertThat(saved.isOutcomeUnknown()).isFalse();
        assertThat(saved.getAttempts()).isEqualTo(1);
    }

    @Test
    void unexpectedErrorRetriesConservatively() {
        when(accounts.getAccount(any())).thenThrow(new IllegalStateException("bug"));
        Transfer t = givenTransfer();

        processor.drive(t);

        Transfer saved = reload(t);
        assertThat(saved.getStatus()).isEqualTo(TransferStatus.CREATED);
        assertThat(saved.isOutcomeUnknown()).isTrue();
    }

    @Nested
    class Compensation {

        @Test
        void failedCreditRefundsSender() {
            accountsAreFine();
            antifraudAllows();
            when(accounts.credit(any(), eq(TO), anyLong())).thenReturn(OperationResult.rejected("ACCOUNT_CLOSED"));
            when(accounts.credit(any(), eq(FROM), anyLong())).thenReturn(OperationResult.succeeded());
            Transfer t = givenTransfer();

            processor.drive(t);

            Transfer saved = reload(t);
            assertThat(saved.getStatus()).isEqualTo(TransferStatus.REFUNDED);
            assertThat(saved.getReason()).isEqualTo(RejectReason.CREDIT_FAILED);
            verify(accounts).credit(OperationIds.refund(t.getId()), FROM, 10_000);
            assertThat(store.outbox.get(0).eventType()).isEqualTo("TransferRefunded");
        }

        @Test
        void rejectedRefundKeepsRetrying() {
            accountsAreFine();
            antifraudAllows();
            when(accounts.credit(any(), eq(TO), anyLong())).thenReturn(OperationResult.rejected("ACCOUNT_CLOSED"));
            when(accounts.credit(any(), eq(FROM), anyLong())).thenReturn(OperationResult.rejected("ACCOUNT_CLOSED"));
            Transfer t = givenTransfer();

            processor.drive(t);

            Transfer saved = reload(t);
            assertThat(saved.getStatus()).isEqualTo(TransferStatus.REFUNDING);
            assertThat(saved.getAttempts()).isEqualTo(1);
            assertThat(store.outbox).isEmpty();
        }

        @Test
        void expiredReserveOnCommitCancelsAndRejects() {
            accountsAreFine();
            antifraudAllows();
            when(accounts.commitReserve(any(), any()))
                    .thenReturn(OperationResult.rejected(AccountsErrorCodes.RESERVE_EXPIRED));
            when(accounts.cancelReserve(any(), any()))
                    .thenReturn(OperationResult.rejected(AccountsErrorCodes.RESERVE_NOT_FOUND));
            Transfer t = givenTransfer();

            processor.drive(t);

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.REJECTED);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.RESERVE_EXPIRED);
        }

        @Test
        void commitRejectedForBlockedAccount() {
            accountsAreFine();
            antifraudAllows();
            when(accounts.commitReserve(any(), any()))
                    .thenReturn(OperationResult.rejected(AccountsErrorCodes.ACCOUNT_BLOCKED));
            Transfer t = givenTransfer();
            processor.drive(t);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.SENDER_ACCOUNT_UNAVAILABLE);
        }

        @Test
        void commitRejectedWithUnknownCode() {
            accountsAreFine();
            antifraudAllows();
            when(accounts.commitReserve(any(), any())).thenReturn(OperationResult.rejected(null));
            Transfer t = givenTransfer();
            processor.drive(t);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.ACCOUNTS_REJECTED);
        }

        @Test
        void cancelAfterRacingCommitLeadsToRefund() {
            accountsAreFine();
            when(antifraudPort.check(any())).thenReturn(new AntifraudPort.CheckResult(false, List.of()));
            when(accounts.cancelReserve(any(), any()))
                    .thenReturn(OperationResult.rejected(AccountsErrorCodes.RESERVE_ALREADY_COMMITTED));
            Transfer t = givenTransfer();

            processor.drive(t);

            Transfer saved = reload(t);
            assertThat(saved.getStatus()).isEqualTo(TransferStatus.REFUNDED);
            assertThat(saved.getReason()).isEqualTo(RejectReason.FRAUD_DENIED);
            verify(accounts).credit(OperationIds.refund(t.getId()), FROM, 10_000);
        }
    }

    @Nested
    class Deadline {

        @Test
        void createdTransferPastDeadlineIsRejectedWithoutCalls() {
            Transfer t = givenTransfer();
            clock.advance(TestProperties.DEADLINE.plusSeconds(1));

            processor.drive(t);

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.REJECTED);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.DEADLINE_EXCEEDED);
            verify(accounts, never()).getAccount(any());
        }

        @Test
        void reservedTransferPastDeadlineIsCancelled() {
            accountsAreFine();
            // Перевод уже зарезервирован, но до антифрода дело не дошло (например, под упал).
            Transfer t = Transfers.newTransfer(clock.instant());
            t.transitionTo(TransferStatus.RESERVED, null, clock.instant());
            t = store.put(t);
            clock.advance(TestProperties.DEADLINE.plusSeconds(1));

            processor.drive(t);

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.REJECTED);
            assertThat(reload(t).getReason()).isEqualTo(RejectReason.DEADLINE_EXCEEDED);
            verify(accounts).cancelReserve(any(), any());
            verify(antifraudPort, never()).check(any());
        }

        @Test
        void unknownCommitIsResolvedBeforeDeadlineCancel() {
            accountsAreFine();
            Transfer t = Transfers.newTransfer(clock.instant());
            t.transitionTo(TransferStatus.RESERVED, null, clock.instant());
            t.transitionTo(TransferStatus.APPROVED, null, clock.instant());
            t.scheduleRetry(clock.instant(), true, clock.instant());   // подтверждение ушло без ответа
            t = store.put(t);
            clock.advance(TestProperties.DEADLINE.plusSeconds(1));
            when(accounts.getOperation(OperationIds.commit(t.getId()))).thenReturn(OperationResult.succeeded());

            processor.drive(t);

            // Деньги уже списаны — отменять нельзя, доводим перевод до конца
            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.COMPLETED);
            verify(accounts, never()).cancelReserve(any(), any());
        }

        @Test
        void debitedTransferIgnoresDeadline() {
            accountsAreFine();
            Transfer t = Transfers.newTransfer(clock.instant());
            t.transitionTo(TransferStatus.RESERVED, null, clock.instant());
            t.transitionTo(TransferStatus.APPROVED, null, clock.instant());
            t.transitionTo(TransferStatus.DEBITED, null, clock.instant());
            t = store.put(t);
            clock.advance(Duration.ofHours(1));

            processor.drive(t);

            assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.COMPLETED);
        }
    }

    @Test
    void lostLeaseStopsProcessing() {
        accountsAreFine();
        antifraudAllows();
        Transfer t = givenTransfer();
        // Пока мы «работали», другой под изменил перевод
        store.bumpVersion(t.getId());

        processor.drive(t);

        assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.CREATED);
        assertThat(store.history).isEmpty();
        assertThat(counter("payments.transfers.lost_lease")).isEqualTo(1);
    }

    @Test
    void stepLimitReleasesLease() {
        createProcessor(TestProperties.properties(2));
        accountsAreFine();
        antifraudAllows();
        Transfer t = givenTransfer();

        processor.drive(t);

        assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.APPROVED);
        assertThat(store.releaseCalls).isEqualTo(1);
    }

    @Test
    void terminalTransferOnlyReleasesLease() {
        Transfer t = Transfers.newTransfer(clock.instant());
        t.transitionTo(TransferStatus.REJECTED, RejectReason.INSUFFICIENT_FUNDS, clock.instant());
        t = store.put(t);

        processor.drive(t);

        assertThat(store.releaseCalls).isEqualTo(1);
        verify(accounts, never()).getAccount(any());
    }

    @Test
    void decideOnTerminalTransferIsTreatedAsError() {
        Transfer t = Transfers.newTransfer(clock.instant());
        t.transitionTo(TransferStatus.REJECTED, null, clock.instant());
        assertThat(processor.decideNextStep(t)).isInstanceOf(TransferProcessor.Retry.class);
    }

    @Test
    void notFoundOnMutationIsTreatedAsRejection() {
        accountsAreFine();
        when(accounts.reserve(any(), any(), anyLong())).thenReturn(OperationResult.notFound());
        Transfer t = givenTransfer();
        processor.drive(t);
        assertThat(reload(t).getStatus()).isEqualTo(TransferStatus.REJECTED);
        assertThat(reload(t).getReason()).isEqualTo(RejectReason.ACCOUNTS_REJECTED);
    }
}
