package ru.kubsu.payments.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import ru.kubsu.payments.application.port.AccountInfo;
import ru.kubsu.payments.application.port.AccountsErrorCodes;
import ru.kubsu.payments.application.port.AccountsPort;
import ru.kubsu.payments.application.port.ExternalServiceUnavailableException;
import ru.kubsu.payments.application.port.OperationResult;
import ru.kubsu.payments.application.port.OutboxEvent;
import ru.kubsu.payments.application.port.TransferStore;
import ru.kubsu.payments.config.PaymentsProperties;
import ru.kubsu.payments.domain.OperationIds;
import ru.kubsu.payments.domain.RejectReason;
import ru.kubsu.payments.domain.StatusChange;
import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.domain.TransferStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static ru.kubsu.payments.domain.TransferStatus.APPROVED;
import static ru.kubsu.payments.domain.TransferStatus.CANCELLING;
import static ru.kubsu.payments.domain.TransferStatus.COMPLETED;
import static ru.kubsu.payments.domain.TransferStatus.DEBITED;
import static ru.kubsu.payments.domain.TransferStatus.REFUNDED;
import static ru.kubsu.payments.domain.TransferStatus.REFUNDING;
import static ru.kubsu.payments.domain.TransferStatus.REJECTED;
import static ru.kubsu.payments.domain.TransferStatus.RESERVED;

/**
 * Оркестратор перевода (сага). Сердце сервиса.
 *
 * Как он работает:
 * <ol>
 *   <li>Получает уже арендованный перевод (см. {@link TransferStore}).</li>
 *   <li>По текущему состоянию решает, какой шаг сделать, и делает его:
 *       один вызов во внешний сервис.</li>
 *   <li>По результату либо переводит перевод в следующее состояние и сразу сохраняет
 *       в БД, либо откладывает шаг на потом (повтор с паузой).</li>
 *   <li>Повторяет, пока перевод не завершится или шаг не придётся отложить.</li>
 * </ol>
 *
 * Состояние сохраняется после каждого шага. Поэтому если под упадёт в любой момент,
 * другой под продолжит перевод с последнего сохранённого шага.
 * А раз каждый вызов в accounts несёт детерминированный operationId, повтор шага
 * после падения не проведёт операцию дважды.
 *
 * Сетевые вызовы делаются вне транзакции БД. Держать транзакцию открытой,
 * пока ждём ответа по сети, нельзя: это держит блокировки и соединения из пула.
 */
@Component
public class TransferProcessor {

    private static final Logger log = LoggerFactory.getLogger(TransferProcessor.class);

    private final AccountsPort accounts;
    private final AntifraudDecider antifraud;
    private final TransferStore store;
    private final TransferEventFactory events;
    private final BackoffPolicy backoff;
    private final PaymentsMetrics metrics;
    private final Clock clock;
    private final Duration lease;
    private final int maxStepsPerRun;

    public TransferProcessor(AccountsPort accounts,
                             AntifraudDecider antifraud,
                             TransferStore store,
                             TransferEventFactory events,
                             BackoffPolicy backoff,
                             PaymentsMetrics metrics,
                             Clock clock,
                             PaymentsProperties properties) {
        this.accounts = accounts;
        this.antifraud = antifraud;
        this.store = store;
        this.events = events;
        this.backoff = backoff;
        this.metrics = metrics;
        this.clock = clock;
        this.lease = properties.worker().lease();
        this.maxStepsPerRun = properties.worker().maxStepsPerRun();
    }

    /**
     * Продвинуть перевод как можно дальше. Перевод должен быть арендован вызывающим кодом.
     */
    public void drive(Transfer transfer) {
        // transfer_id попадёт в каждую строку лога внутри (через MDC), удобно искать в Kibana.
        MDC.put("transfer_id", transfer.getId().toString());
        try {
            driveSteps(transfer);
        } finally {
            MDC.remove("transfer_id");
        }
    }

