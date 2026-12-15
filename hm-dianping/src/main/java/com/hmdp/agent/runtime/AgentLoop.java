package com.hmdp.agent.runtime;

import com.hmdp.agent.context.ContextBuilder;
import com.hmdp.agent.memory.ConversationMemory;
import com.hmdp.agent.memory.ConversationMemory.Exchange;
import com.hmdp.agent.memory.ConversationMemory.Snapshot;
import com.hmdp.agent.model.ModelAdapter;
import com.hmdp.agent.model.ModelAdapter.Reply;
import com.hmdp.agent.runtime.AgentResult.Status;
import com.hmdp.agent.telemetry.AgentTelemetry;
import com.hmdp.agent.tool.AgentTool;
import com.hmdp.agent.tool.ToolExecutor;
import com.hmdp.agent.tool.ToolExecutor.Observation;
import com.hmdp.agent.tool.ToolRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

@Service
public class AgentLoop {
    public static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(28);
    public static final int MAX_STEPS = 5;
    private static final Duration MODEL_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration MEMORY_TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_CALLS_PER_STEP = 10;
    private static final Pattern CALL_ID = Pattern.compile("[A-Za-z0-9_-]{1,100}");
    private static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Logger LOG = LoggerFactory.getLogger(AgentLoop.class);

    private final ModelAdapter model;
    private final ToolRegistry registry;
    private final ToolExecutor tools;
    private final ContextBuilder contexts;
    private final ConversationMemory memory;
    private final GroundedReply responses;
    private final ExecutorService operations;
    private final AgentTelemetry telemetry;

    public AgentLoop(ModelAdapter model, ToolRegistry registry, ToolExecutor tools, ContextBuilder contexts,
                     ConversationMemory memory, GroundedReply responses,
                     @Qualifier("agentOperations") ExecutorService operations) {
        this(model, registry, tools, contexts, memory, responses, operations, AgentTelemetry.noop());
    }

    @Autowired
    public AgentLoop(ModelAdapter model, ToolRegistry registry, ToolExecutor tools, ContextBuilder contexts,
                     ConversationMemory memory, GroundedReply responses,
                     @Qualifier("agentOperations") ExecutorService operations,
                     AgentTelemetry telemetry) {
        this.model = model;
        this.registry = registry;
        this.tools = tools;
        this.contexts = contexts;
        this.memory = memory;
        this.responses = responses;
        this.operations = operations;
        this.telemetry = telemetry == null ? AgentTelemetry.noop() : telemetry;
    }

    public boolean modelAvailable() {
        return model.available();
    }

    public AgentResult run(AgentContext context, String request, boolean stream, Consumer<AgentEvent> events)
            throws InterruptedException {
        long started = System.nanoTime();
        AgentDeadline deadline = new AgentDeadline(TOTAL_TIMEOUT);
        Run run = new Run();
        Span runSpan = telemetry.startRun(context, request, stream);
        Status status = Status.MODEL_ERROR;
        AgentResult finalResult = null;
        try (Scope ignored = runSpan.makeCurrent()) {
            try {
                if (!model.available()) {
                    status = Status.MODEL_UNAVAILABLE;
                    finalResult = result(context, started, run, status);
                    return finalResult;
                }
                Snapshot snapshot;
                try {
                    snapshot = deadline.invoke(operations, MEMORY_TIMEOUT, () -> memory.load(context));
                } catch (ExecutionException e) {
                    logFailure(context, "load_memory", e.getCause());
                    status = Status.MEMORY_ERROR;
                    finalResult = result(context, started, run, status);
                    return finalResult;
                }
                status = execute(context, request, stream, events, snapshot, deadline, run);
                if (status == Status.SUCCESS || status == Status.NO_RESULTS || status == Status.PARTIAL) {
                    status = save(context, request, snapshot, deadline, run, status);
                }
            } catch (TimeoutException e) {
                status = Status.TIMEOUT;
            } catch (RejectedExecutionException e) {
                status = Status.BUSY;
            }
            finalResult = result(context, started, run, status);
            return finalResult;
        } finally {
            telemetry.finishRun(runSpan, status.name(), run.steps, run.inputTokens, run.outputTokens,
                    finalResult == null ? null : finalResult.text());
        }
    }

