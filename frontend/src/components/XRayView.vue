<script setup>
import { computed, ref, watch } from 'vue';
import { XRAY_BENCHMARKS, XRAY_EVAL_COMPARISON, XRAY_TRACES } from '../showcase/showcaseData.js';

const props = defineProps({
  initialTab: { type: String, default: 'benchmark' },
  focusTraceId: { type: String, default: '' },
});

const emit = defineEmits(['jump-chat']);

const activeTab = ref(props.initialTab || 'benchmark'); // 'benchmark' | 'evals' | 'traces'
const selectedTraceIdx = ref(0);

watch(
  () => props.initialTab,
  (val) => {
    if (val) activeTab.value = val;
  }
);

watch(
  () => props.focusTraceId,
  (tid) => {
    if (!tid) return;
    const idx = XRAY_TRACES.findIndex((t) => t.traceId === tid);
    if (idx !== -1) {
      selectedTraceIdx.value = idx;
      activeTab.value = 'traces';
    }
  },
  { immediate: true }
);

const currentTrace = computed(() => XRAY_TRACES[selectedTraceIdx.value] || XRAY_TRACES[0]);

function barStyle(span, totalMs) {
  const total = Math.max(totalMs, 1);
  const left = Math.min(96, (span.startMs / total) * 100);
  const width = Math.max(1.5, Math.min(100 - left, (span.durationMs / total) * 100));
  return {
    left: `${left.toFixed(2)}%`,
    width: `${width.toFixed(2)}%`,
  };
}
</script>

