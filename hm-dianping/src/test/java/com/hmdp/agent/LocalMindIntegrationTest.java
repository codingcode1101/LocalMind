package com.hmdp.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdp.agent.memory.ConversationMemory;
import com.hmdp.agent.runtime.AgentContext;
import com.hmdp.entity.Voucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.service.IVoucherService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "LOCALMIND_RUN_INTEGRATION", matches = "true")
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.ai.model.chat=openai", "spring.ai.openai.api-key=integration-placeholder",
        "spring.ai.openai.chat.options.model=local-wire-fixture",
        "localmind.messaging.scheduler-enabled=true"
})
class LocalMindIntegrationTest {
    private static final ObjectMapper WIRE = new ObjectMapper();
    private static final Queue<JsonNode> REPLIES = new ConcurrentLinkedQueue<>();
    private static final Queue<JsonNode> REQUESTS = new ConcurrentLinkedQueue<>();
    private static HttpServer modelServer;

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired StringRedisTemplate redis;
    @Autowired ConversationMemory memory;
    @Autowired IVoucherService vouchers;
    @Autowired ISeckillVoucherService stock;
    @Autowired IVoucherOrderService orders;
    @Autowired Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @DynamicPropertySource
    static void configureModel(DynamicPropertyRegistry registry) throws IOException {
        modelServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        modelServer.createContext("/v1/chat/completions", LocalMindIntegrationTest::modelReply);
        modelServer.start();
        registry.add("spring.ai.openai.base-url", () -> "http://127.0.0.1:" + modelServer.getAddress().getPort());
    }

    @AfterAll
    static void stopModel() {
        if (modelServer != null) {
            modelServer.stop(0);
        }
    }

    @Test
    void springAiQueriesMysqlAndStreamsGroundedResult() throws Exception {
        REQUESTS.clear();
        REPLIES.add(toolMessage(new Tool("call_search", "search_shops", "{\"keyword\":\"寿司\",\"maxPrice\":100}")));
        REPLIES.add(finalMessage(8));
        String token = login();
        HttpResponse<String> first = post("/agent/chat", "{\"message\":\"帮我找一家人均100元以内的日料店\"}", token);
        assertThat(first.statusCode()).isEqualTo(200);
        JsonNode data = json.readTree(first.body());
        assertThat(data.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(data.path("text").asText()).contains("浅草屋寿司", "¥88", "4.6/5");
        assertThat(data.path("inputTokens").asLong()).isEqualTo(22);
        assertThat(data.path("outputTokens").asLong()).isEqualTo(14);
        assertThat(data.path("evidence").get(0).path("kind").asText()).isEqualTo("shop");
        String session = data.path("sessionId").asText();

        REPLIES.add(toolMessage(new Tool("call_detail", "get_shop_detail", "{\"shopId\":1}"),
                new Tool("call_reviews", "get_shop_reviews", "{\"shopId\":1}"),
                new Tool("call_vouchers", "get_available_vouchers", "{\"shopId\":1}")));
        REPLIES.add(finalMessage(1));
        HttpResponse<String> sse = post("/agent/stream",
                "{\"message\":\"另外看看 1 号店的评价和优惠券\",\"sessionId\":\"" + session + "\"}", token);
        assertThat(sse.statusCode()).isEqualTo(200);
        assertThat(sse.headers().firstValue("Content-Type")).hasValueSatisfying(value -> assertThat(value).startsWith("text/event-stream"));
        assertThat(sse.body()).contains("event:start", "event:tool_started", "event:tool_finished", "event:text",
                "event:done", "103茶餐厅", "50元代金券", "探店笔记");
        assertThat(REPLIES).isEmpty();
        List<JsonNode> sent = new ArrayList<>(REQUESTS);
        assertThat(sent).hasSize(4);
        assertThat(sent.get(0).path("tools").size()).isEqualTo(4);
        assertThat(sent.get(2).path("messages").toString()).contains("帮我找一家人均100元以内的日料店", "浅草屋寿司");
        assertThat(sent.get(3).path("messages").toString()).contains("call_detail", "call_reviews", "call_vouchers");
        assertThat(sent.get(2).path("stream").asBoolean()).isTrue();
    }

    @Test
    void authValidationAndRedisCompareAndSet() throws Exception {
        assertThat(post("/agent/chat", "{\"message\":\"推荐\"}", null).statusCode()).isEqualTo(401);
        String token = login();
        assertThat(post("/agent/chat", "{\"message\":\"推荐\",\"userId\":42}", token).statusCode()).isEqualTo(400);
        long userId = json.readTree(get("/user/me", token).body()).path("data").path("id").asLong();
        var owner = new AgentContext(userId, UUID.randomUUID(), UUID.randomUUID());
        var other = new AgentContext(userId + 10_000, owner.sessionId(), UUID.randomUUID());
        var a = memory.load(owner);
        var b = memory.load(owner);
        assertThat(memory.append(owner, a, new ConversationMemory.Exchange("同一会话 A", "第一条"))).isTrue();
        assertThat(memory.append(owner, b, new ConversationMemory.Exchange("同一会话 B", "迟到一条"))).isFalse();
        assertThat(memory.load(owner).exchanges()).hasSize(1);
        assertThat(memory.load(other).exchanges()).isEmpty();
        assertThat(redis.getExpire("localmind:conversation:" + userId + ":" + owner.sessionId(), TimeUnit.SECONDS))
                .isBetween(1700L, 1800L);
    }

    @Test
    void shopCacheColdReadAndOrderCommit() throws Exception {
        redis.delete(List.of("cache:shop:1", "cache:shop:99999999"));
        assertThat(json.readTree(get("/shop/1", null).body()).path("data").path("name").asText()).contains("103");
        assertThat(redis.opsForValue().get("cache:shop:1")).contains("103茶餐厅");
        assertThat(get("/shop/99999999", null).statusCode()).isEqualTo(200);
        assertThat(redis.opsForValue().get("cache:shop:99999999")).isEmpty();
        String token = login();
        LocalDateTime now = LocalDateTime.now(clock);
        var voucher = new Voucher().setShopId(1L).setTitle("隔离验证券").setPayValue(100L).setActualValue(200L)
                .setType(1).setStatus(1).setStock(2).setBeginTime(now.minusMinutes(1)).setEndTime(now.plusMinutes(2));
        vouchers.addSeckillVoucher(voucher);

        JsonNode accepted = json.readTree(post("/voucher-order/seckill/" + voucher.getId(), "{}", token).body());
        assertThat(accepted.path("success").asBoolean()).isTrue();
        long orderId = accepted.path("data").asLong();
        assertThat(orderId).isPositive();
        await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> {
            VoucherOrder order = orders.getById(orderId);
            assertThat(order).isNotNull();
            assertThat(order.getVoucherId()).isEqualTo(voucher.getId());
            assertThat(stock.getById(voucher.getId()).getStock()).isEqualTo(1);
        });

        JsonNode duplicate = json.readTree(post("/voucher-order/seckill/" + voucher.getId(), "{}", token).body());
        assertThat(duplicate.path("success").asBoolean()).isFalse();
        assertThat(duplicate.path("errorMsg").asText()).isEqualTo("不能重复下单");
        assertThat(redis.opsForValue().get("seckill:stock:" + voucher.getId())).isEqualTo("1");
    }

