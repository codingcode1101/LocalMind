<script setup>
import { computed } from 'vue';

const props = defineProps({
  steps: { type: Array, default: () => [] },
  evidence: { type: Array, default: () => [] },
  stats: { type: Object, default: null },
  streaming: { type: Boolean, default: false },
});

const shops = computed(() => props.evidence.filter((item) => item?.kind === 'shop'));
const vouchers = computed(() => props.evidence.filter((item) => item?.kind === 'voucher'));
const reviews = computed(() => props.evidence.filter((item) => item?.kind === 'review'));

function badgeClass(status) {
  if (status === 'RUNNING') return 'running';
  if (status === 'OK') return 'ok';
  if (status === 'EMPTY') return 'empty';
  return 'warn';
}
</script>

<template>
  <aside class="inspector">
    <section class="panel-section">
      <div class="section-head">
        <h2>工具调用轨迹</h2>
        <span v-if="streaming" class="pill running">执行中</span>
      </div>

      <p v-if="steps.length === 0" class="muted empty-hint">
        发起提问后，这里会实时展示 Agent 的工具选择与执行状态。
      </p>

      <ol v-else class="step-list">
        <li v-for="step in steps" :key="step.key" class="step-item">
          <div class="step-main">
            <span class="step-index">步骤 {{ step.step }}</span>
            <span class="step-name">{{ step.label }}</span>
          </div>
          <span class="pill" :class="badgeClass(step.status)">{{ step.statusLabel }}</span>
        </li>
      </ol>
    </section>

    <section v-if="stats" class="panel-section">
      <div class="section-head">
        <h2>运行指标</h2>
        <span class="pill ok">{{ stats.status || 'DONE' }}</span>
      </div>
      <dl class="metrics-grid">
        <div>
          <dt>推理步数</dt>
          <dd>{{ stats.steps ?? '-' }}</dd>
        </div>
        <div>
          <dt>服务端耗时</dt>
          <dd>{{ stats.elapsedMs != null ? `${stats.elapsedMs} ms` : '-' }}</dd>
        </div>
        <div>
          <dt>输入 / 输出 Token</dt>
          <dd>
            {{ stats.inputTokens ?? '-' }} / {{ stats.outputTokens ?? '-' }}
          </dd>
        </div>
        <div>
          <dt>Trace ID</dt>
          <dd class="mono" :title="stats.traceId">{{ stats.traceId || '-' }}</dd>
        </div>
      </dl>
    </section>

    <section class="panel-section">
      <div class="section-head">
        <h2>结构化业务证据</h2>
        <span class="muted">{{ evidence.length }} 条</span>
      </div>

      <p v-if="evidence.length === 0" class="muted empty-hint">
        Agent 返回的商铺、优惠券与探店评论证据会以卡片形式展示在此处。
      </p>

      <div v-else class="evidence-stack">
        <article v-for="shop in shops" :key="`shop_${shop.shopId}`" class="fact-card">
          <div class="fact-head">
            <span class="fact-tag shop">商铺</span>
            <strong>{{ shop.name }}</strong>
          </div>
          <p class="fact-meta">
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
            <span class="fact-tag voucher">{{ voucher.seckill ? '秒杀券' : '优惠券' }}</span>
            <strong>{{ voucher.title }}</strong>
          </div>
          <p class="fact-meta">
            <span>实付 ¥{{ voucher.payYuan }}</span>
            <span>抵扣 ¥{{ voucher.valueYuan }}</span>
          </p>
          <p v-if="voucher.rules" class="fact-body">{{ voucher.rules }}</p>
          <p v-if="voucher.endsAt" class="fact-sub">截止：{{ voucher.endsAt }}</p>
        </article>

        <article v-for="review in reviews" :key="`review_${review.reviewId}`" class="fact-card">
          <div class="fact-head">
            <span class="fact-tag review">探店评价</span>
            <span class="fact-sub">{{ review.source || '用户笔记' }}</span>
          </div>
          <p class="fact-body">{{ review.text }}</p>
        </article>
      </div>
    </section>
  </aside>
</template>
