package com.hmdp.agent.telemetry;

import com.hmdp.agent.runtime.AgentContext;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AgentTelemetry implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AgentTelemetry.class);
    private static final String INSTRUMENTATION_NAME = "com.hmdp.localmind.agent";
    private static final int MAX_CONTENT_CHARS = 1000;
    private static final Pattern PHONE_PATTERN = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern SECRET_PATTERN = Pattern.compile(
            "(?i)(bearer\\s+[A-Za-z0-9._-]+|sk-[A-Za-z0-9_-]{8,}|pk-lf-[A-Za-z0-9_-]{8,}|sk-lf-[A-Za-z0-9_-]{8,})");

    private static final AttributeKey<String> SERVICE_NAME = AttributeKey.stringKey("service.name");

    private final Tracer tracer;
    private final SdkTracerProvider provider;
    private final String modelName;
    private final boolean captureContent;
    private final ThreadLocal<String> lastOtelTraceId = new ThreadLocal<>();
    private final ThreadLocal<String> lastRootSpanId = new ThreadLocal<>();
    private final ThreadLocal<ExperimentContext> activeExperiment = new ThreadLocal<>();

    public record ExperimentContext(String experimentId, String experimentName, String datasetId, String itemId) {}

    private AgentTelemetry(Tracer tracer, SdkTracerProvider provider, String modelName, boolean captureContent) {
        this.tracer = tracer;
        this.provider = provider;
        this.modelName = modelName == null || modelName.isBlank() ? "unknown" : modelName;
        this.captureContent = captureContent;
    }

    public static AgentTelemetry noop() {
        return new AgentTelemetry(OpenTelemetry.noop().getTracer(INSTRUMENTATION_NAME), null, "unknown", false);
    }

    public static AgentTelemetry forTesting(Tracer tracer, String modelName, boolean captureContent) {
        return new AgentTelemetry(tracer, null, modelName, captureContent);
    }

    public static AgentTelemetry fromProperties(AgentTelemetryProperties properties, String serviceName, String modelName) {
        if (properties == null || !properties.isEnabled()) {
            return noop();
        }
        String endpoint = properties.resolveOtlpTracesEndpoint();
        boolean hasCreds = properties.hasLangfuseCredentials();
        if (!hasCreds && (properties.getEndpoint() == null || properties.getEndpoint().isBlank())) {
            LOG.warn("localmind.telemetry.otel.enabled=true but Langfuse keys and custom endpoint are missing; falling back to noop telemetry.");
            return noop();
        }
        int timeoutSeconds = Math.max(1, properties.getExportTimeoutSeconds());
        var exporterBuilder = OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint)
                .setTimeout(Duration.ofSeconds(timeoutSeconds));
        if (hasCreds) {
            exporterBuilder.addHeader("Authorization", basicAuthHeader(
                    properties.getLangfusePublicKey().strip(),
                    properties.getLangfuseSecretKey().strip()));
        }
        OtlpHttpSpanExporter exporter = exporterBuilder.build();
        Resource resource = Resource.getDefault().merge(Resource.create(
                Attributes.of(SERVICE_NAME, serviceName == null || serviceName.isBlank() ? "localmind" : serviceName)));
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .setResource(resource)
                .addSpanProcessor(BatchSpanProcessor.builder(exporter)
                        .setExporterTimeout(Duration.ofSeconds(timeoutSeconds))
                        .build())
                .build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .build();
        LOG.info("Enabled OpenTelemetry OTLP exporter for AgentLoop: endpoint={}, captureContent={}",
                endpoint, properties.isCaptureContent());
        return new AgentTelemetry(sdk.getTracer(INSTRUMENTATION_NAME), tracerProvider, modelName, properties.isCaptureContent());
    }

    public static String basicAuthHeader(String publicKey, String secretKey) {
        String raw = publicKey + ":" + secretKey;
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public void setExperimentContext(ExperimentContext context) {
        if (context == null) {
            activeExperiment.remove();
        } else {
            activeExperiment.set(context);
        }
    }

    public String lastOtelTraceId() {
        return lastOtelTraceId.get();
    }

    public String lastRootSpanId() {
        return lastRootSpanId.get();
    }

    public Span startRun(AgentContext context, String request, boolean stream) {
        Span span = tracer.spanBuilder("localmind.agent.run")
                .setSpanKind(SpanKind.INTERNAL)
                .setAttribute("langfuse.session.id", context.sessionId().toString())
                .setAttribute("langfuse.user.id", "user-" + context.userId())
                .setAttribute("localmind.trace_id", context.traceId().toString())
                .setAttribute("localmind.stream", stream)
                .startSpan();
        if (span.getSpanContext().isValid()) {
            lastOtelTraceId.set(span.getSpanContext().getTraceId());
            lastRootSpanId.set(span.getSpanContext().getSpanId());
        } else {
            lastOtelTraceId.remove();
            lastRootSpanId.remove();
        }
        applyExperimentAttributes(span);
        if (captureContent) {
            span.setAttribute("langfuse.observation.input", sanitize(request));
        }
        return span;
    }

    private void applyExperimentAttributes(Span span) {
        ExperimentContext exp = activeExperiment.get();
        if (exp == null || span == null) {
            return;
        }
        span.setAttribute("langfuse.experiment.id", exp.experimentId());
        span.setAttribute("langfuse.experiment.name", exp.experimentName());
        span.setAttribute("langfuse.experiment.dataset.id", exp.datasetId());
        span.setAttribute("langfuse.experiment.item.id", exp.itemId());
        String rootSpanId = lastRootSpanId.get();
        if (rootSpanId != null && !rootSpanId.isBlank()) {
            span.setAttribute("langfuse.experiment.item.root_observation_id", rootSpanId);
        }
    }

    public void finishRun(Span span, String status, int steps, Long inputTokens, Long outputTokens, String outputText) {
        if (span == null) {
            return;
        }
        span.setAttribute("localmind.status", status);
        span.setAttribute("localmind.steps", steps);
        if (inputTokens != null) {
            span.setAttribute("gen_ai.usage.input_tokens", inputTokens);
        }
        if (outputTokens != null) {
            span.setAttribute("gen_ai.usage.output_tokens", outputTokens);
        }
        if (captureContent && outputText != null) {
            span.setAttribute("langfuse.observation.output", sanitize(outputText));
        }
        if (!"SUCCESS".equals(status) && !"NO_RESULTS".equals(status) && !"PARTIAL".equals(status)) {
            span.setStatus(StatusCode.ERROR, status);
        } else {
            span.setStatus(StatusCode.OK);
        }
        span.end();
    }

    public Span startModelCall(int step, boolean stream) {
        Span span = tracer.spanBuilder("gen_ai.chat")
                .setSpanKind(SpanKind.CLIENT)
                .setAttribute("gen_ai.operation.name", "chat")
                .setAttribute("gen_ai.system", "openai")
                .setAttribute("gen_ai.request.model", modelName)
                .setAttribute("localmind.step", step)
                .setAttribute("localmind.stream", stream)
                .startSpan();
        applyExperimentAttributes(span);
        return span;
    }

    public void finishModelCall(Span span, Long inputTokens, Long outputTokens, int toolCallCount, String planText) {
        if (span == null) {
            return;
        }
        if (inputTokens != null) {
            span.setAttribute("gen_ai.usage.input_tokens", inputTokens);
        }
        if (outputTokens != null) {
            span.setAttribute("gen_ai.usage.output_tokens", outputTokens);
        }
        span.setAttribute("localmind.tool_calls.count", toolCallCount);
        if (captureContent && planText != null && !planText.isBlank()) {
            span.setAttribute("langfuse.observation.output", sanitize(planText));
        }
        span.setStatus(StatusCode.OK);
        span.end();
    }

    public void failSpan(Span span, Throwable error) {
        if (span == null) {
            return;
        }
        if (error != null) {
            span.setAttribute("error.type", error.getClass().getSimpleName());
            span.setStatus(StatusCode.ERROR, error.getClass().getSimpleName());
        } else {
            span.setStatus(StatusCode.ERROR);
        }
        span.end();
    }

    public Span startToolCall(int step, String toolName) {
        Span span = tracer.spanBuilder("localmind.agent.tool." + toolName)
                .setSpanKind(SpanKind.INTERNAL)
                .setAttribute("gen_ai.operation.name", "execute_tool")
                .setAttribute("gen_ai.tool.name", toolName)
                .setAttribute("localmind.step", step)
                .startSpan();
        applyExperimentAttributes(span);
        return span;
    }

    public void finishToolCall(Span span, String status, int factsCount) {
        if (span == null) {
            return;
        }
        span.setAttribute("localmind.tool.status", status);
        span.setAttribute("localmind.tool.facts_count", factsCount);
        if ("OK".equals(status) || "EMPTY".equals(status)) {
            span.setStatus(StatusCode.OK);
        } else {
            span.setStatus(StatusCode.ERROR, status);
        }
        span.end();
    }

    public void recordGroundedReply(int factsCount, boolean invalidPlan) {
        Span span = tracer.spanBuilder("localmind.agent.grounded_reply")
                .setSpanKind(SpanKind.INTERNAL)
                .setAttribute("localmind.grounded.facts_count", factsCount)
                .setAttribute("localmind.grounded.invalid_plan", invalidPlan)
                .startSpan();
        applyExperimentAttributes(span);
        span.setStatus(invalidPlan ? StatusCode.ERROR : StatusCode.OK);
        span.end();
    }

    public boolean forceFlush(long timeoutSeconds) {
        if (provider == null) {
            return true;
        }
        return provider.forceFlush().join(timeoutSeconds, TimeUnit.SECONDS).isSuccess();
    }

    @Override
    public void close() {
        if (provider != null) {
            provider.shutdown().join(5, TimeUnit.SECONDS);
        }
    }

    static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String masked = PHONE_PATTERN.matcher(raw).replaceAll("[PHONE]");
        masked = SECRET_PATTERN.matcher(masked).replaceAll("[REDACTED]");
        if (masked.length() > MAX_CONTENT_CHARS) {
            return masked.substring(0, MAX_CONTENT_CHARS) + "...";
        }
        return masked;
    }
}
