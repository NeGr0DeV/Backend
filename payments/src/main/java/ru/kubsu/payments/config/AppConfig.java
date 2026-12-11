package ru.kubsu.payments.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Clock;

/**
 * Общие бины приложения.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(PaymentsProperties.class)
public class AppConfig {

    /**
     * Часы как бин. Код берёт время через clock.instant(), а не Instant.now().
     * В тестах подставляем фиксированные часы и можем «перемотать время»,
     * например, проверить истечение дедлайна без sleep.
     */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * Пул потоков для обработки переводов.
     *
     * queueCapacity = 0: очереди нет. Если все потоки заняты, новая задача отклоняется
     * (TaskRejectedException), а не копится в памяти. Перевод при этом лежит в БД
     * и будет подобран позже. Копить задачи в памяти опасно: при падении пода
     * они пропали бы (хотя в нашем случае их всё равно подобрал бы воркер).
     *
     * При остановке пода (SIGTERM) ждём завершения текущих шагов: так меньше
     * переводов останется с «неизвестным исходом».
     */
    @Bean(name = "transferExecutor")
    public ThreadPoolTaskExecutor transferExecutor(PaymentsProperties properties) {
        int threads = properties.worker().threads();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("transfer-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        return executor;
    }
}
