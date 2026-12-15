package com.hmdp.messaging.order;

import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Shop;
import com.hmdp.entity.Voucher;
import com.hmdp.messaging.ConfirmedPublisher;
import com.hmdp.messaging.ConfirmedPublisher.State;
import com.hmdp.messaging.ConfirmedPublisher.Publication;
import com.hmdp.messaging.RabbitTopology;
import com.hmdp.messaging.cache.CacheInvalidationEvent;
import com.hmdp.messaging.cache.CacheOutboxDispatcher;
import com.hmdp.service.IShopService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.service.IVoucherService;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import static com.hmdp.messaging.RabbitTopology.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@EnabledIfEnvironmentVariable(named = "LOCALMIND_RUN_INTEGRATION", matches = "true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "localmind.messaging.scheduler-enabled=false", "spring.rabbitmq.listener.simple.auto-startup=false"
})
class RabbitMessagingIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired StringRedisTemplate redis;
    @Autowired RabbitAdmin rabbitAdmin;
    @Autowired RabbitTemplate rabbit;
    @Autowired RabbitListenerEndpointRegistry listeners;
    @Autowired Jackson2JsonMessageConverter json;
    @Autowired ConfirmedPublisher publisher;
    @Autowired OrderReservationStore reservations;
    @Autowired OrderJournal journal;
    @Autowired OrderWorkflow workflow;
    @Autowired OrderOutbox orderOutbox;
    @Autowired OrderDeadRecovery deadOrders;
    @Autowired CacheOutboxDispatcher cacheOutbox;
    @Autowired IVoucherService vouchers;
    @Autowired IVoucherOrderService orders;
    @Autowired IShopService shops;
    @Autowired TransactionTemplate tx;
    @Autowired RedisIdWorker ids;
    @Autowired Clock clock;
    @MockitoSpyBean CacheClient cache;
    @Value("${spring.data.redis.host}") String redisHost;
    @Value("${spring.data.redis.port}") int redisPort;
    @Value("${localmind.messaging.order-consumers}") int orderConsumers;

    @BeforeEach
    void queues() {
        rabbitAdmin.initialize();
        for (String queue : List.of(ORDER_QUEUE, ORDER_DEAD_QUEUE, CACHE_QUEUE, CACHE_DEAD_QUEUE)) {
            rabbitAdmin.purgeQueue(queue, false);
        }
    }

    @AfterEach
    void stopListeners() {
        listeners.getListenerContainer("localmind-orders").stop();
        listeners.getListenerContainer("localmind-cache").stop();
    }

    @Test
    void acceptsOrdersChecksStockAndDuplicateAndProtectsStatus() {
        long voucher = voucher(1);
        OrderEvent event = accept(voucher, 900001);
        assertThat(status(event).state()).isEqualTo(OrderJournal.State.PROCESSING);
        assertThat(status(event).publishState()).isEqualTo("PENDING");
        assertThat(asUser(900002, () -> orders.orderStatus(event.orderId()))).isNull();
        assertThat(asUser(event.userId(), () -> orders.seckillVoucher(voucher)).getErrorMsg()).isEqualTo("不能重复下单");
        assertThat(asUser(900002, () -> orders.seckillVoucher(voucher)).getErrorMsg()).isEqualTo("库存不足");

        startOrders();
        orderOutbox.dispatch();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(status(event).state()).isEqualTo(OrderJournal.State.SUCCESS);
            assertThat(orderCount(voucher)).isEqualTo(1);
            assertThat(dbStock(voucher)).isZero();
        });
    }

    @Test
    void connectionRefusedRetainsReservationThenRealBrokerRecovers() throws Exception {
        long voucher = voucher(1);
        OrderEvent event = accept(voucher, 900003);
        int unused;
        try (ServerSocket probe = new ServerSocket(0)) {
            unused = probe.getLocalPort();
        }

        var offlineFactory = new CachingConnectionFactory("127.0.0.1", unused);
        offlineFactory.setConnectionTimeout(1000);
        offlineFactory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        offlineFactory.setPublisherReturns(true);
        try {
            RabbitTemplate offline = new RabbitTemplate(offlineFactory);
            offline.setMandatory(true);
            offline.setMessageConverter(json);
            new OrderOutbox(reservations, journal, new ConfirmedPublisher(offline, new OrderTiming(false)), 32).dispatch();
        } finally {
            offlineFactory.destroy();
        }

        assertThat(reservations.find(event.orderId()).publishState()).isEqualTo("NOT_SENT");
        assertThat(status(event).state()).isEqualTo(OrderJournal.State.PROCESSING);
        assertThat(redisStock(voucher)).isEqualTo("0");
        assertThat(dbStock(voucher)).isEqualTo(1);
        startOrders();
        await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> {
            orderOutbox.dispatch();
            assertThat(status(event).state()).isEqualTo(OrderJournal.State.SUCCESS);
        });
        assertThat(orderCount(voucher)).isEqualTo(1);
    }

    @Test
    void childProcessHaltsAfterRedisReservationBeforeAnyPublish() throws Exception {
        long voucher = voucher(1);
        OrderEvent event = new OrderEvent(ids.nextId("order"), 900004, voucher);
        halt(73, "reserve", redisHost, Integer.toString(redisPort), Long.toString(event.orderId()),
                Long.toString(event.userId()), Long.toString(voucher));
        assertThat(reservations.find(event.orderId()).publishState()).isEqualTo("PENDING");
        assertThat(queueSize(ORDER_QUEUE)).isZero();
        assertThat(redisStock(voucher)).isEqualTo("0");
        startOrders();
        orderOutbox.dispatch();
        awaitSuccess(event);
    }

    @Test
    void confirmsUnroutableAndKeepsTheOrderPending() {
        long voucher = voucher(1);
        OrderEvent event = accept(voucher, 900005);
        State result = publisher.send(ORDER_EXCHANGE, "order.unbound.integration",
                "order:" + event.orderId(), event);
        assertThat(result).isEqualTo(State.UNROUTABLE);
        assertThat(queueSize(ORDER_QUEUE)).isZero();
        assertThat(status(event).state()).isEqualTo(OrderJournal.State.PROCESSING);
        assertThat(redisStock(voucher)).isEqualTo("0");

        startOrders();
        orderOutbox.dispatch();
        awaitSuccess(event);
    }

    @Test
    void correlatedBatchConfirmsRoutedAndUnroutableMessagesOnTheSameChannel() {
        long voucher = voucher(2);
        OrderEvent first = accept(voucher, 900010);
        OrderEvent second = accept(voucher, 900011);
        assertThat(publisher.sendBatch(ORDER_EXCHANGE, List.of(
                new Publication(ORDER_KEY, "order:" + first.orderId(), first),
                new Publication("order.unbound.batch", "order:" + second.orderId(), second),
                new Publication(ORDER_KEY, "order:" + second.orderId(), second))))
                .containsExactly(State.CONFIRMED, State.UNROUTABLE, State.CONFIRMED);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(queueSize(ORDER_QUEUE)).isEqualTo(2));
        startOrders();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(rabbitAdmin.getQueueInfo(ORDER_QUEUE).getConsumerCount()).isEqualTo(orderConsumers));
        awaitSuccess(first);
        awaitSuccess(second);
        assertThat(orderCount(voucher)).isEqualTo(2);
        assertThat(dbStock(voucher)).isZero();
    }

    @Test
    void expiredBatchLeaseAndTimeoutCannotReverseAReservationOrACommittedOrder() {
        long voucher = voucher(1);
        OrderEvent event = accept(voucher, 900012);
        var expired = reservations.claim(event.orderId());
        assertThat(expired).isNotNull();
        var later = new OrderReservationStore(redis, Clock.offset(clock, Duration.ofSeconds(21)));
        var renewed = later.claim(event.orderId());
        assertThat(renewed).isNotNull();
        assertThat(renewed.lease()).isNotEqualTo(expired.lease());

        reservations.published(expired, State.CONFIRMED);
        assertThat(reservations.find(event.orderId()).publishState()).isEqualTo("SENDING");
        later.published(renewed, State.CONFIRM_TIMEOUT);
        assertThat(status(event).state()).isEqualTo(OrderJournal.State.PROCESSING);
        assertThat(redisStock(voucher)).isEqualTo("0");

        assertThat(workflow.process(event, false).state()).isEqualTo(OrderJournal.State.SUCCESS);
        later.published(renewed, State.UNROUTABLE);
        assertThat(reservations.find(event.orderId()).state()).isEqualTo("SUCCESS");
        assertThat(redisStock(voucher)).isEqualTo("0");
        assertThat(orderCount(voucher)).isEqualTo(1);
    }

    @Test
    void duplicatePublishCreatesOnlyOneOrder() {
        long voucher = voucher(3);
        OrderEvent event = accept(voucher, 900006);
        publish(event);
        publish(event);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(queueSize(ORDER_QUEUE)).isEqualTo(2));
        startOrders();
        awaitSuccess(event);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(queueSize(ORDER_QUEUE)).isZero());
        assertThat(orderCount(voucher)).isEqualTo(1);
        assertThat(dbStock(voucher)).isEqualTo(2);
        assertThat(redisStock(voucher)).isEqualTo("2");
    }

    @Test
    void consumerProcessHaltsAfterTransactionAndBrokerRedeliversWithoutSecondDeduction() throws Exception {
        long voucher = voucher(2);
        OrderEvent event = accept(voucher, 900007);
        publish(event);
        halt(74, "consume");
        assertThat(orderCount(voucher)).isEqualTo(1);
        assertThat(status(event).state()).isEqualTo(OrderJournal.State.SUCCESS);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(queueSize(ORDER_QUEUE)).isEqualTo(1));

        Boolean redelivered = rabbit.execute(channel -> {
            var message = channel.basicGet(ORDER_QUEUE, false);
            if (message == null) {
                return false;
            }
            channel.basicNack(message.getEnvelope().getDeliveryTag(), false, true);
            return message.getEnvelope().isRedeliver();
        });
        assertThat(redelivered).isTrue();
        startOrders();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(queueSize(ORDER_QUEUE)).isZero());
        assertThat(dbStock(voucher)).isEqualTo(1);
        assertThat(orderCount(voucher)).isEqualTo(1);
    }

    @Test
    void stockMissRollsBackTentativeOrderAndFencesRedelivery() {
        long voucher = voucher(1);
        OrderEvent event = accept(voucher, 900081);
        db.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=?", voucher);

        startOrders();
        orderOutbox.dispatch();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(status(event).state()).isEqualTo(OrderJournal.State.FAILED);
            assertThat(status(event).reason()).isEqualTo("DATABASE_STOCK_UNAVAILABLE");
            assertThat(redisStock(voucher)).isEqualTo("1");
        });
        assertThat(orderCount(voucher)).isZero();
        assertThat(dbStock(voucher)).isZero();
        assertThat(queueSize(ORDER_DEAD_QUEUE)).isZero();

        db.update("UPDATE tb_seckill_voucher SET stock=1 WHERE voucher_id=?", voucher);
        assertThat(workflow.process(event, false).state()).isEqualTo(OrderJournal.State.FAILED);
        assertThat(redisStock(voucher)).isEqualTo("1");
        assertThat(orderCount(voucher)).isZero();
        assertThat(dbStock(voucher)).isEqualTo(1);

        OrderEvent replacement = accept(voucher, event.userId());
        orderOutbox.dispatch();
        awaitSuccess(replacement);
        assertThat(orderCount(voucher)).isEqualTo(1);
        assertThat(dbStock(voucher)).isZero();
        assertThat(redisStock(voucher)).isEqualTo("0");
    }

    @Test
    void transactionFailureGoesToDlxThenRefundsExactlyOnceAndFencesLateMessage() {
        long voucher = voucher(2);
        OrderEvent event = accept(voucher, 900008);
        // Fail the final stock write after the tentative order and journal decision.
        db.execute("ALTER TABLE tb_seckill_voucher ADD CONSTRAINT chk_rabbit_test_decrement CHECK (voucher_id <> "
                + voucher + " OR stock = 2)");
        try {
            startOrders();
            orderOutbox.dispatch();
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(queueSize(ORDER_DEAD_QUEUE)).isEqualTo(1));
            assertThat(orderCount(voucher)).isZero();
            assertThat(dbStock(voucher)).isEqualTo(2);
            assertThat(redisStock(voucher)).isEqualTo("1");
            assertThat(journal.find(event.orderId())).isNull();
            assertThat(status(event).state()).isEqualTo(OrderJournal.State.PROCESSING);

            deadOrders.recover();
            assertThat(status(event).state()).isEqualTo(OrderJournal.State.FAILED);
            assertThat(status(event).reason()).isEqualTo("CONSUME_RETRIES_EXHAUSTED");
            assertThat(redisStock(voucher)).isEqualTo("2");
        } finally {
            db.execute("ALTER TABLE tb_seckill_voucher DROP CHECK chk_rabbit_test_decrement");
        }

        OrderEvent next = accept(voucher, event.userId());
        assertThat(workflow.process(event, true).state()).isEqualTo(OrderJournal.State.FAILED);
        assertThat(workflow.process(event, false).state()).isEqualTo(OrderJournal.State.FAILED);
        assertThat(redisStock(voucher)).isEqualTo("1");
        orderOutbox.dispatch();
        awaitSuccess(next);
        assertThat(orderCount(voucher)).isEqualTo(1);
        assertThat(dbStock(voucher)).isEqualTo(1);
    }

    @Test
    void concurrentSuccessAndDeadLetterDecisionAreMutuallyExclusive() throws Exception {
        long voucher = voucher(1);
        OrderEvent event = accept(voucher, 900009);
        var live = CompletableFuture.supplyAsync(() -> workflow.process(event, false));
        var dead = CompletableFuture.supplyAsync(() -> workflow.process(event, true));
        var first = live.get(15, TimeUnit.SECONDS);
        var second = dead.get(15, TimeUnit.SECONDS);
        assertThat(first.state()).isEqualTo(second.state());
        boolean success = first.state() == OrderJournal.State.SUCCESS;
        assertThat(orderCount(voucher)).isEqualTo(success ? 1 : 0);
        assertThat(dbStock(voucher)).isEqualTo(success ? 0 : 1);
        assertThat(redisStock(voucher)).isEqualTo(success ? "0" : "1");
    }

    @Test
    void cacheOutboxRollsBackWithShopAndRetriesTransientDelete() {
        long shop = 2;
        long existing = latestCacheId(shop);
        String name = shops.getById(shop).getName();
        tx.executeWithoutResult(status -> {
            assertThat(shops.update(new Shop().setId(shop).setName("rollback-cache-test")).getSuccess()).isTrue();
            status.setRollbackOnly();
        });
        assertThat(latestCacheId(shop)).isEqualTo(existing);
        assertThat(shops.getById(shop).getName()).isEqualTo(name);

        String key = "cache:shop:" + shop;
        redis.opsForValue().set(key, "stale");
        doThrow(new RedisConnectionFailureException("fixture Redis unavailable"))
                .doCallRealMethod().when(cache).invalidateShop(shop);
        assertThat(shops.update(new Shop().setId(shop).setName(name)).getSuccess()).isTrue();
        long id = latestCacheId(shop);
        assertThat(id).isGreaterThan(existing);
        assertThat(redis.opsForValue().get(key)).isEqualTo("stale");
        listeners.getListenerContainer("localmind-cache").start();
        cacheOutbox.dispatch();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(cacheState(id)).isEqualTo("DELETED");
            assertThat(redis.hasKey(key)).isFalse();
        });
        verify(cache, times(2)).invalidateShop(shop);
        assertThat(queueSize(CACHE_DEAD_QUEUE)).isZero();
    }

    @Test
    void repeatedCacheFailureRetainsDeadLetterAndCanReplayWithNewGeneration() {
        long shop = 3;
        String key = "cache:shop:" + shop;
        redis.opsForValue().set(key, "stale");
        doThrow(new RedisConnectionFailureException("fixture Redis unavailable")).when(cache).invalidateShop(shop);
        assertThat(shops.update(new Shop().setId(shop).setName(shops.getById(shop).getName())).getSuccess()).isTrue();
        long id = latestCacheId(shop);
        listeners.getListenerContainer("localmind-cache").start();
        cacheOutbox.dispatch();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(queueSize(CACHE_DEAD_QUEUE)).isEqualTo(1);
            assertThat(cacheState(id)).isEqualTo("DEAD");
        });
        assertThat(redis.opsForValue().get(key)).isEqualTo("stale");
        verify(cache, times(3)).invalidateShop(shop);

        doCallRealMethod().when(cache).invalidateShop(shop);
        assertThat(db.update("""
                UPDATE tb_cache_invalidation_outbox
                SET generation=generation+1, consume_state='PENDING', publish_state='PENDING',
                    lease_token=NULL, next_attempt_at=CURRENT_TIMESTAMP(3), failure_code=NULL
                WHERE id=? AND generation=1 AND consume_state='DEAD'
                """, id)).isEqualTo(1);
        assertThat(publisher.send(CACHE_EXCHANGE, CACHE_KEY, "cache:" + id + ":1",
                new CacheInvalidationEvent(id, shop, 1))).isEqualTo(State.CONFIRMED);
        cacheOutbox.dispatch();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(cacheState(id)).isEqualTo("DELETED");
            assertThat(redis.hasKey(key)).isFalse();
        });
        assertThat(queueSize(CACHE_DEAD_QUEUE)).isEqualTo(1);
    }

    private long voucher(int inventory) {
        LocalDateTime now = LocalDateTime.now(clock);
        Voucher voucher = new Voucher().setShopId(1L).setTitle("RabbitMQ integration").setPayValue(100L)
                .setActualValue(200L).setType(1).setStatus(1).setStock(inventory)
                .setBeginTime(now.minusMinutes(1)).setEndTime(now.plusMinutes(5));
        vouchers.addSeckillVoucher(voucher);
        return voucher.getId();
    }

    private OrderEvent accept(long voucher, long userId) {
        var accepted = asUser(userId, () -> orders.seckillVoucher(voucher));
        assertThat(accepted.getSuccess()).isTrue();
        return new OrderEvent((Long) accepted.getData(), userId, voucher);
    }

    private void publish(OrderEvent event) {
        assertThat(publisher.send(ORDER_EXCHANGE, ORDER_KEY, "order:" + event.orderId(), event)).isEqualTo(State.CONFIRMED);
    }

    private OrderStatus status(OrderEvent event) {
        return asUser(event.userId(), () -> orders.orderStatus(event.orderId()));
    }

    private void startOrders() {
        listeners.getListenerContainer("localmind-orders").start();
    }

    private void awaitSuccess(OrderEvent event) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(status(event).state()).isEqualTo(OrderJournal.State.SUCCESS);
            assertThat(reservations.find(event.orderId()).state()).isEqualTo("SUCCESS");
        });
    }

    private int queueSize(String queue) { return rabbitAdmin.getQueueInfo(queue).getMessageCount(); }
    private long orderCount(long voucher) { return db.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, voucher); }
    private int dbStock(long voucher) { return db.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, voucher); }
    private String redisStock(long voucher) { return redis.opsForValue().get("seckill:stock:" + voucher); }
    private long latestCacheId(long shop) { return db.queryForObject("SELECT COALESCE(MAX(id),0) FROM tb_cache_invalidation_outbox WHERE shop_id=?", Long.class, shop); }
    private String cacheState(long id) { return db.queryForObject("SELECT consume_state FROM tb_cache_invalidation_outbox WHERE id=?", String.class, id); }

    private static <T> T asUser(long id, Supplier<T> request) {
        UserDTO user = new UserDTO();
        user.setId(id);
        UserHolder.saveUser(user);
        try {
            return request.get();
        } finally {
            UserHolder.removeUser();
        }
    }

    private static void halt(int exitCode, String... arguments) throws IOException, InterruptedException {
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> command = new ArrayList<>(List.of(java, "-cp", classPath, CrashFixture.class.getName()));
        command.addAll(List.of(arguments));
        Process child = new ProcessBuilder(command).inheritIO().start();
        try {
            assertThat(child.waitFor(45, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isEqualTo(exitCode);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }
}
