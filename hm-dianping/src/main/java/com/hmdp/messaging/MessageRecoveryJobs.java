package com.hmdp.messaging;

import com.hmdp.messaging.cache.CacheOutboxDispatcher;
import com.hmdp.messaging.order.OrderDeadRecovery;
import com.hmdp.messaging.order.OrderOutbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@EnableScheduling
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "localmind.messaging.scheduler-enabled", havingValue = "true", matchIfMissing = true)
public class MessageRecoveryJobs {
    private static final Logger LOG = LoggerFactory.getLogger(MessageRecoveryJobs.class);
    private final OrderOutbox orders;
    private final CacheOutboxDispatcher cache;
    private final OrderDeadRecovery dead;

    public MessageRecoveryJobs(OrderOutbox orders, CacheOutboxDispatcher cache, OrderDeadRecovery dead) {
        this.orders = orders;
        this.cache = cache;
        this.dead = dead;
    }

    @Scheduled(fixedDelayString = "${localmind.messaging.order-outbox-poll-ms:100}")
    void orderOutbox() { run("order_outbox", orders::dispatch); }

    @Scheduled(fixedDelay = 750)
    void cacheOutbox() { run("cache_outbox", cache::dispatch); }

    @Scheduled(fixedDelay = 2000)
    void orderDead() { run("order_dead", dead::recover); }

    private static void run(String job, Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            LOG.atWarn().addKeyValue("job", job).addKeyValue("errorType", e.getClass().getSimpleName())
                    .log("rabbit_recovery_job_failed");
        }
    }
}
