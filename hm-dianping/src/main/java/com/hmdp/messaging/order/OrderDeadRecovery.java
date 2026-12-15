package com.hmdp.messaging.order;

import com.hmdp.messaging.MessageBodies;
import com.hmdp.messaging.RabbitTopology;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

@Component
public class OrderDeadRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(OrderDeadRecovery.class);
    private final RabbitTemplate rabbit;
    private final MessageBodies bodies;
    private final OrderWorkflow workflow;

    public OrderDeadRecovery(RabbitTemplate rabbit, MessageBodies bodies, OrderWorkflow workflow) {
        this.rabbit = rabbit;
        this.bodies = bodies;
        this.workflow = workflow;
    }

    public void recover() {
        rabbit.execute(channel -> {
            for (int i = 0; i < 8; i++) {
                var dead = channel.basicGet(RabbitTopology.ORDER_DEAD_QUEUE, false);
                if (dead == null) {
                    break;
                }
                long tag = dead.getEnvelope().getDeliveryTag();
                try {
                    OrderEvent event = bodies.read(dead.getBody(), OrderEvent.class);
                    var decision = workflow.process(event, true);
                    LOG.atWarn().addKeyValue("orderId", event.orderId()).addKeyValue("state", decision.state())
                            .addKeyValue("reason", decision.reason()).log("order_dead_reconciled");
                } catch (MessageBodies.InvalidBody | OrderWorkflow.InvalidEvent e) {
                    LOG.atWarn().addKeyValue("messageId", dead.getProps().getMessageId())
                            .addKeyValue("errorType", e.getClass().getSimpleName()).log("order_dead_invalid");
                } catch (RuntimeException e) {
                    LOG.atWarn().addKeyValue("messageId", dead.getProps().getMessageId())
                            .addKeyValue("errorType", e.getClass().getSimpleName()).log("order_dead_retry");
                    channel.basicNack(tag, false, true);
                    break;
                }
                channel.basicAck(tag, false);
            }
            return null;
        });
    }
}
