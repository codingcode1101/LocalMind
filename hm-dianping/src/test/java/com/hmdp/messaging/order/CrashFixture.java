package com.hmdp.messaging.order;

import com.hmdp.HmDianPingApplication;
import com.hmdp.messaging.MessageBodies;
import com.hmdp.messaging.RabbitTopology;
import java.time.Clock;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Child JVM used only by the isolated integration test. Halt deliberately bypasses shutdown handlers. */
public final class CrashFixture {
    public static void main(String[] args) {
        if ("reserve".equals(args[0])) {
            var factory = new LettuceConnectionFactory(args[1], Integer.parseInt(args[2]));
            factory.afterPropertiesSet();
            var store = new OrderReservationStore(new StringRedisTemplate(factory), Clock.systemUTC());
            OrderEvent event = new OrderEvent(Long.parseLong(args[3]), Long.parseLong(args[4]), Long.parseLong(args[5]));
            if (store.reserve(event) != OrderReservationStore.ReservationResult.ACCEPTED) {
                throw new IllegalStateException("Child did not reserve an order");
            }
            Runtime.getRuntime().halt(73);
        }

        var context = new SpringApplicationBuilder(HmDianPingApplication.class).web(WebApplicationType.NONE)
                .run("--localmind.messaging.scheduler-enabled=false", "--spring.rabbitmq.listener.simple.auto-startup=false");
        context.getBean(RabbitTemplate.class).execute(channel -> {
            var message = channel.basicGet(RabbitTopology.ORDER_QUEUE, false);
            if (message == null) {
                throw new IllegalStateException("Child did not receive the order");
            }
            OrderEvent event = context.getBean(MessageBodies.class).read(message.getBody(), OrderEvent.class);
            context.getBean(OrderWorkflow.class).process(event, false);
            Runtime.getRuntime().halt(74);
            return null;
        });
    }
}
