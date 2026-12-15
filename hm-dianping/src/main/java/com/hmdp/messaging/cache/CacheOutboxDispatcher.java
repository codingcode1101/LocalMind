package com.hmdp.messaging.cache;

import com.hmdp.messaging.ConfirmedPublisher;
import com.hmdp.messaging.RabbitTopology;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class CacheOutboxDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(CacheOutboxDispatcher.class);
    private final CacheInvalidationOutbox outbox;
    private final ConfirmedPublisher publisher;

    public CacheOutboxDispatcher(CacheInvalidationOutbox outbox, ConfirmedPublisher publisher) {
        this.outbox = outbox;
        this.publisher = publisher;
    }

    public void dispatch() {
        for (var row : outbox.due()) {
            try {
                var claim = outbox.claim(row);
                if (claim != null) {
                    var event = claim.event();
                    var state = publisher.send(RabbitTopology.CACHE_EXCHANGE, RabbitTopology.CACHE_KEY,
                            "cache:" + event.eventId() + ":" + event.generation(), event);
                    outbox.published(claim, state);
                }
            } catch (RuntimeException e) {
                LOG.atWarn().addKeyValue("eventId", row.event().eventId())
                        .addKeyValue("errorType", e.getClass().getSimpleName()).log("cache_outbox_retry");
            }
        }
    }
}
