package com.hmdp.agent.memory;

import com.hmdp.agent.runtime.AgentContext;
import java.util.List;

public interface ConversationMemory {
    int MAX_TURNS = 4;

    record Exchange(String user, String assistant) {}
    record Snapshot(String version, List<Exchange> exchanges) {
        public Snapshot {
            exchanges = List.copyOf(exchanges);
        }
    }

    Snapshot load(AgentContext context);

    boolean append(AgentContext context, Snapshot snapshot, Exchange exchange);
}
