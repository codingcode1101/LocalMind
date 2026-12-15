# 技术取舍

| 决策 | 依据与替代方案 |
| --- | --- |
| 模块化单体 | 既有 Java Service 和事务边界可直接复用。拆成独立服务会增加网络调用、部署和兼容层，本项目所有 Agent 工具当前只读。 |
| Boot 3.5.15、JDK 17、Spring AI 1.1.8 | 上游 Boot 2.3 和 Java 8 与选用的 Spring AI 兼容线不同。改动限于 Boot、Jakarta、MyBatis-Plus Boot 3 Starter、Redis 客户端依赖管理及配置，使原业务继续用现有 MySQL 和 Redis。 |
| 自管工具循环 | Spring AI 自带工具执行，适合直接启用。自管循环便于让服务端执行白名单、收紧参数、跟踪步数及组装有证据的结果。Adapter 仍复用模型协议和流式消息聚合。 |
| 证据约束后的回答 | 自由文本易产生无证据属性。当前以服务端确定字段和模型建议的原句组装，表达空间较小。下一步可对语义偏差增加逐项人工评测。 |
| Redis 窗口与 CAS | 支持现有基础设施上的会话隔离与过期，冲突显式返回。加会话内串行锁可减少冲突，代价是排队以及锁续期和故障处理复杂度。 |
| Redis Stream 到 RabbitMQ | Stream 让预扣与入队在一个实例完成。RabbitMQ 新增独立路由、确认和死信能力，引入跨系统投递间隙，使用 Redis 待投递事件恢复订单，并用 MySQL Outbox 补偿缓存。 |
| 当前查询字段 | 使用数据库现有菜系线索、评分、预算、评论和券。引入菜系或场景标签前，先建立可维护的数据来源。 |
| MCP 扩展 | Function Calling 是模型在一次请求中提出结构化工具调用。MCP Server 负责对外发布工具及协议，MCP Client 发现并调用这些工具。将来复用同一授权 Service，当前应用内部直接执行 Function Calling。 |

[Spring AI 1.1 版本说明](https://spring.io/blog/2026/06/12/spring-ai-1-1-8-1-0-9-avaialble-now/) · [Spring AI 工具调用](https://docs.spring.io/spring-ai/reference/1.1/api/tools.html)
