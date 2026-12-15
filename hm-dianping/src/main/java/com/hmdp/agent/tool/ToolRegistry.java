package com.hmdp.agent.tool;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

@Component
public class ToolRegistry {
    private final Map<String, AgentTool> tools = new TreeMap<>();

    public ToolRegistry(List<AgentTool> registered) {
        for (AgentTool tool : registered) {
            if (tools.putIfAbsent(tool.name(), tool) != null) {
                throw new IllegalStateException("Duplicate Agent tool: " + tool.name());
            }
        }
    }

    public List<AgentTool> advertised() {
        return tools.values().stream().filter(tool -> tool.access() == AgentTool.Access.READ).toList();
    }

    public AgentTool readOnly(String name) {
        AgentTool tool = tools.get(name);
        return tool != null && tool.access() == AgentTool.Access.READ ? tool : null;
    }
}
