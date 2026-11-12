package ru.kubsu.payments.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.kubsu.payments.domain.TransferStatus.*;

class TransferStatusTest {

    @ParameterizedTest(name = "{0} -> {1} разрешён")
    @CsvSource({
            "CREATED, RESERVED", "CREATED, REJECTED", "CREATED, CANCELLING",
            "RESERVED, APPROVED", "RESERVED, CANCELLING",
            "APPROVED, DEBITED", "APPROVED, CANCELLING",
            "DEBITED, COMPLETED", "DEBITED, REFUNDING",
            "CANCELLING, REJECTED", "CANCELLING, REFUNDING",
            "REFUNDING, REFUNDED"
    })
    void allowedTransitions(TransferStatus from, TransferStatus to) {
        assertThat(from.canTransitionTo(to)).isTrue();
    }

    @ParameterizedTest(name = "{0} -> {1} запрещён")
    @CsvSource({
            // после списания отклонить перевод нельзя — только довести или вернуть деньги
            "DEBITED, REJECTED", "DEBITED, CANCELLING",
            // перескакивать через шаги нельзя
            "CREATED, DEBITED", "RESERVED, COMPLETED", "CREATED, COMPLETED",
            // из терминальных состояний выхода нет
            "COMPLETED, REFUNDING", "REJECTED, CREATED", "REFUNDED, COMPLETED",
            "REFUNDING, REJECTED"
    })
    void forbiddenTransitions(TransferStatus from, TransferStatus to) {
        assertThat(from.canTransitionTo(to)).isFalse();
    }

    @Test
    void terminalStatuses() {
        assertThat(COMPLETED.isTerminal()).isTrue();
        assertThat(REJECTED.isTerminal()).isTrue();
        assertThat(REFUNDED.isTerminal()).isTrue();
        assertThat(CREATED.isTerminal()).isFalse();
        assertThat(DEBITED.isTerminal()).isFalse();
        assertThat(REFUNDING.isTerminal()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(TransferStatus.class)
    void terminalStatusesHaveNoTransitions(TransferStatus status) {
        if (status.isTerminal()) {
            for (TransferStatus next : TransferStatus.values()) {
                assertThat(status.canTransitionTo(next)).isFalse();
            }
        }
    }

    @Test
    void deadlineCancelsOnlyBeforeDebit() {
        assertThat(CREATED.isCancellableOnDeadline()).isTrue();
        assertThat(RESERVED.isCancellableOnDeadline()).isTrue();
        assertThat(APPROVED.isCancellableOnDeadline()).isTrue();
        assertThat(DEBITED.isCancellableOnDeadline()).isFalse();
        assertThat(CANCELLING.isCancellableOnDeadline()).isFalse();
        assertThat(REFUNDING.isCancellableOnDeadline()).isFalse();
    }

    @Test
    void publicStatusHidesInternalSteps() {
        assertThat(CREATED.toPublic()).isEqualTo(PublicStatus.PROCESSING);
        assertThat(DEBITED.toPublic()).isEqualTo(PublicStatus.PROCESSING);
        assertThat(CANCELLING.toPublic()).isEqualTo(PublicStatus.PROCESSING);
        assertThat(REFUNDING.toPublic()).isEqualTo(PublicStatus.PROCESSING);
        assertThat(COMPLETED.toPublic()).isEqualTo(PublicStatus.COMPLETED);
        assertThat(REJECTED.toPublic()).isEqualTo(PublicStatus.REJECTED);
        assertThat(REFUNDED.toPublic()).isEqualTo(PublicStatus.REFUNDED);
    }
}
