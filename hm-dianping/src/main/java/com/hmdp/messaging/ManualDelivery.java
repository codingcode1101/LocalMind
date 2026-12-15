package com.hmdp.messaging;

import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;

@Component
public class ManualDelivery {
    private static final Logger LOG = LoggerFactory.getLogger(ManualDelivery.class);

    private final MessageBodies bodies;
    private final RetryTemplate retry;

    public ManualDelivery(MessageBodies bodies, RetryTemplate deliveryRetry) {
        this.bodies = bodies;
        this.retry = deliveryRetry;
    }

    public <T> boolean handle(Message message, Channel channel, Class<T> type,
                           Consumer<T> delivery, BiConsumer<T, RuntimeException> onExhausted) throws IOException {
        var properties = message.getMessageProperties();
        long tag = properties.getDeliveryTag();
        T payload;
        try {
            payload = bodies.read(message.getBody(), type);
        } catch (MessageBodies.InvalidBody e) {
            failure(message, 0, e, "rabbit_invalid_event");
            channel.basicReject(tag, false);
            return false;
        }

        try {
            retry.execute(context -> {
                try {
                    delivery.accept(payload);
                    return null;
                } catch (RuntimeException e) {
                    failure(message, context.getRetryCount() + 1, e, "rabbit_delivery_failed");
                    throw e;
                }
            });
        } catch (RuntimeException e) {
            try {
                onExhausted.accept(payload, e);
            } catch (RuntimeException stateError) {
                failure(message, 0, stateError, "rabbit_dead_state_update_failed");
            }
            failure(message, 0, e, "rabbit_delivery_exhausted");
            channel.basicReject(tag, false);
            return false;
        }

        // Keep an uncertain ACK outside business retries and dead-letter decisions.
        channel.basicAck(tag, false);
        return true;
    }

    private static void failure(Message message, int attempt, RuntimeException e, String event) {
        var properties = message.getMessageProperties();
        LOG.atWarn().addKeyValue("queue", properties.getConsumerQueue()).addKeyValue("messageId", properties.getMessageId())
                .addKeyValue("attempt", attempt).addKeyValue("errorType", e.getClass().getSimpleName()).log(event);
    }
}