    private void driveSteps(Transfer transfer) {
        for (int i = 0; i < maxStepsPerRun; i++) {
            if (transfer.getStatus().isTerminal()) {
                store.releaseLease(transfer.getId(), transfer.getVersion());
                return;
            }

            StepDecision decision = decideNextStep(transfer);
            Instant now = clock.instant();

            switch (decision) {
                case Retry retry -> {
                    Duration delay = backoff.delayFor(transfer.getAttempts());
                    transfer.scheduleRetry(now.plus(delay), retry.outcomeUnknown(), now);
                    metrics.stepRetry(transfer.getStatus(), retry.outcomeUnknown());
                    log.warn("Шаг в состоянии {} не выполнен: {}. Повтор через {} мс",
                            transfer.getStatus(), retry.why(), delay.toMillis());
                    // Сохраняем время следующей попытки и снимаем аренду (leaseUntil = null):
                    // перевод подхватит воркер, когда подойдёт время.
                    save(transfer, null, null, null);
                    return;
                }
                case Move move -> {
                    StatusChange change = transfer.transitionTo(move.next(), move.reason(), now);
                    boolean terminal = transfer.getStatus().isTerminal();
                    // Событие пишется в outbox в той же транзакции, что и новый статус.
                    // Поэтому не бывает «статус сменился, а событие потерялось» и наоборот.
                    OutboxEvent event = terminal ? events.terminalEvent(transfer) : null;
                    // Пока перевод не завершён, продлеваем аренду и продолжаем сами.
                    Instant leaseUntil = terminal ? null : now.plus(lease);
                    if (!save(transfer, change, event, leaseUntil)) {
                        return;
                    }
                    metrics.transition(change);
                    log.info("Перевод: {} -> {}{}", change.from(), change.to(),
                            change.reason() == null ? "" : " (" + change.reason() + ")");
                    if (terminal) {
                        metrics.transferFinished(transfer);
                        return;
                    }
                }
            }
        }
        // Сделали много шагов подряд — отпускаем перевод, его продолжит воркер.
        store.releaseLease(transfer.getId(), transfer.getVersion());
    }

    private boolean save(Transfer transfer, StatusChange change, OutboxEvent event, Instant leaseUntil) {
        if (store.save(transfer, change, event, leaseUntil)) {
            return true;
        }
        // Версия в БД не совпала: пока мы работали, аренда истекла и перевод взял другой под.
        // Наш результат отбрасываем. Внешние вызовы были с теми же operationId, поэтому
        // другой под повторит их без двойного проведения.
        metrics.lostLease();
        log.warn("Перевод изменён другим экземпляром, результат шага отброшен");
        return false;
    }

