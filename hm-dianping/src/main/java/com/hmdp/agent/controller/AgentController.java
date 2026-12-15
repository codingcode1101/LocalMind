package com.hmdp.agent.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.hmdp.agent.runtime.AgentContext;
import com.hmdp.agent.runtime.AgentLoop;
import com.hmdp.agent.runtime.AgentResult;
import com.hmdp.agent.tool.Fact;
import com.hmdp.utils.UserHolder;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/agent")
public class AgentController {
    private static final int MAX_MESSAGE = 800;
    private static final int MAX_BODY = 8000;
    private static final Pattern SESSION = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Set<String> FIELDS = Set.of("message", "sessionId");

    private final AgentLoop loop;
    private final ExecutorService streams;
    private final ObjectReader strict;

    public AgentController(AgentLoop loop, @Qualifier("agentStreams") ExecutorService streams, ObjectMapper json) {
        this.loop = loop;
        this.streams = streams;
        strict = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    @PostMapping(path = "/chat", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ChatResponse> chat(HttpServletRequest request) throws InterruptedException {
        Start input = read(request);
        AgentResult result = loop.run(input.context(), input.message(), false, event -> {});
        HttpStatus status = switch (result.status()) {
            case SESSION_CONFLICT -> HttpStatus.CONFLICT;
            case TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
            case BUSY, MODEL_UNAVAILABLE, MEMORY_ERROR -> HttpStatus.SERVICE_UNAVAILABLE;
            case MODEL_ERROR -> HttpStatus.BAD_GATEWAY;
            default -> HttpStatus.OK;
        };
        return ResponseEntity.status(status).header("Cache-Control", "no-store").body(ChatResponse.from(result));
    }

    @PostMapping(path = "/stream", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> stream(HttpServletRequest request) {
        Start input = read(request);
        if (!loop.modelAvailable()) {
            throw new RequestError(HttpStatus.SERVICE_UNAVAILABLE, "服务尚未配置对话模型。");
        }
        SseEmitter emitter = new SseEmitter(AgentLoop.TOTAL_TIMEOUT.plusSeconds(2).toMillis());
        FutureTask<Void> worker = new FutureTask<>(() -> {
            streamReply(input, emitter);
            return null;
        });
        emitter.onCompletion(() -> worker.cancel(true));
        emitter.onError(error -> worker.cancel(true));
        emitter.onTimeout(() -> {
            worker.cancel(true);
            emitter.complete();
        });
        try {
            streams.execute(worker);
        } catch (RejectedExecutionException e) {
            throw new RequestError(HttpStatus.SERVICE_UNAVAILABLE, "服务繁忙，请稍后重试。");
        }
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .header("X-Accel-Buffering", "no").body(emitter);
    }

    private void streamReply(Start input, SseEmitter emitter) {
        try {
            send(emitter, "start", new Session(input.context().sessionId(), input.context().traceId()));
            AgentResult result = loop.run(input.context(), input.message(), true,
                    event -> send(emitter, event.name(), event));
            for (String line : result.text().split("\\R")) {
                send(emitter, "text", new TextDelta(line + "\n"));
            }
            send(emitter, "done", ChatResponse.from(result));
            emitter.complete();
        } catch (StreamClosed e) {
            if (e.getCause() instanceof IOException io) {
                emitter.completeWithError(io);
            } else {
                emitter.complete();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (RuntimeException e) {
            try {
                send(emitter, "error", new ErrorBody("本次请求中断，请重试。"));
            } catch (StreamClosed closed) {
                if (closed.getCause() instanceof IOException io) {
                    emitter.completeWithError(io);
                    return;
                }
            }
            emitter.complete();
        }
    }

    private Start read(HttpServletRequest request) {
        var user = UserHolder.getUser();
        if (user == null || user.getId() == null || user.getId() <= 0) {
            throw new RequestError(HttpStatus.UNAUTHORIZED, "请先登录。");
        }
        try {
            char[] body = new char[MAX_BODY + 1];
            var reader = request.getReader();
            int length = reader.read(body, 0, body.length);
            while (length > 0 && length < body.length) {
                int extra = reader.read(body, length, body.length - length);
                if (extra < 0) {
                    break;
                }
                length += extra;
            }
            if (length <= 0 || length > MAX_BODY) {
                throw new RequestError(HttpStatus.BAD_REQUEST, "请求内容为空或太长。");
            }
            JsonNode node = strict.readTree(new String(body, 0, length));
            if (node == null || !node.isObject()) {
                throw invalidInput();
            }
            node.fieldNames().forEachRemaining(field -> {
                if (!FIELDS.contains(field)) {
                    throw invalidInput();
                }
            });
            JsonNode message = node.path("message");
            if (!message.isTextual() || message.textValue().isBlank() || message.textValue().length() > MAX_MESSAGE) {
                throw invalidInput();
            }
            JsonNode session = node.path("sessionId");
            if (!session.isMissingNode() && !session.isNull()
                    && (!session.isTextual() || !SESSION.matcher(session.textValue()).matches())) {
                throw invalidInput();
            }
            UUID id = session.isMissingNode() || session.isNull() ? UUID.randomUUID() : UUID.fromString(session.textValue());
            return new Start(new AgentContext(user.getId(), id, UUID.randomUUID()), message.textValue().strip());
        } catch (JsonProcessingException e) {
            throw invalidInput();
        } catch (IOException e) {
            throw new RequestError(HttpStatus.BAD_REQUEST, "无法读取请求内容。");
        }
    }

    private static RequestError invalidInput() {
        return new RequestError(HttpStatus.BAD_REQUEST, "请提供 1 至 800 字的 message，sessionId 可填 UUID。");
    }

    private static void send(SseEmitter emitter, String event, Object value) {
        try {
            emitter.send(SseEmitter.event().name(event).data(value, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            throw new StreamClosed(e);
        }
    }

    @ExceptionHandler(RequestError.class)
    ResponseEntity<ErrorBody> onRequestError(RequestError error) {
        return ResponseEntity.status(error.status).header("Cache-Control", "no-store").body(new ErrorBody(error.getMessage()));
    }

    record Start(AgentContext context, String message) {}
    public record Session(UUID sessionId, UUID traceId) {}
    public record TextDelta(String text) {}
    public record ErrorBody(String error) {}

    public record ChatResponse(UUID sessionId, UUID traceId, AgentResult.Status status, String text,
                               List<Fact> evidence, int steps, Long inputTokens, Long outputTokens, long elapsedMs) {
        static ChatResponse from(AgentResult result) {
            return new ChatResponse(result.context().sessionId(), result.context().traceId(), result.status(),
                    result.text(), result.evidence(), result.steps(), result.inputTokens(), result.outputTokens(), result.elapsedMs());
        }
    }

    private static final class RequestError extends RuntimeException {
        final HttpStatus status;
        RequestError(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static final class StreamClosed extends RuntimeException {
        StreamClosed(Exception cause) {
            super(cause);
        }
    }
}
