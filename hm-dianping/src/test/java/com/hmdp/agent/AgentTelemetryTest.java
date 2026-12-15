package com.hmdp.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.agent.context.ContextBuilder;
import com.hmdp.agent.memory.ConversationMemory;
import com.hmdp.agent.model.ModelAdapter;
import com.hmdp.agent.runtime.AgentContext;
import com.hmdp.agent.runtime.AgentLoop;
import com.hmdp.agent.runtime.AgentResult;
import com.hmdp.agent.runtime.GroundedReply;
import com.hmdp.agent.telemetry.AgentTelemetry;
import com.hmdp.agent.telemetry.AgentTelemetryProperties;
import com.hmdp.agent.tool.AgentTool;
import com.hmdp.agent.tool.Fact;
import com.hmdp.agent.tool.ToolExecutor;
import com.hmdp.agent.tool.ToolRegistry;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;

import static org.assertj.core.api.Assertions.assertThat;

class AgentTelemetryTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final Fact.Shop SHOP = new Fact.Shop(8, "样本寿司店", "测试商圈", "测试地址",
            88L, new BigDecimal("4.6"), "11:00-22:00");
    private final ExecutorService operations = Executors.newSingleThreadExecutor();

    @AfterEach
    void tearDown() {
        operations.shutdownNow();
    }

    @Test
    void recordsSpanHierarchyAndOmitsRawContentByDefault() throws Exception {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
        AgentTelemetry telemetry = AgentTelemetry.forTesting(sdk.getTracer("test"), "gpt-4.1-mini", false);

        AgentLoop loop = buildLoop(telemetry);
        AgentContext ctx = new AgentContext(42L, UUID.randomUUID(), UUID.randomUUID());
        AgentResult result = loop.run(ctx, "帮我找人均100以内日料，手机号13800138000", false, event -> {});

        assertThat(result.status()).isEqualTo(AgentResult.Status.SUCCESS);
        List<SpanData> spans = exporter.getFinishedSpanItems();
        assertThat(spans).extracting(SpanData::getName)
                .containsExactlyInAnyOrder(
                        "localmind.agent.run",
                        "gen_ai.chat",
                        "localmind.agent.tool.search_shops",
                        "gen_ai.chat",
                        "localmind.agent.grounded_reply");

        SpanData root = spans.stream().filter(s -> s.getName().equals("localmind.agent.run")).findFirst().orElseThrow();
        assertThat(root.getAttributes().get(AttributeKey.stringKey("langfuse.session.id")))
                .isEqualTo(ctx.sessionId().toString());
        assertThat(root.getAttributes().get(AttributeKey.stringKey("langfuse.user.id")))
                .isEqualTo("user-42");
        assertThat(root.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens")))
                .isEqualTo(30L);
        assertThat(root.getAttributes().get(AttributeKey.longKey("gen_ai.usage.output_tokens")))
                .isEqualTo(18L);
        assertThat(root.getAttributes().get(AttributeKey.stringKey("langfuse.observation.input")))
                .isNull();

        for (SpanData span : spans) {
            assertThat(span.getTraceId()).isEqualTo(root.getTraceId());
            if (!span.equals(root)) {
                assertThat(span.getParentSpanId()).isEqualTo(root.getSpanId());
            }
            assertThat(span.getAttributes().asMap().values().toString()).doesNotContain("13800138000");
        }
        provider.shutdown();
    }

    @Test
    void redactsSensitiveDataWhenContentCaptureEnabled() throws Exception {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
        AgentTelemetry telemetry = AgentTelemetry.forTesting(sdk.getTracer("test"), "gpt-4.1-mini", true);

        AgentLoop loop = buildLoop(telemetry);
        AgentContext ctx = new AgentContext(7L, UUID.randomUUID(), UUID.randomUUID());
        loop.run(ctx, "联系13912345678，token Bearer abc.def.ghi 和 sk-lf-1234567890", false, event -> {});

        SpanData root = exporter.getFinishedSpanItems().stream()
                .filter(s -> s.getName().equals("localmind.agent.run"))
                .findFirst().orElseThrow();
        String input = root.getAttributes().get(AttributeKey.stringKey("langfuse.observation.input"));
        assertThat(input).contains("[PHONE]", "[REDACTED]")
                .doesNotContain("13912345678", "abc.def.ghi", "sk-lf-1234567890");
        provider.shutdown();
    }

    @Test
    void exportsOtlpProtobufWithLangfuseBasicAuthHeader() throws Exception {
        AtomicReference<String> receivedPath = new AtomicReference<>();
        AtomicReference<String> receivedAuth = new AtomicReference<>();
        AtomicReference<String> receivedContentType = new AtomicReference<>();
        AtomicReference<byte[]> receivedBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/public/otel/v1/traces", exchange -> {
            receivedPath.set(exchange.getRequestURI().getPath());
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            receivedContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            receivedBody.set(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, 0);
            exchange.close();
        });
        server.start();
        try {
            AgentTelemetryProperties props = new AgentTelemetryProperties();
            props.setEnabled(true);
            props.setLangfuseBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            props.setLangfusePublicKey("pk-lf-test");
            props.setLangfuseSecretKey("sk-lf-test");
            props.setExportTimeoutSeconds(3);

            try (AgentTelemetry telemetry = AgentTelemetry.fromProperties(props, "localmind-test", "gpt-4.1-mini")) {
                AgentLoop loop = buildLoop(telemetry);
                AgentContext ctx = new AgentContext(9L, UUID.randomUUID(), UUID.randomUUID());
                AgentResult result = loop.run(ctx, "查寿司店", false, event -> {});
                assertThat(result.status()).isEqualTo(AgentResult.Status.SUCCESS);
                assertThat(telemetry.forceFlush(3)).isTrue();
            }

            assertThat(receivedPath.get()).isEqualTo("/api/public/otel/v1/traces");
            assertThat(receivedAuth.get()).isEqualTo(AgentTelemetry.basicAuthHeader("pk-lf-test", "sk-lf-test"));
            assertThat(receivedContentType.get()).contains("application/x-protobuf");
            assertThat(receivedBody.get()).isNotNull().isNotEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LOCALMIND_OTEL_LIVE_SMOKE", matches = "true")
    void exportsLiveTraceToLangfuseCloud() throws Exception {
        AgentTelemetryProperties props = new AgentTelemetryProperties();
        props.setEnabled(true);
        props.setLangfuseBaseUrl(System.getenv().getOrDefault("LANGFUSE_BASE_URL", "https://cloud.langfuse.com"));
        props.setLangfusePublicKey(System.getenv("LANGFUSE_PUBLIC_KEY"));
        props.setLangfuseSecretKey(System.getenv("LANGFUSE_SECRET_KEY"));
        props.setCaptureContent(true);
        props.setExportTimeoutSeconds(10);

        try (AgentTelemetry telemetry = AgentTelemetry.fromProperties(props, "localmind", "gpt-4.1-mini")) {
            AgentLoop loop = buildLoop(telemetry);
            AgentContext ctx = new AgentContext(1001L, UUID.randomUUID(), UUID.randomUUID());
            AgentResult result = loop.run(ctx, "帮我找一家人均100以内的寿司店，联系13800138000", false, event -> {});
            assertThat(result.status()).isEqualTo(AgentResult.Status.SUCCESS);
            assertThat(telemetry.forceFlush(10)).isTrue();
            System.out.println("LIVE_SMOKE_SESSION_ID=" + ctx.sessionId());
            System.out.println("LIVE_SMOKE_TRACE_ID=" + ctx.traceId());
        }
    }

    private AgentLoop buildLoop(AgentTelemetry telemetry) {
        Queue<ModelAdapter.Reply> replies = new ArrayDeque<>();
        ToolCall call = new ToolCall("call_1", "function", "search_shops", "{\"keyword\":\"寿司\"}");
        replies.add(new ModelAdapter.Reply(
                AssistantMessage.builder().content("").toolCalls(List.of(call)).build(), 12L, 8L));
        replies.add(new ModelAdapter.Reply(
                new AssistantMessage("{\"shopIds\":[8],\"quotes\":[]}"), 18L, 10L));

        ModelAdapter model = new ModelAdapter() {
            @Override
            public boolean available() {
                return true;
            }

            @Override
            public Reply call(List<Message> transcript, List<AgentTool> tools, boolean stream) {
                return replies.remove();
            }
        };

        AgentTool searchTool = new AgentTool("search_shops", "search", "{}", AgentTool.Access.READ,
                (owner, args) -> List.of(SHOP));

        ConversationMemory memory = new ConversationMemory() {
            @Override
            public Snapshot load(AgentContext context) {
                return new Snapshot("test", List.of());
            }

            @Override
            public boolean append(AgentContext context, Snapshot expected, Exchange exchange) {
                return true;
            }
        };

        ToolRegistry registry = new ToolRegistry(List.of(searchTool));
        ToolExecutor toolExecutor = new ToolExecutor(registry, operations, JSON);
        return new AgentLoop(model, registry, toolExecutor, new ContextBuilder(), memory,
                new GroundedReply(JSON), operations, telemetry);
    }
}
