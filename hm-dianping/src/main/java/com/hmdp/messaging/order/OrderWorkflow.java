package com.hmdp.messaging.order;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.messaging.order.OrderJournal.Entry;
import com.hmdp.messaging.order.OrderJournal.State;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OrderWorkflow {
    private static final Logger LOG = LoggerFactory.getLogger(OrderWorkflow.class);

    public static final class InvalidEvent extends RuntimeException {
        InvalidEvent() { super("Order event does not match a reservation"); }
    }

    static final class TransactionFailure extends RuntimeException {
        TransactionFailure(RuntimeException cause) { super(cause); }
    }

    private final OrderReservationStore reservations;
    private final OrderJournal journal;
    private final VoucherOrderMapper orders;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    public OrderWorkflow(OrderReservationStore reservations, OrderJournal journal, VoucherOrderMapper orders,
                         JdbcTemplate db, TransactionTemplate transaction) {
        this.reservations = reservations;
        this.journal = journal;
        this.orders = orders;
        this.db = db;
        this.transaction = transaction;
    }

    Entry process(OrderEvent event, boolean deadLetter) {
        return process(event, deadLetter, null);
    }

    Entry process(OrderEvent event, boolean deadLetter, OrderTiming.Sample sample) {
        if (sample != null) {
            sample.startAttempt();
        }
        Entry known = journal.find(event.orderId());
        if (known == null) {
            var reservation = reservations.find(event.orderId());
            if (reservation == null || !reservation.event().equals(event)) {
                throw new InvalidEvent();
            }
        } else if (!known.event().equals(event)) {
            throw new InvalidEvent();
        }

        Entry result;
        try {
            if (sample != null) {
                sample.transactionStartNs = System.nanoTime();
            }
            result = Objects.requireNonNull(transaction.execute(tx -> decide(event, deadLetter, sample, tx)));
            if (sample != null) {
                sample.transactionEndNs = System.nanoTime();
                sample.outcome = result.state();
            }
        } catch (InvalidEvent e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransactionFailure(e);
        }
        // TransactionTemplate has committed before Redis settlement or any consumer ACK.
        reservations.settle(event, result.state());
        if (sample != null) {
            sample.settlementEndNs = System.nanoTime();
        }
        return result;
    }

    private Entry decide(OrderEvent event, boolean deadLetter, OrderTiming.Sample sample, TransactionStatus tx) {
        Entry locked = journal.lock(event);
        if (!locked.event().equals(event)) {
            throw new InvalidEvent();
        }
        if (locked.decided()) {
            LOG.atInfo().addKeyValue("orderId", event.orderId()).addKeyValue("state", locked.state())
                    .log("order_duplicate_delivery");
            return locked;
        }
        VoucherOrder sameId = orders.selectById(event.orderId());
        if (sameId != null) {
            boolean same = sameId.getUserId() == event.userId() && sameId.getVoucherId() == event.voucherId();
            return same ? journal.decide(event, State.SUCCESS, null)
                    : journal.decide(event, State.FAILED, "ORDER_ID_CONFLICT");
        }
        if (deadLetter) {
            return journal.decide(event, State.FAILED, "CONSUME_RETRIES_EXHAUSTED");
        }
        long duplicates = orders.selectCount(Wrappers.<VoucherOrder>lambdaQuery()
                .eq(VoucherOrder::getUserId, event.userId()).eq(VoucherOrder::getVoucherId, event.voucherId()));
        if (duplicates > 0) {
            return journal.decide(event, State.FAILED, "USER_VOUCHER_ALREADY_ORDERED");
        }

        // Keep the journal row locked while allowing tentative writes to be undone on a stock miss.
        Object beforeOrder = tx.createSavepoint();
        int inserted = orders.insert(new VoucherOrder().setId(event.orderId())
                .setUserId(event.userId()).setVoucherId(event.voucherId()));
        if (inserted != 1) {
            throw new IllegalStateException("Order row not inserted");
        }
        Entry success = journal.decide(event, State.SUCCESS, null);

        // Take the hot voucher lock at the last write before commit.
        if (sample != null) {
            sample.stockUpdateStartNs = System.nanoTime();
        }
        int decremented = db.update("""
                UPDATE tb_seckill_voucher SET stock=stock-1 WHERE voucher_id=? AND stock>0
                """, event.voucherId());
        if (sample != null) {
            sample.stockUpdateEndNs = System.nanoTime();
        }
        if (decremented != 1) {
            tx.rollbackToSavepoint(beforeOrder);
            return journal.decide(event, State.FAILED, "DATABASE_STOCK_UNAVAILABLE");
        }
        return success;
    }
}
