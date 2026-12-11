package ru.kubsu.payments.config;

import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Объявление exchange в RabbitMQ.
 *
 * Spring (RabbitAdmin) создаёт объявленные бинами exchange при каждом подключении
 * к брокеру, в том числе после переподключения. Если брокер перезапустили
 * с чистого листа, exchange появится снова сам.
 *
 * Тип topic: потребители подписываются по шаблону ключа, например
 * "transfer.*" (все события) или "transfer.completed" (только успешные).
 * Очереди payments не создаёт: это забота потребителей.
 */
@Configuration
public class RabbitConfig {

    @Bean
    public TopicExchange paymentsExchange(PaymentsProperties properties) {
        // durable = true: exchange переживает перезапуск брокера
        return new TopicExchange(properties.outbox().exchange(), true, false);
    }
}
