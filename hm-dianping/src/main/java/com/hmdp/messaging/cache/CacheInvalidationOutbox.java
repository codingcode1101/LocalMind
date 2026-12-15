package com.hmdp.messaging.cache;

import com.hmdp.messaging.ConfirmedPublisher.State;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Repository
public class CacheInvalidationOutbox {
    private static final String SELECT = """
            SELECT id, shop_id, generation, publish_attempts, consume_state FROM tb_cache_invalidation_outbox
            """;
    private static final RowMapper<Row> ROW = (rs, index) -> new Row(
            new CacheInvalidationEvent(rs.getLong("id"), rs.getLong("shop_id"), rs.getInt("generation")),
            rs.getInt("publish_attempts"), rs.getString("consume_state"));

    record Row(CacheInvalidationEvent event, int attempts, String consumeState) {}
    record Claim(CacheInvalidationEvent event, int attempt, String lease) {}
    private final JdbcTemplate db;

    public CacheInvalidationOutbox(JdbcTemplate db) {
        this.db = db;
    }

    public void record(long shopId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Cache outbox must be written with the shop update");
        }
        db.update("INSERT INTO tb_cache_invalidation_outbox (shop_id) VALUES (?)", shopId);
    }

    List<Row> due() {
        return db.query(SELECT + """
                WHERE consume_state='PENDING' AND publish_state<>'CONFIRMED'
                AND next_attempt_at<=CURRENT_TIMESTAMP(3) ORDER BY next_attempt_at, id LIMIT 8
                """, ROW);
    }

    Claim claim(Row row) {
        CacheInvalidationEvent event = row.event();
        String lease = UUID.randomUUID().toString();
        int changed = db.update("""
                UPDATE tb_cache_invalidation_outbox
                SET publish_state='SENDING', lease_token=?, publish_attempts=publish_attempts+1,
                    next_attempt_at=TIMESTAMPADD(SECOND, 20, CURRENT_TIMESTAMP(3))
                WHERE id=? AND generation=? AND consume_state='PENDING' AND publish_state<>'CONFIRMED'
                    AND next_attempt_at<=CURRENT_TIMESTAMP(3)
                """, lease, event.eventId(), event.generation());
        return changed == 1 ? new Claim(event, row.attempts() + 1, lease) : null;
    }

    void published(Claim claim, State state) {
        int delay = 1 << Math.min(6, claim.attempt());
        db.update("""
                UPDATE tb_cache_invalidation_outbox
                SET publish_state=?, lease_token=NULL, next_attempt_at=TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(3))
                WHERE id=? AND generation=? AND lease_token=?
                """, state.name(), delay, claim.event().eventId(), claim.event().generation(), claim.lease());
    }

    Row lock(long id) {
        return db.query(SELECT + " WHERE id=? FOR UPDATE", ROW, id).stream().findFirst().orElse(null);
    }

    void deleted(CacheInvalidationEvent event) {
        db.update("""
                UPDATE tb_cache_invalidation_outbox SET consume_state='DELETED', failure_code=NULL
                WHERE id=? AND generation=? AND consume_state='PENDING'
                """, event.eventId(), event.generation());
    }

    void dead(CacheInvalidationEvent event) {
        db.update("""
                UPDATE tb_cache_invalidation_outbox SET consume_state='DEAD', failure_code='CACHE_DELETE_RETRIES_EXHAUSTED'
                WHERE id=? AND shop_id=? AND generation=? AND consume_state='PENDING'
                """, event.eventId(), event.shopId(), event.generation());
    }
}
