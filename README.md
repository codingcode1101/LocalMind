# LocalMind

**基于黑马点评重构的 AI-Native 本地生活后端：兼顾高并发交易一致性、数据库锁剖析与可控 Java Agent Harness。**

[![Live Interactive Showcase](https://img.shields.io/badge/Live_Showcase-在线交互工程展示台_(免登录)-0f6a5b?style=for-the-badge)](https://localmind-leo.pages.dev/)
[![Frontend Tests](https://img.shields.io/badge/Vitest-11_passing-12613c?style=for-the-badge)](./frontend/tests)
[![Container Fault Tests](https://img.shields.io/badge/Fault_Injection-29_passing-1f5ca8?style=for-the-badge)](./docs/EVALUATION.md)
[![Seckill Benchmark](https://img.shields.io/badge/JMeter_Benchmark-3%2C600_Orders_0_Error-b85d19?style=for-the-badge)](./docs/BENCHMARK.md)

**简体中文** | [English](./README.en.md)

> **🚀 在线交互作品集体验（免登录 / 零配置秒开）：[https://localmind-leo.pages.dev/](https://localmind-leo.pages.dev/)**  
> 内置 **开屏 4-Tab 交互式架构与状态机导览**、**真实 `ReadableStream` POST SSE 事实核验回放（含写入越权阻断与伪造引文 `PARTIAL` 降级）**、**RabbitMQ 秒杀故障注入模拟器** 以及 **MySQL Performance Schema 热行锁重排（`-81.6%`）与 Langfuse v4 评测透视台**。

<div align="center">

[![LocalMind Live Demo Preview](./docs/demo/localmind-preview.gif)](https://github.com/codingcode1101/LocalMind/raw/main/docs/demo/localmind-demo.mp4)

<sub>点击上方动态预览图观看 / 下载完整 1080p 50s 动态演示视频（含环境音效，<code>docs/demo/localmind-demo.mp4</code>）</sub>

</div>

LocalMind 在既有 Spring Boot 3.5 / Java 17 单体业务之上，完成了两大方向的工程化升级：
1. **高并发后端与故障恢复**：将秒杀异步下单从 Redis Stream 迁移至 RabbitMQ，结合 Redis + Lua 原子预扣、Publisher Confirm/Return、手动 ACK、死信回补、MySQL 唯一索引裁决与同事务 Outbox 缓存失效，并通过 **29 项真实容器集成与故障注入测试**及 **18 轮 3,600 单零误差 JMeter + MySQL Performance Schema 对照压测**。
2. **可控 Java Agent Harness 与 Langfuse v4 双层评测**：基于 Spring AI 自研 `AgentLoop`（显式关闭框架内建循环）、只读工具白名单、`GroundedReply` 事实验证层与 Redis 原子 CAS 会话锁；基于 **OpenTelemetry OTLP** 接入 **Langfuse Cloud v4**，打通脚本基线回归与真实大模型（阿里云 `qwen-plus`）Dataset Experiment 评测闭环。

---

## 核心实测成果一览

| 维度 | 核心机制 | 真实可复现验证结果 |
| :--- | :--- | :--- |
| **秒杀与消息可靠性** | Redis + Lua 预扣、RabbitMQ Confirm/Return/ACK/DLX、MySQL 唯一索引裁决、同事务 Outbox | **29 项**真实容器集成与故障注入全通过（Broker 停机补发、Lua 后强杀进程恢复、ACK 前崩溃防重单） |
| **数据库锁与压测剖析** | `sync_binlog=1` 强一致下 JMeter + MySQL Performance Schema 剖析热行锁与 Binlog 组提交 | 18 轮累计提交 **3,600 单 0 错误、库存 100% 一致**；60 线程多券拆分将 InnoDB 行锁等待由 **21.94 ms 降至 2.52 ms**，落库吞吐 **40.24 → 49.81 单/秒** |
| **可控 Agent Harness** | 自研 `AgentLoop`、只读白名单、`GroundedReply` 强制 Java 填值与引文逐字核对、Redis CAS 会话锁 | 端到端 28s / 模型 15s / 工具 3s 三级超时；默认脱敏（手机号/密钥掩码）；脚本评测 **8/8 状态命中、17/17 工具与越权拦截命中** |
| **Vue 3 双视图全栈前端** | Vue 3（Composition API）+ Vite；手写 `fetch + ReadableStream + AbortController` POST SSE 客户端；Nginx `proxy_buffering off` | 「逛店秒杀 + AI 助手」双视图联调零报错；结构化商铺/探店/优惠券卡片、64 位订单号精度保护与秒杀异步状态轮询；11 项 Vitest 单测通过 |
| **Langfuse v4 真实模型评测** | OpenTelemetry OTLP 导出 `Run → Generation → Tool → GroundedReply` 瀑布流 + Dataset Experiments | 阿里云 `qwen-plus` 实测定位模糊意图漏调工具问题，优化 Tool Description 与 Prompt 后，状态命中 **6/7 → 7/7**、工具安全与命中 **5/7 → 7/7**、事实核对 **7/7（零越权）** |

---

## 真实界面与 Langfuse v4 可观测截图

### 1. Vue 3 双视图全栈工作台（逛店秒杀 + AI 助手 SSE 流式对话与证据卡片）

![Vue 3 Frontend Demo](img/frontend-demo.png)

### 2. OpenTelemetry OTLP 实时观测（`Run → Generation → Tool → GroundedReply`）

![Langfuse Tracing](img/langfuse-tracing.png)

### 3. Langfuse v4 Experiments 对比（`baseline-scripted` vs `live-qwen-plus-v2`）

![Langfuse Experiments](img/langfuse-experiments.png)

---

## 快速启动

环境要求：JDK 17、Maven 3.6.3+、Docker Compose v2（或独立 MySQL 8.4、Redis 7、RabbitMQ 4.2）。环境变量模板见 [`.env.example`](.env.example)。

```powershell
$env:LOCALMIND_DB_PASSWORD = Read-Host "输入本地 MySQL 应用账户密码" -MaskInput
$env:LOCALMIND_RABBIT_PASSWORD = Read-Host "输入本地 RabbitMQ 密码" -MaskInput
docker compose up -d --wait
mvn -f hm-dianping/pom.xml clean package
```

首次启动时，Compose 会将 SQL 导入专用库 `localmind`。数据库、Redis、RabbitMQ 分别监听 `127.0.0.1:33306`、`36379`、`35672`（管理界面 `35673`）。

### 启动服务（接入 OpenAI 兼容模型 + Langfuse OTLP）

```powershell
# 1. 大模型配置（默认 none 仅跑传统业务；设为 openai 启用 Agent）
$env:LOCALMIND_CHAT_PROVIDER = "openai"
$env:LOCALMIND_AI_BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode"
$env:LOCALMIND_AI_MODEL = "qwen-plus"
$env:LOCALMIND_API_KEY = Read-Host "输入模型 API Key" -MaskInput

# 2. 可选：启用 OpenTelemetry OTLP → Langfuse Cloud v4（默认关闭）
$env:LOCALMIND_OTEL_ENABLED = "true"
$env:LANGFUSE_BASE_URL = "https://cloud.langfuse.com"
$env:LANGFUSE_PUBLIC_KEY = Read-Host "输入 Langfuse Public Key"
$env:LANGFUSE_SECRET_KEY = Read-Host "输入 Langfuse Secret Key" -MaskInput

java -jar hm-dianping/target/localmind-0.2.3-SNAPSHOT.jar
```

服务默认监听 `http://127.0.0.1:8081`。

### 启动 Vue 3 前端工作台（推荐）

```powershell
cd frontend
npm install
npm run dev -- --host 127.0.0.1 --port 5173
```

打开 `http://127.0.0.1:5173/` 即可体验「逛店秒杀 + AI 助手」双视图工作台（Vite 自动将 `/api/*` 反向代理至 `127.0.0.1:8081`；前端测试运行 `npm test`；免后端纯静态作品集模式可运行 `npm run dev:showcase` 或 `npm run build:showcase`）。也可直接访问后端内置简易演示页 `http://127.0.0.1:8081/chat/index.html`。

---

## 测试、评测与压测复现

### 1. 默认离线回归测试（含 Agent 评测与 OTLP 协议替身测试）

```powershell
mvn -f hm-dianping/pom.xml test
```

### 2. 运行 Langfuse Cloud v4 Dataset 真实模型评测

```powershell
$env:LOCALMIND_LANGFUSE_EVAL = "true"
$env:LANGFUSE_BASE_URL = "https://cloud.langfuse.com"
$env:LANGFUSE_PUBLIC_KEY = Read-Host "输入 Langfuse Public Key"
$env:LANGFUSE_SECRET_KEY = Read-Host "输入 Langfuse Secret Key" -MaskInput
$env:LOCALMIND_AI_BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode"
$env:LOCALMIND_AI_MODEL = "qwen-plus"
$env:LOCALMIND_API_KEY = Read-Host "输入模型 API Key" -MaskInput

mvn -f hm-dianping/pom.xml -Dtest=LangfuseDatasetEvalTest test
```

### 3. 全链路 Docker 集成测试与 JMeter 压测

启动专用 Compose 服务并设置 `$env:LOCALMIND_RUN_INTEGRATION = "true"` 后运行 `mvn -f hm-dianping/pom.xml test` 可复现真实 MySQL/Redis/RabbitMQ 故障注入测试。更多文档：

- [系统架构](docs/ARCHITECTURE.md) · [Agent Runtime 设计](docs/AGENT_RUNTIME.md) · [评测记录](docs/EVALUATION.md)
- [RabbitMQ 设计与故障恢复](docs/RABBITMQ_DESIGN.md) · [Redis 设计](docs/REDIS_DESIGN.md) · [JMeter 与 MySQL 锁压测报告](docs/BENCHMARK.md)
- [原仓库基线](docs/BASELINE.md) · [工程取舍](docs/TRADEOFFS.md) · [面试深挖问答](docs/INTERVIEW.md)

---

## 开源致谢

本项目基于开源学习项目 [HavEWinTao/Redis-Learning](https://github.com/HavEWinTao/Redis-Learning/tree/b2e5809b1680e6f5e29c711254150d7cd13b59ab) 进行深度架构重构与 AI-Native 扩展。许可证见 [LICENSE](LICENSE)。
