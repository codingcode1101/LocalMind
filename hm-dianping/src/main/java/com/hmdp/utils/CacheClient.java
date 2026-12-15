package com.hmdp.utils;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import static com.hmdp.utils.RedisConstants.CACHE_NULL_TTL;
import static com.hmdp.utils.RedisConstants.LOCK_SHOP_KEY;

@Component
public class CacheClient {
    private static final Logger LOG = LoggerFactory.getLogger(CacheClient.class);
    private static final DefaultRedisScript<Long> REFRESH = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ThreadPoolExecutor rebuilds = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16));

    public CacheClient(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void invalidateShop(long shopId) {
        redis.delete(RedisConstants.CACHE_SHOP_KEY + shopId);
    }

    public void setWithLogicalExpire(String key, Object value, Long time, TimeUnit unit) {
        Duration ttl = Duration.ofMillis(unit.toMillis(time));
        redis.opsForValue().set(key, encode(value, ttl), physicalTtl(value, ttl));
    }

    public <R, ID> R queryWithLogicalExpire(String prefix, ID id, Class<R> type, Function<ID, R> fetch,
                                           Long time, TimeUnit unit) {
        String key = prefix + id;
        Duration ttl = Duration.ofMillis(unit.toMillis(time));
        String stored = redis.opsForValue().get(key);
        if (stored == null) {
            R value = fetch.apply(id);
            redis.opsForValue().setIfAbsent(key, encode(value, ttl), physicalTtl(value, ttl));
            return value;
        }
        if (stored.isBlank()) {
            return null;
        }
        JSONObject object = JSONUtil.parseObj(stored);
        if (!object.containsKey("expireTime")) {
            enqueueRefresh(key, id, stored, fetch, ttl);
            return object.toBean(type);
        }
        RedisData entry = object.toBean(RedisData.class);
        if (entry.getExpireTime() == null || !entry.getExpireTime().isAfter(LocalDateTime.now())) {
            enqueueRefresh(key, id, stored, fetch, ttl);
        }
        return entry.getData() instanceof JSONObject data ? data.toBean(type) : null;
    }

    private <R, ID> void enqueueRefresh(String key, ID id, String oldValue, Function<ID, R> fetch, Duration ttl) {
        String lock = LOCK_SHOP_KEY + id;
        String owner = UUID.randomUUID().toString();
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lock, owner, Duration.ofSeconds(10)))) {
            return;
        }
        try {
            rebuilds.execute(() -> {
                try {
                    R newValue = fetch.apply(id);
                    redis.execute(REFRESH, List.of(key), oldValue, encode(newValue, ttl),
                            Long.toString(physicalTtl(newValue, ttl).toMillis()));
                } catch (RuntimeException e) {
                    LOG.atWarn().addKeyValue("errorType", e.getClass().getSimpleName()).log("shop_cache_refresh_failed");
                } finally {
                    redis.execute(UNLOCK, List.of(lock), owner);
                }
            });
        } catch (RejectedExecutionException e) {
            redis.execute(UNLOCK, List.of(lock), owner);
        }
    }

    private static String encode(Object value, Duration ttl) {
        if (value == null) {
            return "";
        }
        RedisData entry = new RedisData();
        entry.setData(value);
        entry.setExpireTime(LocalDateTime.now().plus(ttl));
        return JSONUtil.toJsonStr(entry);
    }

    private static Duration physicalTtl(Object value, Duration ttl) {
        return value == null ? Duration.ofMinutes(CACHE_NULL_TTL)
                : ttl.plusMinutes(30).plusSeconds(ThreadLocalRandom.current().nextLong(90));
    }

    @PreDestroy
    void close() {
        rebuilds.shutdownNow();
    }
}
