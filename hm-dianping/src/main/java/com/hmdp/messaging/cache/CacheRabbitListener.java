package com.hmdp.messaging.cache;

import com.hmdp.messaging.ManualDelivery;
import com.hmdp.messaging.RabbitTopology;
import com.hmdp.utils.CacheClient;
import com.rabbitmq.client.Channel;
import java.io.IOException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class CacheRabbitListener {
    private final ManualDelivery delivery;
    private final CacheInvalidationOutbox outbox;
    private final CacheClient cache;
    private final TransactionTemplate transaction;

    public CacheRabbitListener(ManualDelivery delivery, CacheInvalidationOutbox outbox, CacheClient cache,
                               TransactionTemplate transaction) {
        this.delivery = delivery;
        this.outbox = outbox;
        this.cache = cache;
        this.transaction = transaction;
    }

    @RabbitListener(id = "localmind-cache", queues = RabbitTopology.CACHE_QUEUE)
    public void receive(Message message, Channel channel) throws IOException {
        delivery.handle(message, channel, CacheInvalidationEvent.class, this::invalidate,
                (event, failure) -> outbox.dead(event));
    }

    private void invalidate(CacheInvalidationEvent event) {
        transaction.executeWithoutResult(tx -> {
            var existing = outbox.lock(event.eventId());
            if (existing == null || existing.event().shopId() != event.shopId()) {
                throw new IllegalArgumentException("Cache event does not match outbox");
            }
            if (existing.event().generation() != event.generation() || "DELETED".equals(existing.consumeState())) {
                return;
            }
            if ("DEAD".equals(existing.consumeState())) {
                throw new IllegalStateException("Cache event already awaits dead-lettering");
            }
            cache.invalidateShop(event.shopId());
            outbox.deleted(event);
        });
    }
}
