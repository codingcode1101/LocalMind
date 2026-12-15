package com.hmdp.agent.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdp.agent.runtime.AgentContext;
import com.hmdp.agent.runtime.AgentDeadline;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;

@Component
public class ToolExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(ToolExecutor.class);
    private static final int MAX_ARGUMENT_CHARS = 600;
    private static final int MAX_RESULT_CHARS = 2600;
    private static final Duration TOOL_TIMEOUT = Duration.ofSeconds(3);

    public enum Status { OK, EMPTY, FORBIDDEN, INVALID_ARGUMENTS, FAILURE, TIMEOUT, BUSY }
    public record Observation(String name, Long shopId, Status status, List<Fact> facts, String wire) {}
    private record Payload(String status, List<Fact> facts, boolean truncated) {}

    private final ToolRegistry registry;
    private final ExecutorService operations;
    private final ObjectMapper json;
    private final ObjectReader strict;

    public ToolExecutor(ToolRegistry registry, @Qualifier("agentOperations") ExecutorService operations, ObjectMapper json) {
        this.registry = registry;
        this.operations = operations;
        this.json = json;
        this.strict = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    public Observation execute(AgentContext context, AgentDeadline deadline, ToolCall call) throws InterruptedException {
        long start = System.nanoTime();
        AgentTool tool = registry.readOnly(call.name());
        Observation observation = tool == null
                ? outcome("unregistered", null, Status.FORBIDDEN, List.of())
                : executeAllowed(tool, context, deadline, call.arguments());
        LOG.atInfo().addKeyValue("traceId", context.traceId()).addKeyValue("tool", observation.name())
                .addKeyValue("status", observation.status()).addKeyValue("elapsedMs", (System.nanoTime() - start) / 1_000_000)
                .log("agent_tool");
        return observation;
    }

    private Observation executeAllowed(AgentTool tool, AgentContext context, AgentDeadline deadline, String raw)
            throws InterruptedException {
        Long shopId = null;
        try {
            if (raw == null || raw.length() > MAX_ARGUMENT_CHARS || !(strict.readTree(raw) instanceof ObjectNode args)) {
                return outcome(tool.name(), null, Status.INVALID_ARGUMENTS, List.of());
            }
            JsonNode id = args.path("shopId");
            if (id.isIntegralNumber() && id.canConvertToLong() && id.longValue() > 0) {
                shopId = id.longValue();
            }
            List<? extends Fact> result = executeRead(tool, context, deadline, args);
            return outcome(tool.name(), shopId, result.isEmpty() ? Status.EMPTY : Status.OK, result);
        } catch (JsonProcessingException e) {
            return outcome(tool.name(), shopId, Status.INVALID_ARGUMENTS, List.of());
        } catch (ExecutionException e) {
            Status status = e.getCause() instanceof IllegalArgumentException ? Status.INVALID_ARGUMENTS : Status.FAILURE;
            return outcome(tool.name(), shopId, status, List.of());
        } catch (TimeoutException e) {
            return outcome(tool.name(), shopId, Status.TIMEOUT, List.of());
        } catch (RejectedExecutionException e) {
            return outcome(tool.name(), shopId, Status.BUSY, List.of());
        }
    }

    private List<? extends Fact> executeRead(AgentTool tool, AgentContext context, AgentDeadline deadline, ObjectNode args)
            throws InterruptedException, TimeoutException, ExecutionException {
        try {
            return deadline.invoke(operations, TOOL_TIMEOUT, () -> tool.handler().execute(context, args));
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof TransientDataAccessException)) {
                throw e;
            }
            return deadline.invoke(operations, TOOL_TIMEOUT, () -> tool.handler().execute(context, args));
        }
    }

    private Observation outcome(String name, Long shopId, Status status, List<? extends Fact> source) {
        List<Fact> facts = new ArrayList<>(source);
        try {
            String wire;
            do {
                wire = json.writeValueAsString(new Payload(status.name(), facts, facts.size() < source.size()));
                if (wire.length() <= MAX_RESULT_CHARS) {
                    return new Observation(name, shopId, status, List.copyOf(facts), wire);
                }
                facts.remove(facts.size() - 1);
            } while (true);
        } catch (JsonProcessingException e) {
            return new Observation(name, shopId, Status.FAILURE, List.of(), "{\"status\":\"FAILURE\",\"facts\":[]}");
        }
    }
}
