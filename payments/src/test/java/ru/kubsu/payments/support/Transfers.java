package ru.kubsu.payments.support;

import ru.kubsu.payments.domain.Transfer;

import java.time.Instant;
import java.util.UUID;

/** Готовые переводы для тестов. */
public final class Transfers {

    public static final UUID USER = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
    public static final UUID FROM = UUID.fromString("00000000-0000-0000-0000-000000000001");
    public static final UUID TO = UUID.fromString("00000000-0000-0000-0000-000000000002");

    private Transfers() {
    }

    public static Transfer newTransfer(Instant now, long amount) {
        return Transfer.create(UUID.randomUUID(), USER, UUID.randomUUID(), "hash",
                FROM, TO, amount, now, now.plus(TestProperties.DEADLINE));
    }

    public static Transfer newTransfer(Instant now) {
        return newTransfer(now, 10_000);
    }
}
