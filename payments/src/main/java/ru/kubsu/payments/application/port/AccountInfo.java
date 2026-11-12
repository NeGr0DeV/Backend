package ru.kubsu.payments.application.port;

import java.util.UUID;

/** То, что payments знает о счёте: чей он и в каком состоянии. Остаток нам не нужен. */
public record AccountInfo(UUID id, UUID ownerId, Status status) {

    /** Состояния счёта в сервисе accounts. */
    public enum Status {
        CREATED, ACTIVE, BLOCKED, CLOSED
    }
}
