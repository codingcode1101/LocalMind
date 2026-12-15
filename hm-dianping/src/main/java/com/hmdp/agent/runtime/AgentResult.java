package com.hmdp.agent.runtime;

import com.hmdp.agent.tool.Fact;
import java.util.List;

public record AgentResult(AgentContext context, Status status, String text, List<Fact> evidence,
                          int steps, Long inputTokens, Long outputTokens, long elapsedMs) {
    public enum Status {
        SUCCESS, NO_RESULTS, PARTIAL, MAX_STEPS, CONTEXT_LIMIT, TOOL_ERROR, MODEL_ERROR, MODEL_UNAVAILABLE,
        TIMEOUT, BUSY, SESSION_CONFLICT, MEMORY_ERROR
    }
}
