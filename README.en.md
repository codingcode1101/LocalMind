<div align="center">

# LocalMind

**An AI-Native local-life platform refactored from HmDianping: combining high-concurrency transaction reliability, MySQL lock profiling, and a controllable Java Agent Harness.**

[![Live Interactive Showcase](https://img.shields.io/badge/Live_Showcase-Interactive_Workbench_(No_Login)-0f6a5b?style=for-the-badge)](https://localmind-leo.pages.dev/)
[![Frontend Tests](https://img.shields.io/badge/Vitest-11_passing-12613c?style=for-the-badge)](./frontend/tests)
[![Container Fault Tests](https://img.shields.io/badge/Fault_Injection-29_passing-1f5ca8?style=for-the-badge)](./docs/EVALUATION.md)
[![Seckill Benchmark](https://img.shields.io/badge/JMeter_Benchmark-3%2C600_Orders_0_Error-b85d19?style=for-the-badge)](./docs/BENCHMARK.md)

[简体中文](./README.zh-CN.md) | **English**

> **🚀 Live Interactive Showcase (No Login / Zero Setup): [https://localmind-leo.pages.dev/](https://localmind-leo.pages.dev/)**  
> Includes an **interactive 4-tab architecture & state-machine tour**, a **real `ReadableStream` POST SSE fact-verification replay (blocking write escalation & degrading forged citations to `PARTIAL`)**, a **RabbitMQ seckill fault-injection simulator**, and a **MySQL Performance Schema hot-row-lock comparison (`-81.6%`) + Langfuse v4 eval dashboard**.

[![LocalMind Live Demo Preview](./docs/demo/localmind-preview.gif)](https://github.com/codingcode1101/LocalMind/raw/main/docs/demo/localmind-demo.mp4)

<sub>Click the preview above to watch/download the full 1080p 50s demo video with ambient audio (<code>docs/demo/localmind-demo.mp4</code>)</sub>

</div>

LocalMind delivers two major engineering upgrades on top of Spring Boot 3.5 / Java 17:
1. **High-concurrency backend & fault recovery**: Migrates flash-sale async ordering from Redis Stream to RabbitMQ with Redis + Lua atomic pre-deduction, Publisher Confirm/Return, manual ACK, DLX recovery, MySQL unique-index arbitration, and transactional Outbox cache invalidation — verified by **29 real-container integration & fault-injection tests** and **18 rounds / 3,600 zero-error JMeter + MySQL Performance Schema benchmarks**.
2. **Controllable Java Agent Harness & Langfuse v4 dual-layer evals**: Custom `AgentLoop` on Spring AI (disabling framework auto-looping), read-only tool allowlist, `GroundedReply` fact-verification layer, and Redis atomic CAS session locking; exports **OpenTelemetry OTLP** spans to **Langfuse Cloud v4**, closing the loop between deterministic scripted baselines and live LLM (`qwen-plus`) Dataset Experiments.

---

## Verified Engineering Metrics

| Dimension | Core Mechanism | Verified Reproducible Result |
| :--- | :--- | :--- |
| **Seckill & MQ Reliability** | Redis + Lua pre-deduct, RabbitMQ Confirm/Return/ACK/DLX, MySQL unique index, transactional Outbox | **29** real-container integration & fault-injection tests passing (broker outage replay, post-Lua kill recovery, pre-ACK crash dedup) |
| **DB Lock Profiling & Benchmark** | JMeter + MySQL Performance Schema under `sync_binlog=1` strong consistency | 18 rounds, **3,600 orders with 0 errors & 100% inventory consistency**; multi-voucher sharding cuts 60-thread InnoDB row-lock wait from **21.94 ms → 2.52 ms** (throughput **40.24 → 49.81 orders/s**) |
| **Controllable Agent Harness** | Custom `AgentLoop`, read-only allowlist, `GroundedReply` Java value injection & verbatim quote checks, Redis CAS session lock | 28s / 15s / 3s timeouts; default PII/secret redaction; scripted evals **8/8 status hit, 17/17 tool & escalation-block hit** |
| **Vue 3 Dual-View Frontend** | Vue 3 (Composition API) + Vite; hand-written `fetch + ReadableStream + AbortController` POST SSE client; Nginx `proxy_buffering off` | Zero-error integration across Shop Seckill & AI Assistant views; 64-bit order ID precision protection; **11 Vitest unit tests passing** |
| **Langfuse v4 Live Model Evals** | OpenTelemetry OTLP `Run → Generation → Tool → GroundedReply` waterfall + Dataset Experiments | Diagnosed fuzzy-intent tool misses on `qwen-plus`; after prompt/description tuning: status **6/7 → 7/7**, tool safety/hit **5/7 → 7/7**, grounding **7/7 (zero escalation)** |

---

## Screenshots

### 1. Vue 3 Dual-View Full-Stack Workbench

![Vue 3 Frontend Demo](img/frontend-demo.png)

### 2. OpenTelemetry OTLP Tracing (`Run → Generation → Tool → GroundedReply`)

![Langfuse Tracing](img/langfuse-tracing.png)

### 3. Langfuse v4 Experiments (`baseline-scripted` vs `live-qwen-plus-v2`)

![Langfuse Experiments](img/langfuse-experiments.png)

---

## Quick Start

Requires JDK 17, Maven 3.6.3+, Docker Compose v2 (or standalone MySQL 8.4, Redis 7, RabbitMQ 4.2). See [`.env.example`](.env.example).

```powershell
$env:LOCALMIND_DB_PASSWORD = Read-Host "Local MySQL app password" -MaskInput
$env:LOCALMIND_RABBIT_PASSWORD = Read-Host "Local RabbitMQ password" -MaskInput
docker compose up -d --wait
mvn -f hm-dianping/pom.xml clean package
```

### Start Backend (Optional OpenAI-Compatible LLM + Langfuse OTLP)

```powershell
$env:LOCALMIND_CHAT_PROVIDER = "openai"
$env:LOCALMIND_AI_BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode"
$env:LOCALMIND_AI_MODEL = "qwen-plus"
$env:LOCALMIND_API_KEY = Read-Host "LLM API Key" -MaskInput

$env:LOCALMIND_OTEL_ENABLED = "true"
$env:LANGFUSE_BASE_URL = "https://cloud.langfuse.com"
$env:LANGFUSE_PUBLIC_KEY = Read-Host "Langfuse Public Key" -MaskInput
$env:LANGFUSE_SECRET_KEY = Read-Host "Langfuse Secret Key" -MaskInput

java -jar hm-dianping/target/localmind-0.2.3-SNAPSHOT.jar
```

Default backend port: `http://127.0.0.1:8081`.

### Start Vue 3 Frontend Workbench

```powershell
cd frontend
npm install
npm run dev -- --host 127.0.0.1 --port 5173
```

Run frontend unit tests with `npm test`, or build the zero-backend static showcase with `npm run build:showcase`.

---

## Tests, Evals & Documentation

```powershell
# Default offline regression suite (Agent evals + OTLP test double)
mvn -f hm-dianping/pom.xml test
```

- [Architecture](docs/ARCHITECTURE.md) · [Agent Runtime](docs/AGENT_RUNTIME.md) · [Evaluation](docs/EVALUATION.md)
- [RabbitMQ Design](docs/RABBITMQ_DESIGN.md) · [Redis Design](docs/REDIS_DESIGN.md) · [JMeter & MySQL Lock Benchmark](docs/BENCHMARK.md)
- [Baseline](docs/BASELINE.md) · [Tradeoffs](docs/TRADEOFFS.md) · [Interview Deep-Dive](docs/INTERVIEW.md)

## Acknowledgements & License

Evolved from the open-source learning project [HavEWinTao/Redis-Learning](https://github.com/HavEWinTao/Redis-Learning/tree/b2e5809b1680e6f5e29c711254150d7cd13b59ab). Licensed under the [MIT License](LICENSE).
