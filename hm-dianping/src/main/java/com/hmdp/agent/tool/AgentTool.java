package com.hmdp.agent.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdp.agent.runtime.AgentContext;
import java.util.List;

public record AgentTool(String name, String description, String schema, Access access, Handler handler) {
    public enum Access { READ, WRITE }

    @FunctionalInterface
    public interface Handler {
        List<? extends Fact> execute(AgentContext context, ObjectNode arguments);
    }
}
