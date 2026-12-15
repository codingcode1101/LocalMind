# Agent Runtime

## 执行一轮对话

1. `agent/controller/AgentController` 验证请求大小、字段及会话 UUID，从 MVC 登录上下文复制用户 ID，并生成 Trace ID。
2. `agent/memory/RedisConversationMemory` 取会话快照。`agent/context/ContextBuilder` 合并 System Prompt、历史窗口、当前请求和本轮工具消息。
3. `agent/model/SpringAiModelAdapter` 构造 Spring AI 工具定义，通过 `ChatModel` 获取响应，显式关闭框架内建工具执行。
4. `agent/runtime/AgentLoop` 校验工具调用批次、调用 ID 和函数名，把同一轮的各条结果用原调用 ID 封装为 `ToolResponseMessage`。注册表只向模型暴露只读工具。
5. `agent/runtime/GroundedReply` 读取模型给出的候选和原句选择。只有本轮结果中的 ID 与逐字匹配的探店摘录能够进入回答，价格、评分、库存窗口和券金额由 Java 读取字段。
6. 成功、无结果及部分结果通过原子 CAS 写回会话历史。并发修改导致 CAS 失败时，结果标记 `SESSION_CONFLICT`。

源码位于 [agent](../hm-dianping/src/main/java/com/hmdp/agent)。测试使用 [脚本评测](../hm-dianping/src/test/java/com/hmdp/agent/AgentEvalTest.java) 和 [整链路集成验证](../hm-dianping/src/test/java/com/hmdp/agent/LocalMindIntegrationTest.java)。

## 边界

总时限 28 秒，单次模型 15 秒，单次工具 3 秒。每轮对话至多 5 次模型请求，每次至多 4 个工具调用。工具只对 Spring 数据访问暂态异常重试一次，仍受同一总时限约束。模型自动重试关闭，便于精确控制延迟和调用次数。拒绝未知工具、写入工具、重复调用 ID、未知参数、重复 JSON 字段和越界值。

四个工具复用现有 Service。搜索的关键词是按名称的字面包含，数据库侧过滤预算和评分，查询值参数化并转义 LIKE 通配符。评论只取公开探店笔记及正常状态评论。评语属于用户的陈述，展示时附来源。秒杀券只有数据库库存大于零且处于生效区间才列出，真实购买资格由下单链路判断。

上下文上限按 16,000 字符估算，含描述、历史和当前工具结果。最多保留 4 轮历史，优先裁剪最早整轮消息；单工具结果超过 2,600 字符时删除尾部记录，保持 JSON 完整。字符预算是服务的保护阈值，提供方 Token 计数单独从响应中取得。

SSE 模式从 Spring AI 流中收集模型正文与工具增量。工具状态实时发送，最终回答等事实核对完成后按行发送。部分断开由容器回调发现，发送 I/O 异常也会退出；中断会取消正在等待的 Future。底层 JDBC、Redis 或 HTTP 系统调用的释放仍受客户端超时控制。

日志使用 Spring Boot ECS JSON，记录 Trace ID、阶段、工具名、状态、耗时、步数与已报告的 Token 用量。Agent 日志不包含用户请求、Token、参数、工具结果或模型响应正文。
