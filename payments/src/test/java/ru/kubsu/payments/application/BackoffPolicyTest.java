package ru.kubsu.payments.application;

import org.junit.jupiter.api.Test;
import ru.kubsu.payments.support.TestProperties;

import java.time.Duration;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;

class BackoffPolicyTest {

    /** Генератор, который всегда возвращает максимум из допустимого. */
    private static RandomGenerator maxRandom() {
        return new RandomGenerator() {
            @Override
            public long nextLong() {
                return Long.MAX_VALUE;
            }

            @Override
            public long nextLong(long bound) {
                return bound - 1;
            }
        };
    }

    private static RandomGenerator zeroRandom() {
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

    @Test
    void delayGrowsExponentially() {
        BackoffPolicy policy = new BackoffPolicy(Duration.ofMillis(100), Duration.ofSeconds(10),
                BackoffPolicyTest::maxRandom);
        // С максимальным jitter пауза равна полному base * 2^attempt
        assertThat(policy.delayFor(0)).isEqualTo(Duration.ofMillis(100));
        assertThat(policy.delayFor(1)).isEqualTo(Duration.ofMillis(200));
        assertThat(policy.delayFor(3)).isEqualTo(Duration.ofMillis(800));
    }

    @Test
    void delayIsCappedAndNeverOverflows() {
        BackoffPolicy policy = new BackoffPolicy(Duration.ofMillis(100), Duration.ofSeconds(10),
                BackoffPolicyTest::maxRandom);
        assertThat(policy.delayFor(20)).isEqualTo(Duration.ofSeconds(10));
        assertThat(policy.delayFor(1000)).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void jitterKeepsAtLeastHalf() {
        BackoffPolicy policy = new BackoffPolicy(Duration.ofMillis(100), Duration.ofSeconds(10),
                BackoffPolicyTest::zeroRandom);
        assertThat(policy.delayFor(1)).isEqualTo(Duration.ofMillis(100));   // половина от 200
    }

    @Test
    void negativeAttemptTreatedAsZero() {
        BackoffPolicy policy = new BackoffPolicy(Duration.ofMillis(100), Duration.ofSeconds(10),
                BackoffPolicyTest::maxRandom);
        assertThat(policy.delayFor(-5)).isEqualTo(Duration.ofMillis(100));
    }

    @Test
    void realRandomStaysWithinBounds() {
        BackoffPolicy policy = new BackoffPolicy(TestProperties.properties());
        for (int i = 0; i < 100; i++) {
            Duration d = policy.delayFor(2);   // база 200 мс -> 800 мс
            assertThat(d).isBetween(Duration.ofMillis(400), Duration.ofMillis(800));
        }
    }

    @Test
    void zeroBaseGivesZeroDelay() {
        BackoffPolicy policy = new BackoffPolicy(Duration.ZERO, Duration.ZERO, BackoffPolicyTest::maxRandom);
        assertThat(policy.delayFor(3)).isEqualTo(Duration.ZERO);
    }
}