    private String login() throws Exception {
        String phone = "13900001921";
        assertThat(post("/user/code?phone=" + phone, "{}", null).statusCode()).isEqualTo(200);
        String code = redis.opsForValue().get("login:code:" + phone);
        assertThat(code).hasSize(6);
        JsonNode result = json.readTree(post("/user/login", "{\"phone\":\"" + phone + "\",\"code\":\"" + code + "\"}", null).body());
        assertThat(result.path("success").asBoolean()).isTrue();
        return result.path("data").asText();
    }

    private HttpResponse<String> post(String path, String body, String token) throws Exception {
        return http.send(builder(path, token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        return http.send(builder(path, token).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpRequest.Builder builder(String path, String token) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(35));
        return token == null ? builder : builder.header("Authorization", token);
    }

    private record Tool(String id, String name, String arguments) {}

    private static JsonNode toolMessage(Tool... tools) {
        ObjectNode message = WIRE.createObjectNode().put("role", "assistant").putNull("content");
        var calls = message.putArray("tool_calls");
        for (Tool tool : tools) {
            var call = calls.addObject().put("type", "function").put("id", tool.id());
            call.putObject("function").put("name", tool.name()).put("arguments", tool.arguments());
        }
        return message;
    }

    private static JsonNode finalMessage(long shopId) {
        return WIRE.createObjectNode().put("role", "assistant")
                .put("content", "{\"shopIds\":[" + shopId + "],\"quotes\":[]}");
    }

    private static void modelReply(HttpExchange http) throws IOException {
        try (http) {
            JsonNode request = WIRE.readTree(http.getRequestBody());
            REQUESTS.add(request);
            JsonNode message = REPLIES.poll();
            if (message == null) {
                http.sendResponseHeaders(500, -1);
                return;
            }
            boolean stream = request.path("stream").asBoolean();
            boolean tools = message.has("tool_calls");
            String finish = tools ? "tool_calls" : "stop";
            ObjectNode payload = WIRE.createObjectNode().put("id", "fixture-response")
                    .put("object", stream ? "chat.completion.chunk" : "chat.completion")
                    .put("created", 1760000000L).put("model", "local-wire-fixture");
            ObjectNode choice = payload.putArray("choices").addObject().put("index", 0).put("finish_reason", finish);
            JsonNode delta = message.deepCopy();
            if (stream && tools) {
                for (int i = 0; i < delta.path("tool_calls").size(); i++) {
                    ((ObjectNode) delta.path("tool_calls").get(i)).put("index", i);
                }
            }
            choice.set(stream ? "delta" : "message", delta);
            payload.putObject("usage").put("prompt_tokens", 11).put("completion_tokens", 7).put("total_tokens", 18);
            String body = stream ? "data: " + payload + "\n\ndata: [DONE]\n\n" : payload.toString();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            http.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            http.sendResponseHeaders(200, bytes.length);
            http.getResponseBody().write(bytes);
        }
    }
}
