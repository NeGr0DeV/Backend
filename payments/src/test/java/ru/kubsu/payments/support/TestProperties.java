package ru.kubsu.payments.support;

import ru.kubsu.payments.config.PaymentsProperties;

import java.time.Duration;

/** Конфигурация для unit-тестов: те же значения, что по умолчанию в application.yml. */
public final class TestProperties {

    public static final long FALLBACK_LIMIT = 1_000_000;
    public static final Duration DEADLINE = Duration.ofSeconds(30);
    public static final Duration LEASE = Duration.ofSeconds(30);

    private TestProperties() {
    }

    public static PaymentsProperties properties() {
        return properties(10);
    }

    public static PaymentsProperties properties(int maxStepsPerRun) {
        return new PaymentsProperties(
                "test-instance",
                DEADLINE,
                new PaymentsProperties.Worker(500, 20, 4, LEASE, maxStepsPerRun),
                new PaymentsProperties.Retry(Duration.ofMillis(200), Duration.ofSeconds(30)),
                new PaymentsProperties.Accounts("http://accounts", Duration.ofMillis(500), Duration.ofSeconds(2)),
                new PaymentsProperties.Antifraud("http://antifraud", Duration.ofMillis(200),
                        Duration.ofMillis(300), FALLBACK_LIMIT),
                new PaymentsProperties.Outbox(500, 100, "payments.events",
                        Duration.ofSeconds(5), Duration.ofDays(7)));
    }
}
