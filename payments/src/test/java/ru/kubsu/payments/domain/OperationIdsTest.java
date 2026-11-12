package ru.kubsu.payments.domain;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OperationIdsTest {

    @Test
    void sameTransferAndStepGiveSameId() {
        // Главное свойство: после рестарта пода id операции вычисляется заново и совпадает.
        UUID transferId = UUID.randomUUID();
        assertThat(OperationIds.reserve(transferId)).isEqualTo(OperationIds.reserve(transferId));
        assertThat(OperationIds.credit(transferId)).isEqualTo(OperationIds.credit(transferId));
    }

    @Test
    void differentStepsGiveDifferentIds() {
        UUID transferId = UUID.randomUUID();
        Set<UUID> ids = Set.of(
                OperationIds.reserve(transferId),
                OperationIds.commit(transferId),
                OperationIds.cancel(transferId),
                OperationIds.credit(transferId),
                OperationIds.refund(transferId));
        assertThat(ids).hasSize(5);
    }

    @Test
    void differentTransfersGiveDifferentIds() {
        assertThat(OperationIds.reserve(UUID.randomUUID()))
                .isNotEqualTo(OperationIds.reserve(UUID.randomUUID()));
    }
}
