package ru.kubsu.payments.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Факт перехода перевода из одного состояния в другое.
 * Пишется в таблицу transfer_history — по ней можно восстановить,
 * как шёл перевод, при разборе инцидента.
 */
public record StatusChange(UUID transferId,
                           TransferStatus from,
                           TransferStatus to,
                           RejectReason reason,
                           Instant at) {
}
