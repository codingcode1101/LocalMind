package com.hmdp.messaging.order;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class OrderJournal {
    public enum State { PROCESSING, SUCCESS, FAILED }

    public record Entry(OrderEvent event, State state, String reason) {
        boolean decided() { return state != State.PROCESSING; }
    }

    private static final String SELECT =
            "SELECT order_id, user_id, voucher_id, state, reason FROM tb_seckill_order_task WHERE order_id=?";
    private static final RowMapper<Entry> ROW = (rs, index) -> new Entry(
            new OrderEvent(rs.getLong("order_id"), rs.getLong("user_id"), rs.getLong("voucher_id")),
            State.valueOf(rs.getString("state")), rs.getString("reason"));
    private final JdbcTemplate db;

    public OrderJournal(JdbcTemplate db) {
        this.db = db;
    }

    public Entry find(long orderId) {
        return single(db.query(SELECT, ROW, orderId));
    }

    Entry lock(OrderEvent event) {
        db.update("""
                INSERT INTO tb_seckill_order_task (order_id, user_id, voucher_id, state)
                VALUES (?, ?, ?, 'PROCESSING') ON DUPLICATE KEY UPDATE order_id=order_id
                """, event.orderId(), event.userId(), event.voucherId());
        return db.queryForObject(SELECT + " FOR UPDATE", ROW, event.orderId());
    }

    Entry decide(OrderEvent event, State state, String reason) {
        int changed = db.update("""
                UPDATE tb_seckill_order_task SET state=?, reason=? WHERE order_id=? AND state='PROCESSING'
                """, state.name(), reason, event.orderId());
        if (changed != 1) {
            throw new IllegalStateException("Order decision already made");
        }
        return new Entry(event, state, reason);
    }

    private static Entry single(List<Entry> rows) {
        return rows.isEmpty() ? null : rows.get(0);
    }
}