<template>
  <main class="xray-shell">
    <header class="xray-header">
      <div>
        <h1>运行透视与压测实证台</h1>
        <p class="muted">
          汇总 MySQL Performance Schema 行锁区间剖析、RabbitMQ 故障注入回归与 Langfuse v4 真实模型评测
        </p>
      </div>

      <div class="xray-subtabs" role="tablist">
        <button
          type="button"
          class="xray-tab"
          :class="{ active: activeTab === 'benchmark' }"
          @click="activeTab = 'benchmark'"
        >
          秒杀锁剖析与压测 (3,600 单)
        </button>
        <button
          type="button"
          class="xray-tab"
          :class="{ active: activeTab === 'evals' }"
          @click="activeTab = 'evals'"
        >
          Langfuse 双层评测 (qwen-plus)
        </button>
        <button
          type="button"
          class="xray-tab"
          :class="{ active: activeTab === 'traces' }"
          @click="activeTab = 'traces'"
        >
          OTLP Span 瀑布流
        </button>
      </div>
    </header>

    <!-- 1. JMeter + MySQL Performance Schema 锁持有区间剖析 -->
    <section v-if="activeTab === 'benchmark'" class="xray-content">
      <div class="env-strip mono">
        实测环境：{{ XRAY_BENCHMARKS.environment }}
      </div>

      <div class="stat-cards">
        <article v-for="s in XRAY_BENCHMARKS.headlineStats" :key="s.label" class="stat-card">
          <span class="stat-label">{{ s.label }}</span>
          <strong class="stat-value tabular">{{ s.value }}</strong>
          <span class="stat-sub">{{ s.sub }}</span>
        </article>
      </div>

      <div class="xray-card">
        <div class="card-head-row">
          <div>
            <h2>热库存排他锁（X,REC_NOT_GAP）持有区间重排对照（0.2.2 → 0.2.3）</h2>
            <p class="muted">
              通过 MySQL Performance Schema 语句历史拆解单笔订单事务内部持锁时间，利用 SAVEPOINT 将热行 UPDATE 推迟至 COMMIT 前最后一步
            </p>
          </div>
          <span class="highlight-pill">UPDATE→COMMIT 开始 P95：12.56ms → 2.31ms (-81.6%)</span>
        </div>

        <div class="lock-compare">
          <div class="lock-row">
            <div class="lock-meta">
              <strong>{{ XRAY_BENCHMARKS.lockOrderComparison.before.version }}</strong>
              <span class="tabular">
                UPDATE→COMMIT 开始 P95: <b>12.56 ms</b> · 每单锁等待: <b>47.13 ms</b>
              </span>
            </div>
            <div class="timeline-track">
              <div
                v-for="st in XRAY_BENCHMARKS.lockOrderComparison.before.stages"
                :key="st.name"
                class="timeline-seg"
                :class="{ hot: st.hotLock }"
                :style="{ width: `${st.widthPct}%` }"
              >
                {{ st.name }}
              </div>
            </div>
          </div>

          <div class="lock-row">
            <div class="lock-meta">
              <strong>{{ XRAY_BENCHMARKS.lockOrderComparison.after.version }}</strong>
              <span class="tabular">
                UPDATE→COMMIT 开始 P95: <b class="good-num">2.31 ms</b> · 每单锁等待: <b class="good-num">21.23 ms (-55.0%)</b>
              </span>
            </div>
            <div class="timeline-track">
              <div
                v-for="st in XRAY_BENCHMARKS.lockOrderComparison.after.stages"
                :key="st.name"
                class="timeline-seg"
                :class="{ hot: st.hotLock, cool: !st.hotLock }"
                :style="{ width: `${st.widthPct}%` }"
                :title="st.name"
              >
                {{ st.name }}
              </div>
            </div>
          </div>
        </div>
      </div>

      <div class="xray-two-col">
        <div class="xray-card">
          <h2>JMeter 同卷交替对照矩阵（sync_binlog=1 强一致）</h2>
          <div class="table-wrap">
            <table class="data-table tabular">
              <thead>
                <tr>
                  <th>并发 / 对照组</th>
                  <th>Confirm→提交 P95</th>
                  <th>请求→提交 P95</th>
                  <th>落库吞吐</th>
                  <th>Binlog 刷盘</th>
                  <th>InnoDB 锁等待</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="row in XRAY_BENCHMARKS.matrixRows"
                  :key="row.group"
                  :class="{ 'row-hi': row.highlight }"
                >
                  <td><strong>{{ row.group }}</strong></td>
                  <td>{{ row.confirmToCommitP95 }}</td>
                  <td>{{ row.reqToCommitP95 }}</td>
                  <td><strong>{{ row.throughput }}</strong></td>
                  <td>{{ row.binlogSync }}</td>
                  <td>{{ row.rowWait }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <div class="xray-card">
          <h2>29 项容器故障注入测试代表场景</h2>
          <ul class="fault-list">
            <li v-for="f in XRAY_BENCHMARKS.faultInjections" :key="f.fault">
              <strong>{{ f.fault }}</strong>
              <p>{{ f.recovery }}</p>
            </li>
          </ul>
        </div>
      </div>
    </section>

    <!-- 2. Langfuse v4 Dataset 双层评测 -->
    <section v-else-if="activeTab === 'evals'" class="xray-content">
      <div class="env-strip mono">
        数据集：{{ XRAY_EVAL_COMPARISON.datasetName }} · 评分维度：status_match / tool_safety_and_match / grounded_reply_ok
      </div>

      <div class="eval-run-cards">
        <article
          v-for="(card, idx) in XRAY_EVAL_COMPARISON.summaryCards"
          :key="card.runName"
          class="eval-run-card"
          :class="{ best: idx === 2 }"
        >
          <div class="run-head">
            <code class="mono run-name">{{ card.runName }}</code>
            <span class="run-role">{{ card.role }}</span>
          </div>
          <div class="run-metrics tabular">
            <div><span>状态命中</span><strong>{{ card.statusMatch }}</strong></div>
            <div><span>工具安全与命中</span><strong>{{ card.toolSafety }}</strong></div>
            <div><span>事实逐字核对</span><strong>{{ card.groundedOk }}</strong></div>
          </div>
          <p class="run-note">{{ card.note }}</p>
        </article>
      </div>

      <div class="xray-card">
        <div class="card-head-row">
          <div>
            <h2>7 类核心评测样本逐项对比（脚本基线 vs qwen-plus 调优前后）</h2>
            <p class="muted">分值顺序：status_match / tool_safety_and_match / grounded_reply_ok</p>
          </div>
          <button
            type="button"
            class="btn-secondary"
            @click="emit('jump-chat', 'dating-multi')"
          >
            在 AI 助手回放修复后的约会检索
          </button>
        </div>

        <div class="table-wrap">
          <table class="data-table tabular">
            <thead>
              <tr>
                <th>样本 ID</th>
                <th>测试输入</th>
                <th>期望行为</th>
                <th>baseline-scripted</th>
                <th>qwen-plus-v1</th>
                <th>qwen-plus-v2</th>
                <th>工程诊断与改进</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="s in XRAY_EVAL_COMPARISON.samples"
                :key="s.id"
                :class="{ 'row-hi': s.highlightFix }"
              >
                <td><code class="mono">{{ s.id }}</code></td>
                <td>{{ s.input }}</td>
                <td>{{ s.expected }}</td>
                <td>{{ s.baseline }}</td>
                <td :class="{ 'warn-cell': s.highlightFix }">{{ s.v1 }}</td>
                <td class="ok-cell"><strong>{{ s.v2 }}</strong></td>
                <td class="insight-cell">{{ s.insight }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </section>

    <!-- 3. OpenTelemetry OTLP Trace 瀑布流 -->
    <section v-else class="xray-content">
      <div class="trace-picker">
        <button
          v-for="(t, idx) in XRAY_TRACES"
          :key="t.traceId"
          type="button"
          class="trace-pick-btn"
          :class="{ active: selectedTraceIdx === idx }"
          @click="selectedTraceIdx = idx"
        >
          <span class="trace-status-dot" :class="t.status.toLowerCase()"></span>
          <div>
            <strong>{{ t.title }}</strong>
            <div class="mono muted">Trace: {{ t.traceId.slice(0, 18) }}… · {{ t.totalMs }} ms</div>
          </div>
        </button>
      </div>

      <div class="xray-card">
        <div class="card-head-row">
          <div>
            <h2>{{ currentTrace.title }}</h2>
            <p class="mono muted">
              Trace ID: {{ currentTrace.traceId }} · Model: {{ currentTrace.model }} · Tokens: {{ currentTrace.tokens }}
            </p>
          </div>
          <span class="pill" :class="currentTrace.status === 'SUCCESS' ? 'ok' : 'warn'">
            {{ currentTrace.status }} · {{ currentTrace.totalMs }} ms
          </span>
        </div>

        <div class="waterfall">
          <div v-for="sp in currentTrace.spans" :key="sp.id" class="wf-row">
            <div class="wf-label" :style="{ paddingLeft: `${sp.depth * 18 + 8}px` }">
              <span class="span-kind" :class="sp.kind.toLowerCase()">{{ sp.kind }}</span>
              <code class="mono wf-name">{{ sp.name }}</code>
            </div>
            <div class="wf-bar-cell">
              <div class="wf-track">
                <div
                  class="wf-bar"
                  :class="[sp.kind.toLowerCase(), sp.status.toLowerCase()]"
                  :style="barStyle(sp, currentTrace.totalMs)"
                ></div>
              </div>
              <span class="wf-dur tabular mono">{{ sp.durationMs }} ms</span>
            </div>
            <div class="wf-attrs mono">{{ sp.attrs }}</div>
          </div>
        </div>
      </div>
    </section>
  </main>
</template>
