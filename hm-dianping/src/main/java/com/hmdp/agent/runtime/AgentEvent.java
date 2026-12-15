package com.hmdp.agent.runtime;

public record AgentEvent(String name, String tool, String status, int step) {
}
