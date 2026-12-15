package com.hmdp.agent.model;

import com.hmdp.agent.tool.AgentTool;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

public interface ModelAdapter {
    record Reply(AssistantMessage message, Long inputTokens, Long outputTokens) {}

    boolean available();
    Reply call(List<Message> transcript, List<AgentTool> tools, boolean stream);
}
