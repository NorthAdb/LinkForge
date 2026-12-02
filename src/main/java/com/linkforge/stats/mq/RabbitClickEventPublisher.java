package com.linkforge.stats.mq;

import com.linkforge.config.RabbitMqConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Confirm-aware publish (A7 audit S1): returns only after the broker acks the
 * message (correlated confirms + mandatory returns, both on in application.yml).
 * A nack, an unroutable message or a confirm timeout throws, so the outbox relay
 * keeps the row PENDING and retries instead of silently losing the click.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RabbitClickEventPublisher implements ClickEventPublisher {

    private static final Duration CONFIRM_TIMEOUT = Duration.ofSeconds(5);
    private final RabbitTemplate rabbitTemplate;

    @Override
    public void publish(ClickEvent event) {
        if (event.getEventId() == null || event.getEventId().isBlank()) {
            throw new IllegalArgumentException("click eventId is required");
        }
        // This attempt has a fresh correlation; the payload's stable eventId
        // still identifies replays to the consumer.
        CorrelationData correlation = new CorrelationData();
        rabbitTemplate.convertAndSend(
                RabbitMqConfig.CLICK_EXCHANGE,
                RabbitMqConfig.CLICK_ROUTING_KEY,
                event,
                correlation);
        try {
            CorrelationData.Confirm confirm = correlation.getFuture()
                    .get(CONFIRM_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            if (confirm == null || !confirm.isAck()) {
                throw new IllegalStateException("broker nacked event " + event.getEventId());
            }
            // Spring AMQP sets the return before completing the confirm future.
            ReturnedMessage returned = correlation.getReturned();
            if (returned != null) {
                throw new IllegalStateException("unroutable event " + event.getEventId() + ": "
                        + returned.getReplyCode() + " " + returned.getReplyText());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("confirm wait interrupted for " + event.getEventId(), ex);
        } catch (TimeoutException ex) {
            throw new IllegalStateException("publisher confirm timed out for event " + event.getEventId(), ex);
        } catch (ExecutionException ex) {
            throw new IllegalStateException("publisher confirm failed for " + event.getEventId(), ex);
        }
        log.debug("published click event code={} (confirmed)", event.getCode());
    }
}
