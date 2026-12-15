# LocalMind 架构

LocalMind 是单个 Spring Boot 应用。原业务继续由 Controller、Service、Mapper 分层处理。Agent 位于 `com.hmdp.agent`，调用现有只读业务服务，SSE 页面使用同源静态资源。消息模块位于 `com.hmdp.messaging`。

```mermaid
flowchart LR
    U[对话客户端] --> C[AgentController]
    A[Redis Token 与 MVC 拦截器] --> C
    C --> L[AgentLoop]
    L <--> M[Spring AI ChatModel]
    L --> T[只读工具与业务 Service]
    T --> DB[(MySQL)]
    L <--> R[(Redis)]
    O[秒杀接口] --> R
    R --> P[订单事件投递]
    S[商铺更新] --> DB
    DB --> K[缓存 Outbox 投递]
    P --> B[(RabbitMQ)]
    K --> B
    B --> W[订单监听器]
    W --> DB
    W --> R
    B --> I[缓存失效监听器]
    I --> R
    I --> DB
```

Agent 使用 `ModelAdapter` 隔离模型协议，`AgentLoop` 控制步数、预算及退出。Java 根据工具查到的事实组装推荐，再核对候选商铺 ID 和探店原句。会话历史在 Redis 中保留有限轮次。

订单入口在 Redis Lua 中记录预扣和待投递事件。RabbitMQ 负责消息路由与交付，MySQL 事务负责订单落库和消费裁决。失败后的库存回补先锁定订单裁决，再在 Redis 原子转换预扣记录。商铺更新与缓存 Outbox 在同一 MySQL 事务提交，监听器随后删除 Redis 缓存。 [RabbitMQ 设计与迁移](RABBITMQ_DESIGN.md)

[Spring AI 官方兼容矩阵](https://github.com/spring-projects/spring-ai/blob/main/README.md) · [Spring AI 1.1 用户控制工具调用](https://docs.spring.io/spring-ai/reference/1.1/api/tools.html)
