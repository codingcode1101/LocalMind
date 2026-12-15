package com.hmdp.messaging.order;

import com.hmdp.messaging.RabbitTopology;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Command;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.TrafficListener;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.ConnectionFactoryCustomizer;
import org.springframework.stereotype.Component;

@Component
public class OrderTiming implements ConnectionFactoryCustomizer {
    private static final Logger LOG = LoggerFactory.getLogger(OrderTiming.class);
    private static final String ATTEMPT_HEADER = "localmind-order-attempt";
    private final boolean enabled;

    public OrderTiming(@Value("${localmind.messaging.order-timing:false}") boolean enabled) {
        this.enabled = enabled;
    }

    public String tagPublication(String exchange, String routingKey, String attempt) {
        return enabled && RabbitTopology.ORDER_EXCHANGE.equals(exchange) && RabbitTopology.ORDER_KEY.equals(routingKey)
                ? attempt : null;
    }

    public void writeAttempt(MessageProperties properties, String attempt) {
        if (attempt != null) {
            properties.setHeader(ATTEMPT_HEADER, attempt);
        }
    }

    @Override
    public void customize(ConnectionFactory factory) {
        if (!enabled) {
            return;
        }
        factory.setTrafficListener(new TrafficListener() {
            @Override
            public void write(Command command) {
                if (command.getMethod() instanceof AMQP.Basic.Publish publication
                        && RabbitTopology.ORDER_EXCHANGE.equals(publication.getExchange())
                        && RabbitTopology.ORDER_KEY.equals(publication.getRoutingKey())) {
                    wire(command, "order_wire_publish", 0);
                }
            }

            @Override
            public void read(Command command) {
                if (command.getMethod() instanceof AMQP.Basic.Deliver delivery
                        && RabbitTopology.ORDER_EXCHANGE.equals(delivery.getExchange())
                        && RabbitTopology.ORDER_KEY.equals(delivery.getRoutingKey())) {
                    wire(command, "order_wire_delivery", delivery.getDeliveryTag());
                }
            }
        });
    }

    Sample begin(Message message) {
        if (!enabled) {
            return null;
        }
        MessageProperties properties = message.getMessageProperties();
        String attempt = attempt(properties.getHeaders());
        return attempt == null ? null : new Sample(attempt, properties.getDeliveryTag(), System.nanoTime());
    }

    void finish(Sample sample, boolean acked) {
        if (sample == null) {
            return;
        }
        long ended = System.nanoTime();
        LOG.atInfo().addKeyValue("timingAttempt", sample.attemptId)
                .addKeyValue("deliveryTag", sample.tag).addKeyValue("listenerStartNs", sample.listenerStartNs)
                .addKeyValue("transactionStartNs", sample.transactionStartNs)
                .addKeyValue("transactionEndNs", sample.transactionEndNs)
                .addKeyValue("stockUpdateStartNs", sample.stockUpdateStartNs)
                .addKeyValue("stockUpdateEndNs", sample.stockUpdateEndNs)
                .addKeyValue("settlementEndNs", sample.settlementEndNs)
                .addKeyValue("listenerEndNs", ended).addKeyValue("acked", acked)
                .addKeyValue("tries", sample.tries).addKeyValue("outcome", sample.outcome)
                .log("order_consumer_timing");
    }

    private static void wire(Command command, String event, long tag) {
        long now = System.nanoTime();
        if (command.getContentHeader() instanceof AMQP.BasicProperties properties) {
            String attempt = attempt(properties.getHeaders());
            if (attempt != null) {
                LOG.atInfo().addKeyValue("timingAttempt", attempt).addKeyValue("messageId", properties.getMessageId())
                        .addKeyValue("deliveryTag", tag).addKeyValue("wireNs", now).log(event);
            }
        }
    }

    private static String attempt(Map<String, Object> headers) {
        return headers == null || headers.get(ATTEMPT_HEADER) == null ? null : headers.get(ATTEMPT_HEADER).toString();
    }

    static final class Sample {
        final String attemptId;
        final long tag;
        final long listenerStartNs;
        int tries;
        long transactionStartNs;
        long transactionEndNs;
        long stockUpdateStartNs;
        long stockUpdateEndNs;
        long settlementEndNs;
        OrderJournal.State outcome;

        Sample(String attemptId, long tag, long listenerStartNs) {
            this.attemptId = attemptId;
            this.tag = tag;
            this.listenerStartNs = listenerStartNs;
        }

        void startAttempt() {
            tries++;
            transactionStartNs = 0;
            transactionEndNs = 0;
            stockUpdateStartNs = 0;
            stockUpdateEndNs = 0;
            settlementEndNs = 0;
            outcome = null;
        }
    }
}
