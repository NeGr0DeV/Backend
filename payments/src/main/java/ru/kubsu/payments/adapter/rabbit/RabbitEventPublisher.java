package ru.kubsu.payments.adapter.rabbit;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import ru.kubsu.payments.application.port.EventPublisher;
import ru.kubsu.payments.application.port.OutboxEvent;
import ru.kubsu.payments.config.PaymentsProperties;

import java.nio.charset.StandardCharsets;
import java.util.Date;

/**
 * Публикация события в RabbitMQ с подтверждением от брокера (publisher confirms).
 *
 * Без подтверждения метод send возвращается, как только байты ушли в сокет.
 * Брокер мог упасть, не записав сообщение, а мы бы уже пометили событие отправленным.
 * С подтверждениями ждём ответа брокера «принял и сохранил». Нет подтверждения
 * за отведённое время — бросаем исключение, событие останется в outbox.
 *
 * Для этого в application.yml включено spring.rabbitmq.publisher-confirm-type: simple.
 */
@Component
public class RabbitEventPublisher implements EventPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final String exchange;
    private final long confirmTimeoutMs;

    public RabbitEventPublisher(RabbitTemplate rabbitTemplate, PaymentsProperties properties) {
        this.rabbitTemplate = rabbitTemplate;
        this.exchange = properties.outbox().exchange();
        this.confirmTimeoutMs = properties.outbox().publishTimeout().toMillis();
    }

    @Override
    public void publish(OutboxEvent event) {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setContentEncoding(StandardCharsets.UTF_8.name());
        // message_id = eventId: потребитель по нему отсекает дубли
        props.setMessageId(event.id().toString());
        props.setType(event.eventType());
        props.setTimestamp(Date.from(event.createdAt()));
        // PERSISTENT: сообщение пишется на диск и переживает перезапуск брокера
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        Message message = new Message(event.payload().getBytes(StandardCharsets.UTF_8), props);

        // invoke выполняет всё на одном канале: отправка и ожидание подтверждения
        // относятся к одному и тому же сообщению.
        rabbitTemplate.invoke(operations -> {
            operations.send(exchange, event.routingKey(), message);
            // Бросит AmqpException, если брокер ответил отказом (nack) или не ответил вовремя.
            operations.waitForConfirmsOrDie(confirmTimeoutMs);
            return null;
        });
    }
}
