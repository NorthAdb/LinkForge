package com.linkforge.stats.mq;

import com.linkforge.config.RabbitMqConfig;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class RabbitClickEventPublisherTest {
    private final RabbitTemplate template = mock(RabbitTemplate.class);
    private final RabbitClickEventPublisher publisher = new RabbitClickEventPublisher(template);
    private final ClickEvent event = new ClickEvent();

    RabbitClickEventPublisherTest() {
        event.setEventId("stable-event");
    }

    @Test
    void ackWithoutReturnSucceeds() {
        whenSending(correlation -> correlation.getFuture().complete(new CorrelationData.Confirm(true, null)));
        publisher.publish(event);
    }

    @Test
    void missingEventIdCannotBePublished() {
        event.setEventId(null);
        assertThatThrownBy(() -> publisher.publish(event)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(template);
    }

    @Test
    void ackWithReturnFails() {
        whenSending(correlation -> {
            correlation.setReturned(new ReturnedMessage(new Message(new byte[0]), 312, "NO_ROUTE",
                    RabbitMqConfig.CLICK_EXCHANGE, RabbitMqConfig.CLICK_ROUTING_KEY));
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
        });
        assertThatThrownBy(() -> publisher.publish(event))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("312 NO_ROUTE");
    }

    @Test
    void nackFails() {
        whenSending(correlation -> correlation.getFuture().complete(new CorrelationData.Confirm(false, "closed")));
        assertThatThrownBy(() -> publisher.publish(event))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("nacked");
    }

    @Test
    void outstandingConfirmTimesOut() {
        whenSending(correlation -> {});
        assertThatThrownBy(() -> publisher.publish(event))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("publisher confirm timed out for event stable-event")
                .hasCauseInstanceOf(TimeoutException.class);
    }

    private void whenSending(Consumer<CorrelationData> complete) {
        doAnswer(call -> {
            complete.accept(call.getArgument(3));
            return null;
        }).when(template).convertAndSend(eq(RabbitMqConfig.CLICK_EXCHANGE), eq(RabbitMqConfig.CLICK_ROUTING_KEY),
                eq(event), any(CorrelationData.class));
    }
}
