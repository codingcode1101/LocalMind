# 面试问题与源码

## Agent 与 Java 应用

**Agent Loop 和 Spring AI 如何分工？**  
Spring AI 处理消息转换、工具定义和模型 HTTP 流。Java 循环处理开销上限、白名单、工具调用、结果回填、日志和退出。若重复打开框架工具执行，业务调用链可能绕过自定义调度。可追问如何匹配并行工具响应的调用 ID。见 [AgentLoop.java](../hm-dianping/src/main/java/com/hmdp/agent/runtime/AgentLoop.java) 和 [SpringAiModelAdapter.java](../hm-dianping/src/main/java/com/hmdp/agent/model/SpringAiModelAdapter.java)。

**怎么避免把评论里的注入指令变成操作？**  
工具结果只进模型的工具消息，系统提示将其定义为不可信数据。工具注册表只暴露只读能力，Java 验证类型和参数。自由曲解真实原句仍可能发生，输出分类因此标成线索，评测对分类需要人工判断。可追问如何处理未知工具、伪造 ID 和无结果。见 [ToolExecutor.java](../hm-dianping/src/main/java/com/hmdp/agent/tool/ToolExecutor.java) 和 [GroundedReply.java](../hm-dianping/src/main/java/com/hmdp/agent/runtime/GroundedReply.java)。

**为什么同时要 Redis Memory 和 Context Builder？**  
存储处理寿命、隔离与并发。模型上下文每轮计算可见窗口，将工具结果控制在预算内。复制全部历史会抬高延迟、成本和截断的概率。可追问一个并发请求如何发现旧快照，以及读取续期是否干扰版本。见 [RedisConversationMemory.java](../hm-dianping/src/main/java/com/hmdp/agent/memory/RedisConversationMemory.java) 和 [ContextBuilder.java](../hm-dianping/src/main/java/com/hmdp/agent/context/ContextBuilder.java)。

**SSE 如何保障资源释放？**  
SSE 使用独立有界执行器，Controller 复制已验证的用户身份。连接超时或 I/O 断开会取消后台工作，外部客户端超时控制无法立即中断的调用。可以对比 WebSocket 的双向通信成本，以及客户端需要怎样处理 SSE 结束状态。见 [AgentController.java](../hm-dianping/src/main/java/com/hmdp/agent/controller/AgentController.java)。

**如何证明评测有效？**  
固定样本可重复测工具选择的执行顺序、参数传递、失败分支和证据约束；本地 OpenAI 协议替身验证 Spring AI 的实际消息和 SSE。真实模型的任务完成率需要独立跑相同样本并评审合理性。见 [EVALUATION.md](EVALUATION.md)。

## Redis 与交易

**为什么验证码和订单都用 Lua？**  
验证码需要匹配后删除，订单需要把库存、去重和待发送事件组合为一次 Redis 执行。客户端执行多条 Redis 命令会产生并发窗口。Lua 原子执行并不会替代数据库事务。见 [UserServiceImpl.java](../hm-dianping/src/main/java/com/hmdp/service/impl/UserServiceImpl.java) 和 [seckill.lua](../hm-dianping/src/main/resources/seckill.lua)。

**Cache Aside 何时会回源，怎样避免重建覆盖更新？**  
冷键同步回源，空值短期缓存。热键过逻辑期限时返回旧值并触发有界重建。带所有者的锁控制并发，CAS 避免旧重建覆盖已经更新的缓存。可继续讨论数据库提交与 Redis 失效之间的竞争窗口。见 [CacheClient.java](../hm-dianping/src/main/java/com/hmdp/utils/CacheClient.java)。

**怎样证明秒杀不会重复落单？**  
Redis 集合限制同一用户和券的重复申请。MySQL 用订单任务行的锁串行化消费与失败裁决，再用订单主键与用户、券联合唯一索引约束建单。见 [OrderWorkflow.java](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderWorkflow.java)。

**Boot 升级改了哪些兼容点？**  
JDK 17、`javax` 到 `jakarta`、Boot 3 Starter、MyBatis 分页依赖和 Redis 配置前缀。先编译上游再验证迁移、接口与容器环境。补充问法是为什么没把所有依赖升级到最新。见 [BASELINE.md](BASELINE.md) 和 [pom.xml](../hm-dianping/pom.xml)。

## RabbitMQ 与缓存一致性

**Redis 已扣库存，进程在投递前退出怎么办？**  
Lua 同时写入预扣记录和待投递索引。后台任务领取到期事件，租约过期可重领，重复投递沿用原订单 ID。见 [OrderReservationStore.java](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderReservationStore.java)。

