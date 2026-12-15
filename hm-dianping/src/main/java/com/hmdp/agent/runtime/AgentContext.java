package com.hmdp.agent.runtime;

import java.util.UUID;

public record AgentContext(long userId, UUID sessionId, UUID traceId) {
    public AgentContext {
        if (userId <= 0 || sessionId == null || traceId == null) {
            throw new IllegalArgumentException("Invalid authenticated context");
        }
    }
}
