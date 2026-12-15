package com.hmdp.agent.model;

import com.hmdp.agent.tool.AgentTool;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

@Component
public class SpringAiModelAdapter implements ModelAdapter {
    private final ObjectProvider<ChatModel> models;

    public SpringAiModelAdapter(ObjectProvider<ChatModel> models) {
        this.models = models;
    }

    @Override
    public boolean available() {
        return models.getIfAvailable() != null;
    }

    @Override
    public Reply call(List<Message> transcript, List<AgentTool> tools, boolean stream) {
        ChatModel model = models.getObject();
        List<ToolCallback> definitions = tools.stream().map(SpringAiModelAdapter::definition).toList();
        var options = ToolCallingChatOptions.builder().toolCallbacks(definitions)
                .internalToolExecutionEnabled(false).build();
        Prompt prompt = new Prompt(transcript, options);
        ChatResponse response = stream ? collect(model, prompt) : model.call(prompt);
        if (response == null || response.getResult() == null) {
            throw new IllegalStateException("Empty model response");
        }
        Usage usage = response.getMetadata().getUsage();
        return new Reply(response.getResult().getOutput(), count(usage == null ? null : usage.getPromptTokens()),
                count(usage == null ? null : usage.getCompletionTokens()));
    }

    private static ChatResponse collect(ChatModel model, Prompt prompt) {
        AtomicLong received = new AtomicLong();
        var stream = model.stream(prompt).doOnNext(chunk -> {
            var result = chunk.getResult();
            if (result == null) {
                return;
            }
            var message = result.getOutput();
            long textSize = message.getText() == null ? 0 : message.getText().length();
            for (var call : message.getToolCalls()) {
                textSize += call.arguments() == null ? 0 : call.arguments().length();
            }
            if (received.addAndGet(textSize) > 12_000) {
                throw new IllegalStateException("Model stream exceeds response budget");
            }
        });
        java.util.concurrent.atomic.AtomicReference<ChatResponse> completed = new java.util.concurrent.atomic.AtomicReference<>();
        new MessageAggregator().aggregate(stream, completed::set).blockLast();
        return completed.get();
    }

    private static Long count(Integer value) {
        return value == null || value <= 0 ? null : value.longValue();
    }

    private static ToolCallback definition(AgentTool tool) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(tool.name()).description(tool.description())
                        .inputSchema(tool.schema()).build();
            }

            @Override
            public String call(String input) {
                throw new IllegalStateException("Only AgentLoop can execute tools");
            }
        };
    }
}