    private Status execute(AgentContext context, String request, boolean stream, Consumer<AgentEvent> events,
                           Snapshot snapshot, AgentDeadline deadline, Run run)
            throws TimeoutException, InterruptedException {
        List<AgentTool> definitions = registry.advertised();
        int schemaChars = definitions.stream().mapToInt(tool -> tool.schema().length() + tool.description().length()
                + tool.name().length()).sum();
        List<Message> current = new ArrayList<>();
        Set<String> callIds = new HashSet<>();
        for (int step = 1; step <= MAX_STEPS; step++) {
            List<Message> transcript = contexts.build(request, snapshot.exchanges(), current, schemaChars);
            if (transcript.isEmpty()) {
                return Status.CONTEXT_LIMIT;
            }
            run.steps = step;
            long modelStarted = System.nanoTime();
            Span modelSpan = telemetry.startModelCall(step, stream);
            Reply reply;
            try (Scope ignored = modelSpan.makeCurrent()) {
                try {
                    reply = deadline.invoke(operations, MODEL_TIMEOUT, () -> model.call(transcript, definitions, stream));
                } catch (ExecutionException e) {
                    telemetry.failSpan(modelSpan, e.getCause());
                    logFailure(context, "model", e.getCause());
                    return Status.MODEL_ERROR;
                } catch (TimeoutException | RejectedExecutionException | InterruptedException e) {
                    telemetry.failSpan(modelSpan, e);
                    throw e;
                } finally {
                    LOG.atInfo().addKeyValue("traceId", context.traceId()).addKeyValue("step", step)
                            .addKeyValue("elapsedMs", elapsed(modelStarted)).log("agent_model");
                }
                List<ToolCall> calls = reply.message().getToolCalls();
                telemetry.finishModelCall(modelSpan, reply.inputTokens(), reply.outputTokens(),
                        calls.size(), calls.isEmpty() ? reply.message().getText() : null);
            }
            run.inputTokens = add(run.inputTokens, reply.inputTokens());
            run.outputTokens = add(run.outputTokens, reply.outputTokens());
            List<ToolCall> calls = reply.message().getToolCalls();
            if (calls.isEmpty()) {
                run.plan = reply.message().getText();
                return completed(run);
            }
            if (!valid(calls, callIds)) {
                LOG.atWarn().addKeyValue("traceId", context.traceId()).addKeyValue("step", step)
                        .addKeyValue("callsSize", calls.size()).log("agent_invalid_tool_calls");
                return Status.MODEL_ERROR;
            }
            List<ToolResponse> results = new ArrayList<>();
            current.add(reply.message());
            for (ToolCall call : calls) {
                deadline.check();
                AgentTool tool = registry.readOnly(call.name());
                String name = tool == null ? "unregistered" : tool.name();
                events.accept(new AgentEvent("tool_started", name, "STARTED", step));
                Span toolSpan = telemetry.startToolCall(step, name);
                Observation observation;
                try (Scope ignored = toolSpan.makeCurrent()) {
                    observation = tools.execute(context, deadline, call);
                    telemetry.finishToolCall(toolSpan, observation.status().name(), observation.facts().size());
                } catch (RuntimeException | InterruptedException e) {
                    telemetry.failSpan(toolSpan, e);
                    throw e;
                }
                run.observations.add(observation);
                results.add(new ToolResponse(call.id(), call.name(), observation.wire()));
                events.accept(new AgentEvent("tool_finished", name, observation.status().name(), step));
            }
            current.add(ToolResponseMessage.builder().responses(results).build());
        }
        return Status.MAX_STEPS;
    }

    private Status save(AgentContext context, String request, Snapshot snapshot, AgentDeadline deadline, Run run, Status status)
            throws InterruptedException {
        var answer = run.answer;
        String summary = answer.text();
        int end = summary.offsetByCodePoints(0, Math.min(800, summary.codePointCount(0, summary.length())));
        Exchange exchange = new Exchange(request, summary.substring(0, end));
        try {
            boolean stored = deadline.invoke(operations, MEMORY_TIMEOUT, () -> memory.append(context, snapshot, exchange));
            return stored ? status : Status.SESSION_CONFLICT;
        } catch (ExecutionException e) {
            logFailure(context, "save_memory", e.getCause());
            return Status.MEMORY_ERROR;
        } catch (TimeoutException | RejectedExecutionException e) {
            logFailure(context, "save_memory", e);
            return Status.MEMORY_ERROR;
        }
    }

