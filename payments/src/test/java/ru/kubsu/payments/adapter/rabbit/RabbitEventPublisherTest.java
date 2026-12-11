package ru.kubsu.payments.adapter.rabbit;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import ru.kubsu.payments.application.port.OutboxEvent;
import ru.kubsu.payments.support.TestProperties;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RabbitEventPublisherTest {

    private final OutboxEvent event = new OutboxEvent(UUID.randomUUID(), UUID.randomUUID(),
            "TransferCompleted", "transfer.completed", "{\"a\":1}", Instant.parse("2026-01-01T10:00:00Z"));

    /** RabbitTemplate, который выполняет переданный в invoke callback на моке канала. */
    @SuppressWarnings("unchecked")
    private RabbitTemplate templateWith(RabbitOperations operations) {
        RabbitTemplate template = mock(RabbitTemplate.class);
        when(template.invoke(any(RabbitOperations.OperationsCallback.class))).thenAnswer(inv ->
                ((RabbitOperations.OperationsCallback<Object>) inv.getArgument(0)).doInRabbit(operations));
        return template;
    }

    @Test
    void publishesPersistentMessageAndWaitsForConfirm() {
        RabbitOperations operations = mock(RabbitOperations.class);
        RabbitEventPublisher publisher = new RabbitEventPublisher(templateWith(operations), TestProperties.properties());

        publisher.publish(event);

        ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
        verify(operations).send(eq("payments.events"), eq("transfer.completed"), captor.capture());
        verify(operations).waitForConfirmsOrDie(5000);

        Message message = captor.getValue();
        assertThat(new String(message.getBody(), StandardCharsets.UTF_8)).isEqualTo("{\"a\":1}");
        assertThat(message.getMessageProperties().getMessageId()).isEqualTo(event.id().toString());
        assertThat(message.getMessageProperties().getType()).isEqualTo("TransferCompleted");
        assertThat(message.getMessageProperties().getContentType()).isEqualTo("application/json");
        assertThat(message.getMessageProperties().getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
    }

    @Test
    void missingConfirmIsAnError() {
        RabbitOperations operations = mock(RabbitOperations.class);
        doThrow(new AmqpException("nack")).when(operations).waitForConfirmsOrDie(anyLong());
        RabbitEventPublisher publisher = new RabbitEventPublisher(templateWith(operations), TestProperties.properties());

        assertThatThrownBy(() -> publisher.publish(event)).isInstanceOf(AmqpException.class);
    }
}
