package com.hmdp.messaging.order;

import com.hmdp.messaging.ManualDelivery;
import com.hmdp.messaging.RabbitTopology;
import com.rabbitmq.client.Channel;
import java.io.IOException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
public class OrderRabbitListener {
    private final ManualDelivery delivery;
    private final OrderWorkflow workflow;
    private final OrderTiming timing;

    public OrderRabbitListener(ManualDelivery delivery, OrderWorkflow workflow, OrderTiming timing) {
        this.delivery = delivery;
        this.workflow = workflow;
        this.timing = timing;
    }

    @RabbitListener(id = "localmind-orders", queues = RabbitTopology.ORDER_QUEUE,
            concurrency = "${localmind.messaging.order-consumers:4}")
    public void receive(Message message, Channel channel) throws IOException {
        var sample = timing.begin(message);
        boolean acked = false;
        try {
            acked = delivery.handle(message, channel, OrderEvent.class, event -> workflow.process(event, false, sample),
                    (event, failure) -> { });
        } finally {
            timing.finish(sample, acked);
        }
    }
}
