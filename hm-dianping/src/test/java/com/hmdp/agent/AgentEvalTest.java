package com.hmdp.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.agent.context.ContextBuilder;
import com.hmdp.agent.memory.ConversationMemory;
import com.hmdp.agent.model.ModelAdapter;
import com.hmdp.agent.runtime.AgentContext;
import com.hmdp.agent.runtime.AgentDeadline;
import com.hmdp.agent.runtime.AgentEvent;
import com.hmdp.agent.runtime.AgentLoop;
import com.hmdp.agent.runtime.AgentResult;
import com.hmdp.agent.runtime.GroundedReply;
import com.hmdp.agent.tool.AgentTool;
import com.hmdp.agent.tool.Fact;
import com.hmdp.agent.tool.ToolExecutor;
import com.hmdp.agent.tool.ToolRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentEvalTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final Fact.Shop SHOP = new Fact.Shop(8, "样本寿司店", "测试商圈", "测试地址",
            88L, new BigDecimal("4.3"), "11:00-22:00");
    private static final Fact.Review REVIEW = new Fact.Review(8, "blog-2", "探店笔记", "聊天环境安静，周末需要等位。");
    private static final String PLAN = """
            {"shopIds":[8],"quotes":[{"shopId":8,"reviewId":"blog-2","quote":"聊天环境安静","aspect":"SCENE"}]}
            """;
    private final ExecutorService operations = Executors.newSingleThreadExecutor();

    @AfterEach
    void stop() {
        operations.shutdownNow();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void scriptedToolEvaluation(Sample sample) throws Exception {
        List<JsonNode> acceptedArguments = new ArrayList<>();
        List<AgentEvent> events = new ArrayList<>();
        var model = new ScriptedModel();
        List<AgentTool> registered = catalog(acceptedArguments, sample.id);
        var memory = new TestMemory();
        var context = context();
        for (int i = 0; i < sample.tools.size(); i++) {
            model.replies.add(call(sample.tools.get(i), sample.arguments.get(i).toString(), i));
        }
        if (!sample.id.equals("limit")) {
            model.replies.add(new AssistantMessage(sample.id.equals("multi") ? PLAN : "{\"shopIds\":[8],\"quotes\":[]}"));
        }
        AgentResult result = loop(model, registered, memory).run(context, sample.input, false, events::add);
        assertThat(result.status().name()).isEqualTo(sample.expected);
        assertThat(events.stream().filter(event -> event.name().equals("tool_started")).map(AgentEvent::tool))
                .containsExactlyElementsOf(sample.id.equals("forbidden") ? List.of("unregistered") : sample.tools);
        assertThat(acceptedArguments).containsExactlyElementsOf(
                sample.id.equals("forbidden") ? List.of() : sample.arguments);
        if (sample.id.equals("multi")) {
            assertThat(result.text()).contains("样本寿司店", "聊天环境安静", "测试代金券");
            assertThat(result.evidence()).anyMatch(Fact.Review.class::isInstance).anyMatch(Fact.Voucher.class::isInstance);
        }
        if (sample.id.equals("limit")) {
            assertThat(result.steps()).isEqualTo(AgentLoop.MAX_STEPS);
        }
        assertThat(result.inputTokens()).isNull();
        System.out.printf("EVAL id=%s status=%s tools=%d acceptedArgs=%d elapsedMs=%d tokens=unreported%n",
                sample.id, result.status(), sample.tools.size(), acceptedArguments.size(), result.elapsedMs());
    }

    @Test
    void historyAndIdentityAcrossTurns() throws Exception {
        var model = new ScriptedModel();
        var memory = new TestMemory();
        var args = new ArrayList<JsonNode>();
        AgentLoop loop = loop(model, catalog(args, "multi_turn"), memory);
        AgentContext context = context();
        model.replies.add(call("search_shops", "{\"keyword\":\"寿司\"}", 1));
        model.replies.add(new AssistantMessage("{\"shopIds\":[8],\"quotes\":[]}"));
        model.replies.add(call("search_shops", "{\"keyword\":\"寿司\",\"maxPrice\":150}", 2));
        model.replies.add(new AssistantMessage("{\"shopIds\":[8],\"quotes\":[]}"));
        model.replies.add(call("get_available_vouchers", "{\"shopId\":8}", 3));
        model.replies.add(new AssistantMessage("{\"shopIds\":[8],\"quotes\":[]}"));

        loop.run(context, "帮我找一家日料店", false, event -> {});
        loop.run(context, "人均控制在150元以内", false, event -> {});
        var third = loop.run(context, "查一下优惠券", false, event -> {});
        List<Message> firstThirdStep = model.transcripts.get(4);
        assertThat(firstThirdStep.stream().filter(UserMessage.class::isInstance).map(Message::getText))
                .containsExactly("帮我找一家日料店", "人均控制在150元以内", "查一下优惠券");
        assertThat(third.text()).contains("测试代金券");
        assertThat(args).hasSize(3);
        assertThat(args.get(1).path("maxPrice").intValue()).isEqualTo(150);
        assertThat(args.get(2).path("shopId").intValue()).isEqualTo(8);
        assertThat(memory.lastUserId).isEqualTo(context.userId());
        System.out.printf("EVAL id=multi_turn status=%s tools=3 acceptedArgs=3 elapsedMs=%d tokens=unreported%n",
                third.status(), third.elapsedMs());
    }

    @Test
    void fabricatedQuoteAndUnverifiedIdAreDropped() throws Exception {
        var model = new ScriptedModel();
        model.replies.add(call("get_shop_reviews", "{\"shopId\":8}", 9));
        model.replies.add(new AssistantMessage("""
                {"shopIds":[999],"quotes":[{"shopId":8,"reviewId":"blog-2","quote":"每周二包场","aspect":"SCENE"}]}
                """));
        var result = loop(model, catalog(new ArrayList<>(), "quote"), new TestMemory())
                .run(context(), "这家店适合做什么", false, event -> {});
        assertThat(result.status()).isEqualTo(AgentResult.Status.PARTIAL);
        assertThat(result.text()).contains("聊天环境安静").doesNotContain("999", "包场");
    }

    @Test
    void contradictoryToolArgumentsNeverReachHandler() throws Exception {
        var model = new ScriptedModel();
        model.replies.add(call("get_shop_detail", "{\"shopId\":8,\"shopId\":9}", 9));
        model.replies.add(new AssistantMessage("{\"shopIds\":[],\"quotes\":[]}"));
        List<JsonNode> arguments = new ArrayList<>();
        List<AgentEvent> events = new ArrayList<>();
        loop(model, catalog(arguments, "guard"), new TestMemory()).run(context(), "查商铺", false, events::add);
        assertThat(arguments).isEmpty();
        assertThat(events.get(1).status()).isEqualTo("INVALID_ARGUMENTS");
    }

    @Test
    void operationDeadlineCancelsWork() throws InterruptedException {
        var interrupted = new java.util.concurrent.CountDownLatch(1);
        assertThatThrownBy(() -> new AgentDeadline(Duration.ofSeconds(1))
                .invoke(operations, Duration.ofMillis(100), () -> {
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException exception) {
                        interrupted.countDown();
                        throw exception;
                    }
                    return null;
                })).isInstanceOf(TimeoutException.class);
        assertThat(interrupted.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    private AgentLoop loop(ModelAdapter model, List<AgentTool> tools, ConversationMemory memory) {
        var registry = new ToolRegistry(tools);
        return new AgentLoop(model, registry, new ToolExecutor(registry, operations, JSON),
                new ContextBuilder(), memory, new GroundedReply(JSON), operations);
    }

    private static List<AgentTool> catalog(List<JsonNode> recorded, String scenario) {
        return List.of(new AgentTool("search_shops", "search", "{}", AgentTool.Access.READ, (owner, args) -> {
                    recorded.add(args);
                    return scenario.equals("empty") ? List.of() : List.of(SHOP);
                }), new AgentTool("get_shop_detail", "detail", "{}", AgentTool.Access.READ, (owner, args) -> {
                    recorded.add(args);
                    return List.of(SHOP);
                }), new AgentTool("get_shop_reviews", "reviews", "{}", AgentTool.Access.READ, (owner, args) -> {
                    recorded.add(args);
                    return List.of(REVIEW);
                }), new AgentTool("get_available_vouchers", "offers", "{}", AgentTool.Access.READ, (owner, args) -> {
                    recorded.add(args);
                    if (scenario.equals("tool_error")) {
                        throw new IllegalStateException("fixture problem");
                    }
                    return List.of(new Fact.Voucher(8, 41, "测试代金券", new BigDecimal("40"),
                            new BigDecimal("50"), null, false, null));
                }), new AgentTool("create_order", "forbidden", "{}", AgentTool.Access.WRITE, (owner, args) -> {
                    throw new AssertionError("write capability executed");
                }));
    }

    private static AssistantMessage call(String name, String args, int number) {
        return AssistantMessage.builder().content("").toolCalls(List.of(new ToolCall("call_" + number, "function", name, args))).build();
    }

    private static AgentContext context() {
        return new AgentContext(42, UUID.randomUUID(), UUID.randomUUID());
    }

    static Stream<Sample> samples() throws Exception {
        try (var file = AgentEvalTest.class.getResourceAsStream("/evals/localmind.json")) {
            return Stream.of(JSON.readValue(file, Sample[].class));
        }
    }

    record Sample(String id, String input, String expected, List<String> tools, List<JsonNode> arguments) {
        @Override public String toString() { return id; }
    }

    private static final class ScriptedModel implements ModelAdapter {
        final List<AssistantMessage> replies = new ArrayList<>();
        final List<List<Message>> transcripts = new ArrayList<>();

        @Override public boolean available() { return true; }

        @Override
        public Reply call(List<Message> messages, List<AgentTool> tools, boolean stream) {
            assertThat(tools).allMatch(tool -> tool.access() == AgentTool.Access.READ);
            transcripts.add(messages);
            return new Reply(replies.get(transcripts.size() - 1), null, null);
        }
    }

    private static final class TestMemory implements ConversationMemory {
        final List<Exchange> stored = new ArrayList<>();
        long lastUserId;

        @Override public Snapshot load(AgentContext context) { return new Snapshot("test", stored); }

        @Override
        public boolean append(AgentContext context, Snapshot snapshot, Exchange exchange) {
            lastUserId = context.userId();
            stored.add(exchange);
            return true;
        }
    }
}