    private Status completed(Run run) {
        run.answer = responses.render(run.plan, run.observations);
        telemetry.recordGroundedReply(run.answer.facts().size(), run.answer.invalidPlan());
        if (run.observations.isEmpty()) {
            return Status.NO_RESULTS;
        }
        boolean successful = run.observations.stream().anyMatch(observation -> !observation.facts().isEmpty());
        boolean unavailable = run.observations.stream().anyMatch(observation -> switch (observation.status()) {
            case FAILURE, TIMEOUT, BUSY -> true;
            default -> false;
        });
        if (successful) {
            return unavailable || run.answer.invalidPlan() ? Status.PARTIAL : Status.SUCCESS;
        }
        return run.observations.stream().anyMatch(observation -> observation.status() == ToolExecutor.Status.EMPTY)
                && !unavailable ? Status.NO_RESULTS : Status.TOOL_ERROR;
    }

    private AgentResult result(AgentContext context, long started, Run run, Status status) {
        GroundedReply.Answer answer = run.answer == null ? responses.render(run.plan, run.observations) : run.answer;
        String message = notice(status);
        String text = message.isEmpty() ? answer.text()
                : answer.facts().isEmpty() ? message : message + "\n" + answer.text();
        long time = elapsed(started);
        LOG.atInfo().addKeyValue("traceId", context.traceId()).addKeyValue("status", status)
                .addKeyValue("elapsedMs", time).addKeyValue("steps", run.steps)
                .addKeyValue("inputTokens", run.inputTokens).addKeyValue("outputTokens", run.outputTokens)
                .log("agent_complete");
        return new AgentResult(context, status, text, answer.facts(), run.steps, run.inputTokens, run.outputTokens, time);
    }

    private static boolean valid(List<ToolCall> calls, Set<String> ids) {
        if (calls.size() > MAX_CALLS_PER_STEP) {
            return false;
        }
        for (ToolCall call : calls) {
            if (!"function".equals(call.type()) || call.id() == null || !CALL_ID.matcher(call.id()).matches()
                    || call.name() == null || !TOOL_NAME.matcher(call.name()).matches() || !ids.add(call.id())
                    || call.arguments() == null || call.arguments().length() > 2000) {
                return false;
            }
        }
        return true;
    }

    private static void logFailure(AgentContext context, String stage, Throwable error) {
        LOG.atWarn().addKeyValue("traceId", context.traceId()).addKeyValue("stage", stage)
                .addKeyValue("errorType", error.getClass().getSimpleName()).log("agent_failure");
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static Long add(Long previous, Long reported) {
        if (reported == null) {
            return previous;
        }
        return reported + (previous == null ? 0 : previous);
    }

    private static String notice(Status status) {
        return switch (status) {
            case SUCCESS, NO_RESULTS -> "";
            case PARTIAL -> "以下是本次能够核对的查询结果。";
            case MAX_STEPS -> "查询已达到最大步骤数。";
            case CONTEXT_LIMIT -> "本次查询已达到上下文上限。";
            case TOOL_ERROR -> "查询工具未取得可用结果，请调整条件后重试。";
            case MODEL_ERROR -> "模型未完成本次查询，请重试。";
            case MODEL_UNAVAILABLE -> "服务尚未配置对话模型。";
            case TIMEOUT -> "查询超时，请缩小范围后重试。";
            case BUSY -> "服务繁忙，请稍后重试。";
            case SESSION_CONFLICT -> "同一会话已有另一条回复保存，请重新发送本条消息。";
            case MEMORY_ERROR -> "无法确认会话历史是否已保存，请检查后再重试。";
        };
    }

    private static final class Run {
        final List<Observation> observations = new ArrayList<>();
        String plan;
        GroundedReply.Answer answer;
        int steps;
        Long inputTokens;
        Long outputTokens;
    }
}
