package com.hmdp.agent.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.agent.runtime.AgentContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class RedisConversationMemory implements ConversationMemory {
    private static final Duration TTL = Duration.ofMinutes(30);
    private static final int MAX_ENTRY_CHARS = 12_000;
    private static final DefaultRedisScript<Long> APPEND = new DefaultRedisScript<>("""
            local current = redis.call('GET', KEYS[1]) or ''
            if current ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            return 1
            """, Long.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public RedisConversationMemory(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    @Override
    public Snapshot load(AgentContext context) {
        String raw = redis.opsForValue().getAndExpire(key(context), TTL);
        if (raw == null) {
            return new Snapshot("", List.of());
        }
        int separator = raw.indexOf('\n');
        if (separator != 36 || raw.length() > MAX_ENTRY_CHARS) {
            throw new IllegalStateException("Invalid conversation data");
        }
        try {
            List<Exchange> exchanges = json.readValue(raw.substring(separator + 1), new TypeReference<>() {});
            if (exchanges.size() > MAX_TURNS) {
                throw new IllegalStateException("Invalid conversation length");
            }
            return new Snapshot(raw, exchanges);
        } catch (JsonProcessingException | NullPointerException e) {
            throw new IllegalStateException("Invalid conversation data");
        }
    }

    @Override
    public boolean append(AgentContext context, Snapshot snapshot, Exchange exchange) {
        List<Exchange> next = new ArrayList<>(snapshot.exchanges());
        next.add(exchange);
        next = next.subList(Math.max(0, next.size() - MAX_TURNS), next.size());
        try {
            String raw = UUID.randomUUID() + "\n" + json.writeValueAsString(next);
            if (raw.length() > MAX_ENTRY_CHARS) {
                throw new IllegalStateException("Conversation exceeds storage budget");
            }
            return Long.valueOf(1).equals(redis.execute(APPEND, List.of(key(context)), snapshot.version(),
                    raw, Long.toString(TTL.toSeconds())));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot encode conversation");
        }
    }

    private String key(AgentContext context) {
        return "localmind:conversation:" + context.userId() + ":" + context.sessionId();
    }
}
