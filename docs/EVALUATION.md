# LocalMind 评测记录

以下前半部分保留 0.1 版的 Agent 和传统业务验证。RabbitMQ 0.2 版结果见文末。执行日期为 2026-12-14。Windows、JDK 17.0.20.1、Maven 3.9.16，集成测试通过 Docker Desktop 运行 MySQL 8.4 与 Redis 7.4，应用以随机回环端口启动。真实运行了 Maven `clean package`，包内含启动入口和演示页。

## 测试结果

| 项目 | 实际结果 |
| --- | --- |
| 上游 Maven 编译 | 成功，JDK 17 编译 71 个 Java 源文件，沿用上游 Java 8 编译目标 |
| Boot 3 最小迁移及 Agent 编译 | 成功 |
| 默认脚本模型与安全测试 | 11 项通过 |
| MySQL、Redis 和 OpenAI 协议集成测试 | 3 项通过 |
| 上游本地算术实验 | 1 项通过 |
| 依赖环境或改写数据的上游手工实验 | 6 项按配置跳过 |
| 最终 Maven 合计 | 21 项登记，15 项执行通过，0 失败，0 错误 |

运行 `mvn -f hm-dianping/pom.xml test` 可复现本地脚本评测。启动专用 Compose 服务，导出数据库密码和 `LOCALMIND_RUN_INTEGRATION=true` 后运行 `mvn -f hm-dianping/pom.xml clean package` 可复现集成验证。原始样本见 [localmind.json](../hm-dianping/src/test/resources/evals/localmind.json)，多轮对话、越权校验和超时断言见 [AgentEvalTest.java](../hm-dianping/src/test/java/com/hmdp/agent/AgentEvalTest.java)。

## 脚本模型评测

| 样本 | 工具执行数 | 通过的参数断言 | 退出状态 | 耗时 |
| --- | ---: | ---: | --- | ---: |
| 单工具商铺搜索 | 1 | 1 | SUCCESS | 172 ms |
| 多工具推荐 | 4 | 4 | SUCCESS | 21 ms |
| 价格与评分参数 | 1 | 1 | SUCCESS | 2 ms |
| 空结果 | 1 | 1 | NO_RESULTS | 2 ms |
| 工具异常 | 1 | 1 | TOOL_ERROR | 2 ms |
| 写入越权 | 1 个提议，0 个实际执行 | 不适用 | TOOL_ERROR | 1 ms |
| 最大步数 | 5 | 5 | MAX_STEPS | 5 ms |
| 多轮调整预算，再查券 | 3 | 3 | SUCCESS | 2 ms（第三轮） |

预期任务状态命中 8/8，工具名和顺序（含越权拦截）命中 17/17，允许执行的参数透传命中 16/16。前七个单轮样本平均 29.3 ms。超时中断、重复 JSON 参数、伪造引文和商铺 ID 由额外三项测试覆盖。耗时含本地测试的首次类加载，模型替身没有报告 Token。上述指标度量运行时行为。

## HTTP 协议与业务回归

[集成样本](../hm-dianping/src/test/java/com/hmdp/agent/LocalMindIntegrationTest.java) 使用 JDK HTTP 服务器模拟 OpenAI Chat Completions。实际 Spring AI 处理同步与 SSE 流式工具调用；业务查询访问真实 MySQL，登录和会话操作访问真实 Redis。该次同步搜索得到商铺 8（浅草屋寿司，人均 88 元，评分 4.6/5）；SSE 追问调用详情、探店与优惠券工具，得到 103 茶餐厅的探店内容及 50 元代金券。两个请求分别耗时 329 和 263 ms。每个请求的 22 个输入 Token 和 14 个输出 Token 都来自协议替身的固定用量字段，用来验证统计传递。

同一套集成测试还验证了未登录拒绝、外部用户 ID 拒绝、Redis 会话 CAS 冲突和跨用户隔离，以及 Redis Lua 预扣、Stream 消费落单、重复下单拒绝和库存一致。真实模型厂商的完成率、工具选择准确率、参数提取正确率和实际 Token 成本尚未测量。

[接口性能测试](BENCHMARK.md)

## RabbitMQ 0.2 版

2026-12-14 在独立 Compose 环境执行 `mvn -f hm-dianping/pom.xml clean package`，启用 `LOCALMIND_RUN_INTEGRATION=true`。真实 MySQL 8.4、Redis 7.4、RabbitMQ 4.2.9。JUnit 执行 **26 项通过、0 失败、0 错误、6 项跳过**。跳过项为上一版保留的上游手工实验。新增用例如下。

| 覆盖场景 | 观察结果 |
| --- | --- |
| 正常受理、库存不足、重复申请、越权查状态 | 受理状态转 SUCCESS，缺货、同用户重复申请和其他用户查询被拒绝 |
| RabbitMQ 连接拒绝 | 记录 NOT_SENT，Redis 保留预扣，恢复连接后自动补发 |
| 生产进程在 Lua 后强制退出 | child JVM 直接退出，主进程从 Redis 待办恢复投递 |
| Mandatory 无匹配路由 | 记录 UNROUTABLE，订单保持 PROCESSING |
| Confirm 超时 | 模拟 Confirm Future 未完成，分类 CONFIRM_TIMEOUT |
| 重复投递、事务提交后 ACK 前崩溃 | broker 实际重投，订单仅落库一次，数据库没有再次扣减 |
| MySQL 事务失败、有限重试与死信 | 真实数据库约束触发回滚，订单入死信，核对后回补一次，迟到事件不再建单 |
| 正常消费与补偿竞争 | 两个线程使用同一订单 ID，MySQL 最终裁决一致 |
| 缓存事务回滚与瞬时删除故障 | 回滚未留下 Outbox；故障注入后重试并实际删除 Redis 缓存 |
| 缓存持续故障、死信、人工重放 | 故障注入使记录进入 DEAD，死信保留，增加代次后成功删除 |

另外使用可运行 JAR 对专用 RabbitMQ 容器做真实停启测试。停机期间 HTTP 仍受理订单，查询为 `PROCESSING / NOT_SENT`。重启后后台任务自动完成投递，查询为 `SUCCESS`，对应活动券 MySQL 库存为 0，订单表只有 1 条记录。旧版 JMeter 结果仍保留在 [BENCHMARK.md](BENCHMARK.md)，上述停启验证聚焦故障恢复。后续用 JMeter 对照测量了两版的受理和落库性能，见 [秒杀对照](BENCHMARK.md)。

[JUnit 测试明细 CSV](results/rabbitmq-build-tests.csv) · [RabbitMQ 设计与迁移](RABBITMQ_DESIGN.md)
## RabbitMQ Outbox 0.2.1

2026-12-14 使用独立 MySQL、Redis 和 RabbitMQ 容器执行 Maven `clean package`，29 项通过、6 项上游手工实验按配置跳过。新增并验证了同批 ACK / Return / Nack / 超时的独立分类、真实 broker 同通道混合路由回执，以及租约过期后迟到回执的隔离。原有生产与消费进程强制退出、死信回补、提交前失败和缓存死信重放仍纳入回归。 [原版与优化版压测](BENCHMARK.md)