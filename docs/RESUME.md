# LocalMind 简历描述

项目基于公开学习项目 HavEWinTao/Redis-Learning 的黑马点评代码改造。以下文字只描述本项目在源码、测试或本地验证中有记录的工作。

## AI Agent 开发版

**LocalMind 智能本地生活服务平台**｜Java 17、Spring Boot、Spring AI、Redis、MySQL

- 在既有本地生活单体应用内构建可控 Agent Harness，接入 Spring AI OpenAI 兼容模型，支持多轮模型与工具调用，并设置步数上限、端到端超时和只读白名单。
- 复用商铺、探店和优惠券 Service，实现预算及评分过滤、点评检索和可用券查询；服务端核对商铺 ID 与点评原句，以数据库事实生成回答。
- 使用 Redis 实现用户及会话隔离、窗口裁剪和原子追加，提供 SSE 工具状态及回答事件。用脚本模型评测和 OpenAI 协议替身验证参数、权限、上下文与流式链路。

## Java 后端开发版

**LocalMind 本地生活服务平台**｜Java 17、Spring Boot、MyBatis-Plus、Redis、RabbitMQ、MySQL

- 将黑马点评上游从 Spring Boot 2.3/Java 8 迁移到 Boot 3.5/Java 17，保留商铺、点评和优惠券业务。通过独立 MySQL、Redis 环境验证登录、商铺冷读和异步订单。
- 完善 Redis 登录链路，使用 Lua 原子消费验证码、创建带过期时间的 Token，并处理异步请求的线程上下文清理；为商铺冷键增加回源、空值缓存和有界重建。
- 将秒杀订单异步链路从 Redis Stream 迁移到 RabbitMQ。通过 Lua 原子记录预扣及待投递事件，使用 Confirm、Return、手动 ACK、有限重试及死信处理；以 MySQL 订单裁决行和唯一键保障幂等，并验证进程退出恢复、重复投递和库存回补。
- 将商铺更新和缓存失效 Outbox 同事务提交，通过 RabbitMQ 异步删缓存，支持按投递代次恢复死信。

佐证见 [源码基线](BASELINE.md)、[RabbitMQ 设计](RABBITMQ_DESIGN.md) 与 [评测记录](EVALUATION.md)。