    /** Решить, что делать с переводом в текущем состоянии, и выполнить один шаг. */
    StepDecision decideNextStep(Transfer transfer) {
        try {
            if (shouldCancelByDeadline(transfer)) {
                // Из CREATED резерв ещё не отправлялся, отменять нечего: сразу отказ.
                TransferStatus next = transfer.getStatus() == TransferStatus.CREATED ? REJECTED : CANCELLING;
                return new Move(next, RejectReason.DEADLINE_EXCEEDED);
            }
            return switch (transfer.getStatus()) {
                case CREATED -> stepCreated(transfer);
                case RESERVED -> stepReserved(transfer);
                case APPROVED -> stepApproved(transfer);
                case DEBITED -> stepDebited(transfer);
                case CANCELLING -> stepCancelling(transfer);
                case REFUNDING -> stepRefunding(transfer);
                case COMPLETED, REJECTED, REFUNDED ->
                        throw new IllegalStateException("Перевод уже завершён: " + transfer.getStatus());
            };
        } catch (OutcomeUnknownException e) {
            // Изменяющий запрос ушёл, ответа нет. В следующий раз сначала выясняем исход.
            return new Retry(true, e.getMessage());
        } catch (ExternalServiceUnavailableException e) {
            // Не удалось прочитать данные (или выяснить исход). Флаг «исход неизвестен»
            // не трогаем: если он был, он должен остаться.
            return new Retry(transfer.isOutcomeUnknown(), e.getMessage());
        } catch (RuntimeException e) {
            // Баг или сбой, который мы не предусмотрели. Перевод не бросаем: повторим позже.
            // Флаг ставим true из осторожности: так перед повтором исход будет выяснен.
            log.error("Неожиданная ошибка при обработке перевода", e);
            return new Retry(true, "unexpected error: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Отменяем по дедлайну, только пока деньги не списаны (CREATED/RESERVED/APPROVED)
     * и только если нет неизвестного исхода. Если подтверждение резерва было отправлено,
     * а ответа нет, деньги, возможно, уже списаны. Сначала выясняем это, потом решаем.
     */
    private boolean shouldCancelByDeadline(Transfer transfer) {
        return transfer.getStatus().isCancellableOnDeadline()
                && !transfer.isOutcomeUnknown()
                && transfer.isDeadlineExceeded(clock.instant());
    }

    // ------------------------------------------------------------------
    // Шаги стейт-машины
    // ------------------------------------------------------------------

    /** CREATED: проверить счета и зарезервировать сумму. */
    private StepDecision stepCreated(Transfer transfer) {
        // Если исход резерва неизвестен, счета мы уже проверили до отправки резерва.
        if (!transfer.isOutcomeUnknown()) {
            RejectReason problem = validateAccounts(transfer);
            if (problem != null) {
                return new Move(REJECTED, problem);
            }
        }
        UUID reserveOp = OperationIds.reserve(transfer.getId());
        OperationResult result = executeMutation(transfer, reserveOp,
                () -> accounts.reserve(reserveOp, transfer.getFromAccountId(), transfer.getAmount()));
        if (result.isSucceeded()) {
            return new Move(RESERVED, null);
        }
        // Резерв не создан, значит денег не трогали: отказ без отмены.
        return new Move(REJECTED, reserveRejectReason(result.code()));
    }

    /**
     * Бизнес-проверки счетов.
     * Чужой счёт и несуществующий счёт дают одну и ту же причину, чтобы через API
     * нельзя было узнать, существует ли чужой счёт.
     *
     * @return причина отказа или null, если всё в порядке
     */
    private RejectReason validateAccounts(Transfer transfer) {
        Optional<AccountInfo> from = accounts.getAccount(transfer.getFromAccountId());
        if (from.isEmpty() || !from.get().ownerId().equals(transfer.getUserId())) {
            return RejectReason.SENDER_ACCOUNT_NOT_FOUND;
        }
        if (from.get().status() != AccountInfo.Status.ACTIVE) {
            return RejectReason.SENDER_ACCOUNT_UNAVAILABLE;
        }
        Optional<AccountInfo> to = accounts.getAccount(transfer.getToAccountId());
        if (to.isEmpty()) {
            return RejectReason.RECEIVER_ACCOUNT_NOT_FOUND;
        }
        AccountInfo.Status toStatus = to.get().status();
        if (toStatus == AccountInfo.Status.CLOSED || toStatus == AccountInfo.Status.BLOCKED) {
            return RejectReason.RECEIVER_ACCOUNT_UNAVAILABLE;
        }
        return null;
    }

    /** RESERVED: спросить антифрод (с запасным решением при его недоступности). */
    private StepDecision stepReserved(Transfer transfer) {
        AntifraudDecider.Decision decision = antifraud.decide(transfer);
        transfer.recordFraudDecisionSource(decision.source());
        if (decision.allowed()) {
            return new Move(APPROVED, null);
        }
        // Деньги зарезервированы, поэтому не сразу REJECTED, а сначала отмена резерва.
        return new Move(CANCELLING, decision.reason());
    }

    /** APPROVED: подтвердить резерв, то есть списать деньги у отправителя. */
    private StepDecision stepApproved(Transfer transfer) {
        UUID reserveOp = OperationIds.reserve(transfer.getId());
        UUID commitOp = OperationIds.commit(transfer.getId());
        OperationResult result = executeMutation(transfer, commitOp,
                () -> accounts.commitReserve(commitOp, reserveOp));
        if (result.isSucceeded()) {
            return new Move(DEBITED, null);
        }
        // Списание не прошло. Резерв мог остаться (например, счёт заблокировали),
        // поэтому отменяем его. Отмена несуществующего резерва безопасна.
        return new Move(CANCELLING, commitRejectReason(result.code()));
    }

    /** DEBITED: зачислить деньги получателю. Дедлайн здесь не действует: деньги уже списаны. */
    private StepDecision stepDebited(Transfer transfer) {
        UUID creditOp = OperationIds.credit(transfer.getId());
        OperationResult result = executeMutation(transfer, creditOp,
                () -> accounts.credit(creditOp, transfer.getToAccountId(), transfer.getAmount()));
        if (result.isSucceeded()) {
            return new Move(COMPLETED, null);
        }
        log.warn("Зачисление отклонено accounts с кодом {}, возвращаем деньги", result.code());
        return new Move(REFUNDING, RejectReason.CREDIT_FAILED);
    }

    /** CANCELLING: отменить резерв и отклонить перевод. */
    private StepDecision stepCancelling(Transfer transfer) {
        UUID reserveOp = OperationIds.reserve(transfer.getId());
        UUID cancelOp = OperationIds.cancel(transfer.getId());
        OperationResult result = executeMutation(transfer, cancelOp,
                () -> accounts.cancelReserve(cancelOp, reserveOp));
        if (!result.isSucceeded() && AccountsErrorCodes.RESERVE_ALREADY_COMMITTED.equals(result.code())) {
            // Резерв успели подтвердить (гонка с «зависшим» экземпляром).
            // Деньги списаны — их нужно вернуть.
            log.warn("Резерв уже подтверждён, отмена невозможна, переходим к возврату");
            return new Move(REFUNDING, null);
        }
        // Резерв отменён, или его уже нет (истёк, не создавался). Денег не списано.
        return new Move(REJECTED, null);
    }

    /** REFUNDING: вернуть деньги отправителю. Пытаемся, пока не получится. */
    private StepDecision stepRefunding(Transfer transfer) {
        UUID refundOp = OperationIds.refund(transfer.getId());
        OperationResult result = executeMutation(transfer, refundOp,
                () -> accounts.credit(refundOp, transfer.getFromAccountId(), transfer.getAmount()));
        if (result.isSucceeded()) {
            return new Move(REFUNDED, null);
        }
        // Отказ при возврате — ненормальная ситуация. Счёт отправителя не может закрыться
        // за секунды после списания (accounts закрывает счёт только после 30 дней без операций),
        // поэтому на практике сюда попадаем лишь при ошибке в accounts.
        // Деньги терять нельзя: перевод остаётся в REFUNDING, шаг повторяется с паузой,
        // в лог пишется ошибка, а метрика step_retries{status="REFUNDING"} — повод для алерта.
        log.error("Возврат отклонён accounts с кодом {}, будет повтор", result.code());
        return new Retry(false, "refund rejected: " + result.code());
    }

    /**
     * Выполнить изменяющий вызов в accounts так, чтобы никогда не гадать о результате.
     *
     * <ul>
     *   <li>Если в прошлый раз ответа не было, сначала спрашиваем accounts о судьбе операции
     *       по её id. Если accounts операцию знает — берём фактический результат.
     *       Если не знает — запрос до него не дошёл, отправляем его снова (с тем же id).</li>
     *   <li>Если ответа нет и сейчас — бросаем {@link OutcomeUnknownException}:
     *       шаг повторится позже, и всё начнётся с выяснения.</li>
     * </ul>
     */
    private OperationResult executeMutation(Transfer transfer, UUID operationId,
                                            Supplier<OperationResult> call) {
        if (transfer.isOutcomeUnknown()) {
            OperationResult actual = accounts.getOperation(operationId);
            if (!actual.isNotFound()) {
                log.info("Выяснили фактический исход операции {}: {}", operationId, actual.outcome());
                return actual;
            }
            log.info("Операция {} до accounts не дошла, отправляем повторно", operationId);
        }
        try {
            OperationResult result = call.get();
            if (result.isNotFound()) {
                // На изменяющий запрос NOT_FOUND не ожидается; считаем это отказом.
                return OperationResult.rejected("NOT_FOUND");
            }
            return result;
        } catch (ExternalServiceUnavailableException e) {
            throw new OutcomeUnknownException(operationId, e);
        }
    }

    private static RejectReason reserveRejectReason(String code) {
        if (code == null) {
            return RejectReason.ACCOUNTS_REJECTED;
        }
        return switch (code) {
            case AccountsErrorCodes.INSUFFICIENT_FUNDS -> RejectReason.INSUFFICIENT_FUNDS;
            case AccountsErrorCodes.ACCOUNT_NOT_FOUND -> RejectReason.SENDER_ACCOUNT_NOT_FOUND;
            case AccountsErrorCodes.ACCOUNT_BLOCKED,
                 AccountsErrorCodes.ACCOUNT_CLOSED,
                 AccountsErrorCodes.ACCOUNT_NOT_ACTIVE -> RejectReason.SENDER_ACCOUNT_UNAVAILABLE;
            default -> RejectReason.ACCOUNTS_REJECTED;
        };
    }

    private static RejectReason commitRejectReason(String code) {
        if (code == null) {
            return RejectReason.ACCOUNTS_REJECTED;
        }
        return switch (code) {
            case AccountsErrorCodes.RESERVE_EXPIRED,
                 AccountsErrorCodes.RESERVE_NOT_FOUND,
                 AccountsErrorCodes.RESERVE_CANCELLED -> RejectReason.RESERVE_EXPIRED;
            case AccountsErrorCodes.INSUFFICIENT_FUNDS -> RejectReason.INSUFFICIENT_FUNDS;
            case AccountsErrorCodes.ACCOUNT_BLOCKED,
                 AccountsErrorCodes.ACCOUNT_CLOSED,
                 AccountsErrorCodes.ACCOUNT_NOT_ACTIVE -> RejectReason.SENDER_ACCOUNT_UNAVAILABLE;
            default -> RejectReason.ACCOUNTS_REJECTED;
        };
    }

    // ------------------------------------------------------------------
    // Результат одного шага
    // ------------------------------------------------------------------

    /** Что делать после шага. sealed: других вариантов нет, switch проверяет полноту. */
    sealed interface StepDecision permits Move, Retry {
    }

    /** Перейти в состояние {@code next}. */
    record Move(TransferStatus next, RejectReason reason) implements StepDecision {
    }

    /** Остаться в текущем состоянии и повторить шаг позже. */
    record Retry(boolean outcomeUnknown, String why) implements StepDecision {
    }

    /** Изменяющий запрос отправлен, но окончательного ответа нет. */
    static class OutcomeUnknownException extends RuntimeException {
        OutcomeUnknownException(UUID operationId, Throwable cause) {
            super("исход операции " + operationId + " неизвестен: " + cause.getMessage(), cause);
        }
    }
}
