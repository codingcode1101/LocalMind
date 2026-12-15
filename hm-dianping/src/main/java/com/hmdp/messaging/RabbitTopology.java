package com.hmdp.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.support.RetryTemplate;

@Configuration(proxyBeanMethods = false)
public class RabbitTopology {
    public static final String ORDER_EXCHANGE = "localmind.order.exchange";
    public static final String ORDER_QUEUE = "localmind.order.seckill.queue";
    public static final String ORDER_KEY = "order.seckill";
    public static final String CACHE_EXCHANGE = "localmind.cache.exchange";
    public static final String CACHE_QUEUE = "localmind.cache.invalidate.queue";
    public static final String CACHE_KEY = "cache.invalidate";
    public static final String DLX = "localmind.dlx.exchange";
    public static final String ORDER_DEAD_QUEUE = "localmind.order.dead.queue";
    public static final String CACHE_DEAD_QUEUE = "localmind.cache.dead.queue";
    private static final String ORDER_DEAD_KEY = "order.dead";
    private static final String CACHE_DEAD_KEY = "cache.dead";

    @Bean
    Declarables localMindQueues() {
        DirectExchange orders = new DirectExchange(ORDER_EXCHANGE, true, false);
        DirectExchange caches = new DirectExchange(CACHE_EXCHANGE, true, false);
        DirectExchange deadLetters = new DirectExchange(DLX, true, false);
        Queue order = businessQueue(ORDER_QUEUE, ORDER_DEAD_KEY);
        Queue cache = businessQueue(CACHE_QUEUE, CACHE_DEAD_KEY);
        Queue orderDead = QueueBuilder.durable(ORDER_DEAD_QUEUE).build();
        Queue cacheDead = QueueBuilder.durable(CACHE_DEAD_QUEUE).build();
        return new Declarables(orders, caches, deadLetters, order, cache, orderDead, cacheDead,
                BindingBuilder.bind(order).to(orders).with(ORDER_KEY),
                BindingBuilder.bind(cache).to(caches).with(CACHE_KEY),
                BindingBuilder.bind(orderDead).to(deadLetters).with(ORDER_DEAD_KEY),
                BindingBuilder.bind(cacheDead).to(deadLetters).with(CACHE_DEAD_KEY));
    }

    private static Queue businessQueue(String name, String deadKey) {
        return QueueBuilder.durable(name).quorum()
                .deadLetterExchange(DLX).deadLetterRoutingKey(deadKey)
                .withArgument("x-dead-letter-strategy", "at-least-once")
                .withArgument("x-overflow", "reject-publish")
                .withArgument("x-delivery-limit", 3).build();
    }

    @Bean
    Jackson2JsonMessageConverter rabbitJson(ObjectMapper json) {
        return new Jackson2JsonMessageConverter(json, "com.hmdp.messaging.order", "com.hmdp.messaging.cache");
    }

    @Bean
    RetryTemplate deliveryRetry() {
        return RetryTemplate.builder().maxAttempts(3).fixedBackoff(150).build();
    }
}
