package com.hmdp.messaging.order;

import com.hmdp.messaging.ConfirmedPublisher.State;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import static com.hmdp.utils.RedisConstants.SECKILL_STOCK_KEY;

@Repository
public class OrderReservationStore {
    private static final Logger LOG = LoggerFactory.getLogger(OrderReservationStore.class);
    private static final String PREFIX = "localmind:order:reservation:";
    private static final String DUE = "localmind:order:outbox:due";
    private static final Duration LEASE = Duration.ofSeconds(20);
    private static final Duration WATCHDOG = Duration.ofMinutes(2);
    private static final Duration RETENTION = Duration.ofDays(7);
    private static final DefaultRedisScript<Long> RESERVE = script("seckill.lua");
    private static final DefaultRedisScript<Long> SETTLE = script("order-settle.lua");
    private static final DefaultRedisScript<Long> CLAIM = new DefaultRedisScript<>("""
            local due = redis.call('ZSCORE', KEYS[2], ARGV[1])
            if not due or tonumber(due) > tonumber(ARGV[2]) then return 0 end
            if redis.call('HGET', KEYS[1], 'state') ~= 'PROCESSING' then
                redis.call('ZREM', KEYS[2], ARGV[1])
                return 0
            end
            redis.call('HSET', KEYS[1], 'lease', ARGV[4], 'publishState', 'SENDING')
            redis.call('ZADD', KEYS[2], ARGV[3], ARGV[1])
            return redis.call('HINCRBY', KEYS[1], 'attempts', 1)
            """, Long.class);
    private static final DefaultRedisScript<Long> AFTER_PUBLISH = new DefaultRedisScript<>("""
            if redis.call('HGET', KEYS[1], 'lease') ~= ARGV[2] then return 0 end
            redis.call('HSET', KEYS[1], 'publishState', ARGV[3])
            redis.call('HDEL', KEYS[1], 'lease')
            redis.call('ZADD', KEYS[2], ARGV[4], ARGV[1])
            return 1
            """, Long.class);

    public enum ReservationResult { ACCEPTED, OUT_OF_STOCK, DUPLICATE, UNAVAILABLE }
    public record Reservation(OrderEvent event, String state, String publishState) {}
    public record Claim(OrderEvent event, String lease, long attempt) {}

    private final StringRedisTemplate redis;
    private final Clock clock;

    public OrderReservationStore(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public ReservationResult reserve(OrderEvent event) {
        long order = event.orderId();
        long voucher = event.voucherId();
        Long code = redis.execute(RESERVE, List.of(stock(voucher), buyers(voucher), owners(voucher), key(order), DUE),
                text(event.userId()), text(order), text(voucher), text(clock.millis()));
        return code == null ? ReservationResult.UNAVAILABLE : switch (code.intValue()) {
            case 0 -> ReservationResult.ACCEPTED;
            case 1 -> ReservationResult.OUT_OF_STOCK;
            case 2 -> ReservationResult.DUPLICATE;
            default -> ReservationResult.UNAVAILABLE;
        };
    }

    public Reservation find(long orderId) {
        Map<Object, Object> values = redis.opsForHash().entries(key(orderId));
        if (values.isEmpty()) {
            return null;
        }
        OrderEvent event = new OrderEvent(orderId, Long.parseLong((String) values.get("userId")),
                Long.parseLong((String) values.get("voucherId")));
        return new Reservation(event, (String) values.get("state"), (String) values.get("publishState"));
    }

    List<String> due(int limit) {
        Set<String> result = redis.opsForZSet().rangeByScore(DUE, 0, clock.millis(), 0, limit);
        return result == null ? List.of() : List.copyOf(result);
    }

    Claim claim(long orderId) {
        String lease = UUID.randomUUID().toString();
        long now = clock.millis();
        Long attempt = redis.execute(CLAIM, List.of(key(orderId), DUE), text(orderId), text(now),
                text(now + LEASE.toMillis()), lease);
        if (attempt == null || attempt == 0) {
            return null;
        }
        Reservation reservation = find(orderId);
        return reservation == null || !"PROCESSING".equals(reservation.state())
                ? null : new Claim(reservation.event(), lease, attempt);
    }

    void published(Claim claim, State state) {
        long delay = state == State.CONFIRMED ? WATCHDOG.toMillis()
                : Duration.ofSeconds(1L << Math.min(6, claim.attempt())).toMillis();
        long id = claim.event().orderId();
        redis.execute(AFTER_PUBLISH, List.of(key(id), DUE), text(id), claim.lease(), state.name(),
                text(clock.millis() + delay));
    }

    void settle(OrderEvent event, OrderJournal.State outcome) {
        long order = event.orderId();
        long voucher = event.voucherId();
        Long result = redis.execute(SETTLE, List.of(key(order), DUE, stock(voucher), buyers(voucher), owners(voucher)),
                text(order), text(event.userId()), text(voucher), outcome.name(), text(RETENTION.toSeconds()));
        if (result == null || result == -1) {
            throw new IllegalStateException("Reservation state or inventory disagrees with the database decision");
        }
        if (result == 0 && outcome == OrderJournal.State.FAILED) {
            LOG.atWarn().addKeyValue("orderId", order).log("order_refund_reservation_missing");
        }
    }

    private static String key(long orderId) { return PREFIX + orderId; }
    private static String stock(long voucherId) { return SECKILL_STOCK_KEY + voucherId; }
    private static String buyers(long voucherId) { return "seckill:order:" + voucherId; }
    private static String owners(long voucherId) { return "localmind:order:owners:" + voucherId; }
    private static String text(long number) { return Long.toString(number); }

    private static DefaultRedisScript<Long> script(String path) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(Long.class);
        return script;
    }
}
