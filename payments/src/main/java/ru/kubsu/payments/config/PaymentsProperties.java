package ru.kubsu.payments.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Все настройки сервиса из секции {@code payments:} в application.yml.
 * Каждую можно переопределить переменной окружения (см. application.yml и values.yaml).
 *
 * Spring сам создаёт этот record и заполняет поля, а аннотации валидации
 * не дадут сервису стартовать с бессмысленной конфигурацией.
 */
@Validated
@ConfigurationProperties(prefix = "payments")
public record PaymentsProperties(
        /* Имя экземпляра. Пишется в строку перевода при аренде, видно, какой под его обрабатывает. */
        @NotBlank String instanceId,
        /*
         * Предельное время обработки перевода. Если перевод не дошёл до списания за это время,
         * он отменяется. Должно быть заметно меньше времени жизни резерва в accounts,
         * иначе резерв может истечь посреди перевода.
         */
        @NotNull Duration transferDeadline,
        @NotNull @Valid Worker worker,
        @NotNull @Valid Retry retry,
        @NotNull @Valid Accounts accounts,
        @NotNull @Valid Antifraud antifraud,
        @NotNull @Valid Outbox outbox) {

    /**
     * Фоновый обработчик переводов.
     *
     * @param pollIntervalMs как часто искать переводы, которые пора продолжить
     * @param batchSize      сколько переводов брать за один опрос
     * @param threads        сколько переводов обрабатывать параллельно на одном поде
     * @param lease          на сколько арендуется перевод; должно быть больше суммы таймаутов одного шага
     * @param maxStepsPerRun сколько шагов подряд делать с одним переводом, не отпуская его
     */
    public record Worker(@Positive long pollIntervalMs,
                         @Positive int batchSize,
                         @Positive int threads,
                         @NotNull Duration lease,
                         @Positive int maxStepsPerRun) {
    }

    /** Пауза между повторами шага: base * 2^попытка, но не больше max. */
    public record Retry(@NotNull Duration baseDelay, @NotNull Duration maxDelay) {
    }

    public record Accounts(@NotBlank String baseUrl,
                           @NotNull Duration connectTimeout,
                           @NotNull Duration readTimeout) {
    }

    /**
     * @param fallbackLimit до какой суммы (в копейках включительно) разрешаем перевод,
     *                      если антифрод недоступен
     */
    public record Antifraud(@NotBlank String baseUrl,
                            @NotNull Duration connectTimeout,
                            @NotNull Duration readTimeout,
                            @PositiveOrZero long fallbackLimit) {
    }

    /**
     * @param pollIntervalMs как часто проверять outbox
     * @param batchSize      сколько событий отправлять за раз
     * @param exchange       exchange в RabbitMQ, куда публикуем события
     * @param publishTimeout сколько ждать подтверждения от брокера
     * @param retention      сколько хранить уже отправленные события
     */
    public record Outbox(@Positive long pollIntervalMs,
                         @Positive int batchSize,
                         @NotBlank String exchange,
                         @NotNull Duration publishTimeout,
                         @NotNull Duration retention) {
    }
}
