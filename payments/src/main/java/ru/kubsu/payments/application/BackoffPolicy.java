package ru.kubsu.payments.application;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import ru.kubsu.payments.config.PaymentsProperties;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * Считает паузу перед повтором неудавшегося шага.
 *
 * Экспоненциальная пауза: base, 2*base, 4*base ... но не больше max.
 * Если сервис лежит, мы не долбим его каждые 100 мс, а даём подняться.
 *
 * Jitter (случайная добавка): если тысяча переводов упала одновременно,
 * без случайности они бы и повторились одновременно, снова уронив сервис.
 * Используем «equal jitter»: половина паузы фиксирована, половина случайна.
 */
@Component
public class BackoffPolicy {

    /** Ограничиваем показатель степени, чтобы сдвиг не переполнил long. */
    private static final int MAX_SHIFT = 30;

    private final long baseMs;
    private final long maxMs;
    private final Supplier<RandomGenerator> random;

    @Autowired
    public BackoffPolicy(PaymentsProperties properties) {
        this(properties.retry().baseDelay(), properties.retry().maxDelay(), ThreadLocalRandom::current);
    }

    /** Конструктор для тестов: можно подставить предсказуемый генератор. */
    public BackoffPolicy(Duration baseDelay, Duration maxDelay, Supplier<RandomGenerator> random) {
        this.baseMs = baseDelay.toMillis();
        this.maxMs = maxDelay.toMillis();
        this.random = random;
    }

    /**
     * @param attempt сколько попыток уже не удалось (0 — первая неудача)
     */
    public Duration delayFor(int attempt) {
        int shift = Math.min(Math.max(attempt, 0), MAX_SHIFT);
        long exponential = baseMs << shift;          // base * 2^attempt
        long capped = Math.min(maxMs, exponential);
        long half = capped / 2;
        long jitter = half > 0 ? random.get().nextLong(half + 1) : 0;  // от 0 до half включительно
        return Duration.ofMillis(capped - half + jitter);
    }
}
