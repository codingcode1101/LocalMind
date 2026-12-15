package com.hmdp.messaging.order;

import com.hmdp.messaging.ConfirmedPublisher;
import com.hmdp.messaging.ConfirmedPublisher.Publication;
import com.hmdp.messaging.RabbitTopology;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class OrderOutbox {
    private static final Logger LOG = LoggerFactory.getLogger(OrderOutbox.class);
    private static final Duration PREPARE_BUDGET = Duration.ofSeconds(5);
    private final OrderReservationStore reservations;
    private final OrderJournal journal;
    private final ConfirmedPublisher publisher;
    private final int batchSize;

    public OrderOutbox(OrderReservationStore reservations, OrderJournal journal, ConfirmedPublisher publisher,
                       @Value("${localmind.messaging.order-outbox-batch-size:32}") int batchSize) {
        if (batchSize < 1 || batchSize > 64) {
            throw new IllegalArgumentException("Order outbox batch size must be within 1–64");
        }
        this.reservations = reservations;
        this.journal = journal;
        this.publisher = publisher;
        this.batchSize = batchSize;
    }

    public void dispatch() {
        List<OrderReservationStore.Claim> batch = new ArrayList<>(batchSize);
        long deadline = System.nanoTime() + PREPARE_BUDGET.toNanos();
        for (String id : reservations.due(batchSize)) {
            if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted()) {
                break;
            }
            try {
                var claim = prepare(Long.parseLong(id));
                if (claim != null) {
                    batch.add(claim);
                }
            } catch (RuntimeException e) {
                retry(id, e);
            }
        }
        var states = publisher.sendBatch(RabbitTopology.ORDER_EXCHANGE, batch.stream()
                .map(claim -> new Publication(RabbitTopology.ORDER_KEY, "order:" + claim.event().orderId(), claim.event()))
                .toList());
        for (int index = 0; index < batch.size(); index++) {
            var claim = batch.get(index);
            try {
                reservations.published(claim, states.get(index));
            } catch (RuntimeException e) {
                retry(Long.toString(claim.event().orderId()), e);
            }
        }
    }

    private OrderReservationStore.Claim prepare(long id) {
        var claim = reservations.claim(id);
        if (claim == null) {
            return null;
        }
        var entry = journal.find(id);
        if (entry == null || !entry.decided()) {
            return claim;
        }
        if (!entry.event().equals(claim.event())) {
            throw new IllegalStateException("Order journal and reservation disagree");
        }
        reservations.settle(entry.event(), entry.state());
        return null;
    }

    private static void retry(String id, RuntimeException failure) {
        LOG.atWarn().addKeyValue("orderId", id).addKeyValue("errorType", failure.getClass().getSimpleName())
                .log("order_outbox_retry");
    }
}
