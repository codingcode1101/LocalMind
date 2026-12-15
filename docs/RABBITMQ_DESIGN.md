# RabbitMQ 消息可靠性设计

LocalMind 继续使用 Spring Boot 3.5.15、Java 17、MySQL、Redis 和单体业务结构。引入 `spring-boot-starter-amqp`，由 Boot BOM 管理对应的 Spring AMQP 3.2.11。Docker Compose 提供持久化的 RabbitMQ 4.2 本地实例，验证版本为 4.2.9。业务队列使用 quorum，开发环境只有一个 broker 节点。

## 拓扑与边界

| Direct Exchange | Routing Key | Queue | 消费职责 |
| --- | --- | --- | --- |
| `localmind.order.exchange` | `order.seckill` | `localmind.order.seckill.queue` | 订单事务及 Redis 状态收尾 |
| `localmind.cache.exchange` | `cache.invalidate` | `localmind.cache.invalidate.queue` | 删除商铺 Redis 缓存 |
| `localmind.dlx.exchange` | `order.dead` | `localmind.order.dead.queue` | 定时核对 MySQL 状态并补偿订单 |
| `localmind.dlx.exchange` | `cache.dead` | `localmind.cache.dead.queue` | 保留失败消息，供排查及按代次重放 |

Exchange、Queue 均持久化，`RabbitTemplate` 发送持久化 JSON。业务队列配置死信路由和 broker 重投上限，启用 quorum 的至少一次死信转发。订单和缓存监听器使用 `@RabbitListener` 与手动 ACK。Agent 仍走现有同步与 SSE 链路。 [Spring Boot AMQP](https://docs.spring.io/spring-boot/3.5/reference/messaging/amqp.html) · [RabbitMQ quorum 死信语义](https://www.rabbitmq.com/docs/4.2/quorum-queues)

## 秒杀时序

```mermaid
sequenceDiagram
    participant U as 客户端
    participant A as 秒杀入口
    participant R as Redis
    participant P as 投递任务
    participant B as RabbitMQ
    participant C as 订单消费者
    participant M as MySQL
    U->>A: POST /voucher-order/seckill/{voucherId}
    A->>M: 校验活动窗口
    A->>R: Lua 预扣、标记买家、写事件及待投递索引
    A-->>U: 返回 orderId
    P->>R: 领取到期事件并写带版本的租约
    P->>B: RabbitTemplate 持久化 JSON + Mandatory
    B-->>P: Return / Confirm
    B->>C: 订单事件
    C->>M: 锁任务行、判重、暂写订单及成功裁决、最后条件扣库存
    M-->>C: 提交事务
    C->>R: 原子结束预扣记录
    C->>B: ACK
    U->>A: GET /voucher-order/{orderId}/status
    A-->>U: PROCESSING / SUCCESS / FAILED
```

- Lua 在 Redis 同时创建单条订单预扣 Hash 和 `localmind:order:outbox:due` 索引。下单线程不访问 broker。进程在返回前或首次发送前退出时，订单事件仍可由其他进程领取。Redis AOF 恢复是此保证的前提之一。
- 投递任务在 Redis 原子领取到期项，生成独立的投递租约。进程中断后 20 秒可被重新领取。只有持有对应租约才可回写 Confirm 结果；发布失败按指数间隔复查，最大间隔 64 秒。已确认且两分钟后仍无终态时先查 MySQL，再按同一订单 ID 重新投递。业务终态会移除待办。
- 状态查询仅返回当前登录用户可见的订单。Redis 负责展示尚未完成的受理状态，MySQL 任务表是成功或失败的裁决来源，旧版本已落库订单也能查询。创建接口继续返回原订单 ID，查询接口的 `data.orderId` 为字符串，便于客户端保存精确的 64 位 ID。

## 发布与消费

| 结果 | 含义 | 行为 |
| --- | --- | --- |
| `PENDING` / `SENDING` | 待发 / 已领取 | 等待任务或租约过期 |
| `NOT_SENT` | 连接建立失败 | 保留待办并退避 |
| `CONFIRM_TIMEOUT` | 截止时间未看到 Confirm | 保留事件 ID 并补发，消费者判重 |
| `UNROUTABLE` | Mandatory 触发 Return | 保留待办，检查绑定与 Routing Key |
| `BROKER_NACK` / `SEND_UNKNOWN` | 收到否认 / 发送结果不明 | 保留待办并退避 |
| `CONFIRMED` | 收到 ACK 且没有 Return | 等待消费；此确认不代表业务事务已提交 |

每次发送有独立的 CorrelationData，消息 ID 跨重试保持稳定。启用 Confirm 与 Return 时，Spring 在 Confirm Future 完成前填入 Return，因此 ACK 也要检查 Return。约两秒的 Confirm 等待超时不会触发库存回补。 [Spring AMQP Confirm 和 Return](https://docs.spring.io/spring-amqp/reference/amqp/template.html)

消费每次投递最多执行三次业务尝试，短暂退避后失败则 Reject 并进入 DLQ。Quorum 的投递限制约束连接反复退出导致的重新投递。手动 ACK 在业务方法返回之后执行，MySQL 事务在 `TransactionTemplate` 返回时已经提交。日志按事件 ID、队列、尝试和结果记录发布状态、事务异常、消费异常和重复消费。

## 订单幂等与回补

`tb_seckill_order_task` 以订单 ID 为主键。正常消费与死信处理通过同一行锁串行化裁决。成功路径在同一 MySQL 事务内锁定任务及判重，创建保存点，然后暂写业务订单与成功裁决，最后执行带 `stock > 0` 的库存 UPDATE 并提交。库存不足时回滚到保存点，保持任务行锁，提交失败裁决。写入异常则回滚整个事务并进入原有重试。业务订单以订单 ID 为主键，`(user_id, voucher_id)` 联合唯一索引挡住同用户重复建单。 [锁持有区间对照](BENCHMARK.md#023-热库存锁持有区间复测)

死信任务定时读取 `localmind.order.dead.queue`。它先在 MySQL 锁内检查任务和订单行；已成功只补齐 Redis，未成功才能提交 FAILED。提交失败裁决后，由 Lua 校验订单、买家、对应的预扣所有权和当前状态，原子增加一次库存、解除该笔去重占位并写终态。再次处理同一事件只会看到终态。迟到的原消息先读到 MySQL 的 FAILED，无法再建单。Redis 无法完成收尾时保留待办或重排死信；无法匹配原预扣凭据时记录异常，交由对账处理。失败原因长期留在 MySQL 任务表，已成功核对的订单死信会被 ACK。

这套流程在至少一次消息交付下实现业务幂等。Redis AOF、RabbitMQ 和 MySQL 仍属不同持久域，需要对账覆盖 Redis 数据回退、磁盘故障及库存键被人工改动的情况。

## 商铺缓存 Outbox

`ShopServiceImpl.update` 在更新商铺的同一事务内写入 `tb_cache_invalidation_outbox`。后台任务用条件更新领取记录，根据 Confirm 和 Return 更新 `publish_state`。消费者按事件 ID、商铺 ID 与代次校验，事务锁住 Outbox 行，删除 `cache:shop:{id}` 并记录 `DELETED`。若进程在删键后、提交状态前退出，重做 DEL 仍然安全。

三次失败后记录 `DEAD` 并 Reject，消息留在缓存死信队列。修复故障后核对消息 JSON 和表行，以新的代次重新投递。旧投递在消费者处按代次过期。以下 SQL 中的 ID 和代次须替换为已核对的值，重放成功后可按运维流程处理历史死信。避免批量清空队列。

```sql
SELECT id, shop_id, generation, publish_state, consume_state, publish_attempts, failure_code
FROM tb_cache_invalidation_outbox
WHERE id = 123;

UPDATE tb_cache_invalidation_outbox
SET generation = generation + 1,
    publish_state = 'PENDING',
    consume_state = 'PENDING',
    lease_token = NULL,
    next_attempt_at = CURRENT_TIMESTAMP(3),
    failure_code = NULL
WHERE id = 123 AND generation = 1 AND consume_state = 'DEAD';
```

数据库提交到缓存删除有延迟。并发回源也可能短暂重新写入旧值，仍需通过已有缓存期限与恢复任务收敛。缓存最终一致性的上界受 broker、Redis 可用性和死信处理时间影响。

## 升级与选型

Redis Stream 将库存校验和入队放在同一实例，部署简单。RabbitMQ 带来独立持久化队列、路由、Confirm、Return 与 DLX，也引入 Redis 到 broker 的投递间隙，借助 Redis 待投递事件弥补。现有 Redis 库和 MySQL 数据保留。

升级已有库时先暂停旧版秒杀入口并由旧消费者处理 `stream.orders`。核对 `XINFO GROUPS stream.orders` 的 lag 及 `XPENDING stream.orders g1` 的待办数，确认两者为零，再停旧版。执行 [加表迁移](../hm-dianping/src/main/resources/db/rabbitmq.sql)，确认 `tb_voucher_order` 已有联合唯一索引，再启动并验证新版本。上一版 LocalMind 已有该索引；更早的表需先排查历史重复记录，再做单独的索引迁移。新 Compose 数据卷会自动初始化。已有 MySQL 数据卷不会重跑初始化 SQL，可先启动原 MySQL 数据卷对应的 Compose 服务，再导入加表脚本。以下命令在已设置数据库与 RabbitMQ 本地账号环境变量的 PowerShell 中运行。

```powershell
docker compose up -d db
Get-Content -LiteralPath hm-dianping/src/main/resources/db/rabbitmq.sql -Raw -Encoding UTF8 |
  docker compose exec -T db sh -c 'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql -u "$MYSQL_USER" "$MYSQL_DATABASE"'
docker compose up -d --wait
```

核验索引可执行 `SHOW INDEX FROM tb_voucher_order`。若无覆盖 `(user_id, voucher_id)` 的唯一索引，先查 `GROUP BY user_id, voucher_id HAVING COUNT(*) > 1`，处理历史冲突后再执行 `ALTER TABLE tb_voucher_order ADD UNIQUE KEY uk_order_user_voucher (user_id, voucher_id)`。

## 源码与面试

- [RabbitTopology](../hm-dianping/src/main/java/com/hmdp/messaging/RabbitTopology.java) 与 [ConfirmedPublisher](../hm-dianping/src/main/java/com/hmdp/messaging/ConfirmedPublisher.java) 展示声明拓扑、确认与退回。
- [seckill.lua](../hm-dianping/src/main/resources/seckill.lua)、[OrderOutbox](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderOutbox.java)、[OrderWorkflow](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderWorkflow.java) 和 [order-settle.lua](../hm-dianping/src/main/resources/order-settle.lua) 串起预扣、投递、消费与库存收尾。
- [CacheInvalidationOutbox](../hm-dianping/src/main/java/com/hmdp/messaging/cache/CacheInvalidationOutbox.java) 与 [CacheRabbitListener](../hm-dianping/src/main/java/com/hmdp/messaging/cache/CacheRabbitListener.java) 实现事务消息表与幂等删除。

**收到 Publisher ACK，为什么还要检查 Return？**  
交换机可能收到消息，却没有为 Routing Key 找到队列。Mandatory 的 Return 表示路由失败，Confirm 表示发布阶段的处理结果。两者需要分别记录。

**如果 Java 在 Lua 成功后崩溃呢？**  
事件和待投递索引与库存预扣一起持久在 Redis。后台任务可扫描并领取；若上一进程已经发布但来不及保存 Confirm，同一订单 ID 会被重投，MySQL 任务状态和唯一键限制业务效果。

**失败补偿和迟到消息如何协调？**  
两者竞争同一 MySQL 裁决行的锁。终态先提交，Redis 回补再依据原预扣状态和所有权执行。迟到的订单消费沿用已有裁决。

**数据库已提交却未 ACK 会怎样？**  
broker 可重新投递。消费者发现原订单存在或任务已 SUCCESS，重复执行业务收尾并 ACK，数据库库存不会再次扣减。

**缓存删除为何用 MySQL Outbox，不能在 Service 更新后直接发 MQ 吗？**  
事务内插入 Outbox 能保证店铺更新成功时留下待发送记录。直接发 MQ 需要面对数据库回滚后消息已经发出，以及事务提交后 Java 崩溃造成缓存事件缺失。Outbox 处理这些发布间隙，读缓存仍存在最终一致性窗口。

## 验证记录

隔离环境运行 MySQL 8.4、Redis 7.4 和 RabbitMQ 4.2.9。2026-12-14 执行 `LOCALMIND_RUN_INTEGRATION=true` 下的 Maven `clean package`，26 项通过、6 项上游手工实验按配置跳过。RabbitMQ 新增 10 项集成测试和 1 项确认超时测试。用打包应用另做一次真实容器停机验证，停止 RabbitMQ 后订单保持 `PROCESSING / NOT_SENT`，重启后自动变为 `SUCCESS`，MySQL 剩余库存为 0 且只有 1 条订单。后续的同环境 JMeter 性能对照见 [秒杀性能记录](BENCHMARK.md)。

[测试明细 CSV](results/rabbitmq-build-tests.csv) · [评测记录](EVALUATION.md#rabbitmq-02-版)

## 0.2.1 Outbox 投递优化

订单任务默认每次执行完成后等待 100 ms，每批最多 32 条，分别可用 `LOCALMIND_ORDER_OUTBOX_POLL_MS` 和 `LOCALMIND_ORDER_OUTBOX_BATCH_SIZE` 配置，批量范围为 1–64。批内在同一个 RabbitTemplate 作用域通道提交多条消息，再收集每条消息独立的 Confirm、Return 或超时结果。每次投递都有独立的 CorrelationData，数据库中的订单 ID 与消息 ID 保持稳定。

等待两秒超时的是应用派生 Future。迟到 ACK 与结果不明的发送依然可能触发同 ID 重投，Redis 的租约令牌拦截过期回写，消费者通过 MySQL 裁决行判重。库存回补仍依赖 MySQL 的失败裁决和 Redis 预扣所有权。降短扫描周期的代价是空闲期 Redis 查询增多，扩大在途窗口会增加通道关闭时需要核对的事件数。 [优化前后实测](BENCHMARK.md#02-outbox-优化复测)


## 0.2.2 订单消费并发

订单监听器默认使用 4 个消费者，可通过 `LOCALMIND_ORDER_CONSUMERS` 调整。订单消费仍使用每个消费者 prefetch 8；缓存监听器沿用原容器配置。订单 ID 和用户券联合唯一键、事务内订单裁决及条件扣减继续约束并发写入。手动 ACK 在 MySQL 提交和 Redis 收尾后执行，死信回补仍使用数据库终态和 Redis 预扣凭据。

设 `LOCALMIND_ORDER_TIMING=true` 可为定位压测记录 AMQP 出入站、监听器、事务及 ACK 返回的单调时钟。关联 ID 来自每次发布的尝试 ID，只记录阶段元数据。正式两组都开启同一套计时，普通启动时默认关闭。 [消费分段与并发复测](BENCHMARK.md#022-消费分段与并发复测)
