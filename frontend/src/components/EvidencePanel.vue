<script setup>
import { computed, ref } from 'vue';

const props = defineProps({
  steps: { type: Array, default: () => [] },
  evidence: { type: Array, default: () => [] },
  stats: { type: Object, default: null },
  audit: { type: Object, default: null },
  streaming: { type: Boolean, default: false },
});

const emit = defineEmits(['inspect-trace']);

const activePanelTab = ref('trace'); // 'trace' | 'grounding'

const shops = computed(() => props.evidence.filter((item) => item?.kind === 'shop'));
const vouchers = computed(() => props.evidence.filter((item) => item?.kind === 'voucher'));
const reviews = computed(() => props.evidence.filter((item) => item?.kind === 'review'));

function badgeClass(status) {
  if (status === 'RUNNING') return 'running';
  if (status === 'OK' || status === 'SUCCESS') return 'ok';
  if (status === 'EMPTY' || status === 'NO_RESULTS') return 'empty';
  if (status === 'FORBIDDEN' || status === 'TOOL_ERROR') return 'danger';
  return 'warn';
}
</script>

<template>
  <aside class="inspector">
    <div class="inspector-tabs" role="tablist">
      <button
        type="button"
        class="insp-tab"
        :class="{ active: activePanelTab === 'trace' }"
        @click="activePanelTab = 'trace'"
      >
        轨迹与业务证据
      </button>
      <button
        type="button"
        class="insp-tab"
        :class="{ active: activePanelTab === 'grounding' }"
        @click="activePanelTab = 'grounding'"
      >
        GroundedReply 核验
        <span
          v-if="audit?.groundingAudit?.invalidPlan"
          class="insp-dot warn"
          title="检测到模型幻觉并已拦截降级"
        ></span>
      </button>
    </div>

    <template v-if="activePanelTab === 'trace'">
      <section class="panel-section">
        <div class="section-head">
          <h2>工具调用轨迹</h2>
          <span v-if="streaming" class="pill running">SSE 接收中</span>
          <span v-else-if="steps.length" class="muted tabular">{{ steps.length }} 次调用</span>
        </div>

        <p v-if="steps.length === 0" class="muted empty-hint">
          发起提问或点击上方场景卡片后，这里会实时展示 AgentLoop 的白名单工具调用状态。
        </p>

        <ol v-else class="step-list">
          <li v-for="step in steps" :key="step.key" class="step-item">
            <div class="step-main">
              <span class="step-index tabular">#{{ step.step }}</span>
              <span class="step-name">{{ step.label }}</span>
            </div>
            <span class="pill" :class="badgeClass(step.status)">{{ step.statusLabel }}</span>
          </li>
        </ol>
      </section>

      <section v-if="stats" class="panel-section">
        <div class="section-head">
          <h2>运行指标</h2>
          <span class="pill" :class="badgeClass(stats.status)">{{ stats.status || 'DONE' }}</span>
        </div>
        <dl class="metrics-grid tabular">
          <div>
            <dt>推理步数 (上限 5)</dt>
            <dd>{{ stats.steps ?? '-' }}</dd>
          </div>
          <div>
            <dt>服务端耗时</dt>
            <dd>{{ stats.elapsedMs != null ? `${stats.elapsedMs} ms` : '-' }}</dd>
          </div>
          <div>
            <dt>输入 / 输出 Token</dt>
            <dd>{{ stats.inputTokens ?? '-' }} / {{ stats.outputTokens ?? '-' }}</dd>
          </div>
          <div>
            <dt>OTLP Trace ID</dt>
            <dd class="mono" :title="stats.traceId">{{ stats.traceId || '-' }}</dd>
          </div>
        </dl>
        <button
          v-if="stats.traceId"
          type="button"
          class="btn-secondary full trace-jump-btn"
          @click="emit('inspect-trace', stats.traceId)"
        >
          在运行透视台查看 Span 瀑布流
        </button>
      </section>

      <section class="panel-section">
        <div class="section-head">
          <h2>结构化业务证据</h2>
          <span class="muted tabular">{{ evidence.length }} 条</span>
        </div>

        <p v-if="evidence.length === 0" class="muted empty-hint">
          仅经 Java 服务端核实过的商铺、生效优惠券与逐字探店评价才会生成证据卡。
        </p>

        <div v-else class="evidence-stack">
          <article v-for="shop in shops" :key="`shop_${shop.shopId}`" class="fact-card">
            <div class="fact-head">
              <span class="fact-tag shop">商铺 #{{ shop.shopId }}</span>
              <strong>{{ shop.name }}</strong>
            </div>
            <p class="fact-meta tabular">
              <span v-if="shop.rating != null">评分 {{ shop.rating }}</span>
              <span v-if="shop.averagePriceYuan != null">人均 ¥{{ shop.averagePriceYuan }}</span>
              <span v-if="shop.area">{{ shop.area }}</span>
            </p>
            <p v-if="shop.address" class="fact-body">{{ shop.address }}</p>
            <p v-if="shop.hours" class="fact-sub">营业时间：{{ shop.hours }}</p>
          </article>

          <article
            v-for="voucher in vouchers"
            :key="`voucher_${voucher.voucherId}`"
            class="fact-card"
          >
            <div class="fact-head">
              <span class="fact-tag voucher">{{ voucher.seckill ? '秒杀券' : '普通券' }}</span>
              <strong>{{ voucher.title }}</strong>
            </div>
            <p class="fact-meta tabular">
              <span>实付 ¥{{ voucher.payYuan }}</span>
              <span>抵扣 ¥{{ voucher.valueYuan }}</span>
            </p>
            <p v-if="voucher.rules" class="fact-body">{{ voucher.rules }}</p>
            <p v-if="voucher.endsAt" class="fact-sub">截止：{{ voucher.endsAt }}</p>
          </article>

          <article v-for="review in reviews" :key="`review_${review.reviewId}`" class="fact-card">
            <div class="fact-head">
              <span class="fact-tag review">原文摘录</span>
              <span class="fact-sub">{{ review.source || '用户笔记' }}</span>
            </div>
            <p class="fact-body">“{{ review.text }}”</p>
          </article>
        </div>
      </section>
    </template>

    <!-- Tab 2: GroundedReply 逐字核验与工具入参透视 -->
    <template v-else>
      <section v-if="!audit" class="panel-section">
        <p class="muted empty-hint">
          静态作品集模式下发起或选择任一场景，即可在此查看模型原始 JSON 提案与 Java GroundedReply 逐字核验细节。
        </p>
      </section>

      <template v-else>
        <section class="panel-section">
          <div class="section-head">
            <h2>GroundedReply 裁决结论</h2>
            <span
              class="pill"
              :class="audit.groundingAudit?.invalidPlan ? 'warn' : badgeClass(audit.status)"
            >
              {{ audit.status }}
            </span>
          </div>
          <p class="verdict-banner" :class="{ warn: audit.groundingAudit?.invalidPlan }">
            {{ audit.groundingAudit?.verdict }}
          </p>

          <ul class="audit-check-list">
            <li
              v-for="(chk, idx) in audit.groundingAudit?.checks || []"
              :key="idx"
              class="audit-check-item"
            >
              <span class="chk-icon" :class="chk.ok ? 'ok' : 'drop'">
                {{ chk.ok ? '✓' : '✕' }}
              </span>
              <div>
                <strong>{{ chk.label }}</strong>
                <p>{{ chk.detail }}</p>
              </div>
            </li>
          </ul>
        </section>

        <section class="panel-section">
          <div class="section-head">
            <h2>模型原始 JSON 提案</h2>
            <span class="muted">不含价格数值</span>
          </div>
          <pre class="code-preview mono">{{ audit.rawModelPlan }}</pre>
          <p class="muted" style="margin: 8px 0 0; line-height: 1.45">
            说明：价格、评分与券额禁止由模型自由生成，全部由 Java 读取 MySQL 强类型字段渲染。
          </p>
        </section>

        <section class="panel-section">
          <div class="section-head">
            <h2>工具参数与数据库观测</h2>
          </div>
          <div class="tool-detail-list">
            <div v-for="(tc, idx) in audit.toolCalls" :key="idx" class="tool-detail-card">
              <div class="tool-detail-top">
                <code class="mono">{{ tc.tool }}</code>
                <span class="pill" :class="badgeClass(tc.status)">
                  {{ tc.status }} · {{ tc.durationMs }}ms
                </span>
              </div>
              <code class="mono tool-args">{{ JSON.stringify(tc.args) }}</code>
              <p>{{ tc.summary }}</p>
            </div>
          </div>
        </section>
      </template>
    </template>
  </aside>
</template>