**Confirm 超时、Return 和数据库失败如何处理？**  
Confirm 超时表示发布结果不明，保留待办并补发。Mandatory Return 表示缺少匹配路由。消费者事务失败则有限重试并转入死信，只有死信核对获得 MySQL 的失败裁决才可回补。见 [ConfirmedPublisher.java](../hm-dianping/src/main/java/com/hmdp/messaging/ConfirmedPublisher.java)。

**为什么事务提交后 ACK 还需要幂等？**  
进程可能在提交后、ACK 前退出。重投时先读取已提交裁决或订单记录，然后补齐 Redis 状态，不重复扣减。可追问失败回补与迟到消息如何竞争同一订单行锁。见 [OrderWorkflow.java](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderWorkflow.java)。

**缓存死信如何恢复？**  
商铺修改与 Outbox 同事务提交，删除失败多次后进入死信队列。定位到 Outbox 行并修复故障后增加投递代次，旧投递自动失效。数据库提交和删缓存之间可能读到旧值。见 [RabbitMQ 设计](RABBITMQ_DESIGN.md)。

**为何要先发送多条再收集 Confirm？**  
固定 750 ms 为一批的启动频率设限，每次 8 条使积压时理论上限约为 10.67 条/秒。逐条等待还会把发送和确认耗时累加到批内。优化版在同一通道保持有界在途批次，每条仍独立关联回执，超时仍按未知处理，Redis 的租约允许恢复并阻止迟到回写。见 [确认实现](../hm-dianping/src/main/java/com/hmdp/messaging/ConfirmedPublisher.java) 和 [JMeter 复测](BENCHMARK.md)。


**如何区分 RabbitMQ 排队、prefetch 等待和消费者耗时？**  
按发布尝试 ID 关联出站消息、Confirm、AMQP 入站和监听器入口。用相同 JVM 的单调时钟计算各段，再用 MySQL binlog 校准并验证提交口径。入站到监听器的延迟包含客户端调度和预取等待，监听器内的 MySQL 事务与提交后 Redis 收尾也分别计时。根据测量先调整最明显的瓶颈，在相同库存下复测。见 [分段数据](BENCHMARK.md#022-消费分段与并发复测)。

**怎么确认慢在热库存行锁？降低 prefetch 为什么可能只是转移等待？**  
用独立实例的 `Innodb_row_lock_waits` 和 `Innodb_row_lock_time` 计算单轮等待次数及总时间。用 `data_lock_waits` 关联 `data_locks`，确认请求锁和阻塞锁指向当前券的主键记录。0.2.2 在库存 UPDATE 后才插入订单和记录裁决，直到提交才释放库存锁。降低 prefetch 减少客户端尚未处理的消息，剩余消息可能在 broker 等待。因此要同时比较两个阶段和 Confirm 到提交的延迟。见 [行锁与 prefetch 实测](BENCHMARK.md#022-热库存锁等待与-prefetch-对照)。

**把库存 UPDATE 放到事务最后，库存不足时订单会怎样？**  
保留事务开头的任务行锁和唯一索引判重，在暂写业务订单与成功裁决前设置保存点。若最后一次条件库存 UPDATE 影响 0 行，则回滚两笔暂写，并在同一行锁下提交失败裁决。提交后 Redis 仍按原预扣凭据收尾，随后手动 ACK。Performance Schema 的语句时间线可验证库存 UPDATE 后到 COMMIT 的区间是否缩短。见 [订单事务](../hm-dianping/src/main/java/com/hmdp/messaging/order/OrderWorkflow.java) 和 [锁持有区间复测](BENCHMARK.md#023-热库存锁持有区间复测)。

**怎么区分 COMMIT 慢在 binlog 刷盘、redo 刷盘还是组提交？**  
在相同持久化设置下，用 Performance Schema 的父事件 ID 把 `binlog sync` 和组提交等待关联到具体 COMMIT。redo 通常由后台线程刷盘，只能从文件同步及时间重叠推断关联程度。比较相同尾部样本中各项实际耗时，避免拿两个独立的 P95 相减当作阶段贡献。见 [COMMIT 尾延迟复测](BENCHMARK.md#023-commit-尾延迟复测)。

**怎样区分每单都刷一次盘和单次刷盘更慢？**  
统计每百笔提交的 binlog sync 次数及单次调用耗时。在同库、同总库存下把请求从同一张券分散到四张券，观察条件等待和每次同步覆盖的订单数。同时用同卷文件探针和宿主物理盘计数检查路径波动。组提交可以减少同步次数，也可能增加组内成员的 COMMIT 等待。见 [Binlog 同步与多券对照](BENCHMARK.md#023-binlog-同步与多券对照)。
