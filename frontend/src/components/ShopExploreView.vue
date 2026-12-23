<script setup>
import { onBeforeUnmount, onMounted, ref, watch } from 'vue';
import {
  fetchSeckillOrderStatus,
  fetchShopDetail,
  fetchShopsByType,
  fetchShopTypes,
  fetchShopVouchers,
  searchShopsByName,
  submitSeckillOrder,
} from '../api/http.js';
import { showcaseApi, showcaseState } from '../showcase/showcaseRuntime.js';

const props = defineProps({
  isLoggedIn: { type: Boolean, default: false },
  showcaseEnabled: { type: Boolean, default: true },
  token: { type: String, default: '' },
  resetSignal: { type: Number, default: 0 },
});

const emit = defineEmits(['ask-ai', 'require-login']);

const PIPELINE_STAGES = [
  'seckill.lua 预扣',
  'Outbox 批 Confirm',
  'Quorum 队列',
  'Savepoint 缩锁',
  'Manual ACK',
];

const FAULT_MODES = [
  { id: 'normal', label: '正常异步落库', hint: '走完整 5 阶段，扣减库存并写入 64 位订单' },
  { id: 'broker_down', label: '注入 Broker 断连', hint: '触发 NOT_SENT 待办保留 → 20s 版本租约自动补发恢复' },
  { id: 'sold_out', label: '注入 DB 库存耗尽', hint: '触发末尾 UPDATE 0 行 → 回滚 SAVEPOINT 并释放预扣占位' },
];

const types = ref([]);
const activeTypeId = ref(null);
const keyword = ref('');
const shops = ref([]);
const loadingList = ref(false);
const listError = ref('');

const selectedShop = ref(null);
const vouchers = ref([]);
const loadingDetail = ref(false);
const detailError = ref('');

const seckillOrders = ref([]);
const busyVoucherId = ref(null);
const pollTimers = new Set();

function clearTimers() {
  for (const id of pollTimers) clearTimeout(id);
  pollTimers.clear();
}

function formatScore(score) {
  if (score == null) return '-';
  const num = Number(score);
  if (Number.isNaN(num)) return String(score);
  return num > 5 ? (num / 10).toFixed(1) : num.toFixed(1);
}

function formatYuan(fen) {
  if (fen == null) return '-';
  return (Number(fen) / 100).toFixed(2).replace(/\.00$/, '').replace(/(\.\d)0$/, '$1');
}

async function loadShopsByType(typeId) {
  activeTypeId.value = typeId;
  keyword.value = '';
  loadingList.value = true;
  listError.value = '';
  try {
    const res = props.showcaseEnabled
      ? showcaseApi.getShopsByType(typeId)
      : await fetchShopsByType(typeId, 1);
    shops.value = Array.isArray(res?.data) ? res.data : [];
    if (shops.value.length > 0) {
      await selectShop(shops.value[0]);
    }
  } catch (err) {
    listError.value = err.message || '加载商铺失败';
    shops.value = [];
  } finally {
    loadingList.value = false;
  }
}

async function handleSearch() {
  loadingList.value = true;
  listError.value = '';
  activeTypeId.value = null;
  try {
    const res = props.showcaseEnabled
      ? showcaseApi.searchShops(keyword.value)
      : await searchShopsByName(keyword.value, 1);
    shops.value = Array.isArray(res?.data) ? res.data : [];
    if (shops.value.length > 0) {
      await selectShop(shops.value[0]);
    }
  } catch (err) {
    listError.value = err.message || '搜索商铺失败';
    shops.value = [];
  } finally {
    loadingList.value = false;
  }
}

async function selectShop(shop) {
  if (!shop?.id) return;
  selectedShop.value = shop;
  loadingDetail.value = true;
  detailError.value = '';
  vouchers.value = [];
  try {
    if (props.showcaseEnabled) {
      const detailRes = showcaseApi.getShopDetail(shop.id);
      const voucherRes = showcaseApi.getShopVouchers(shop.id);
      if (detailRes?.data) selectedShop.value = detailRes.data;
      vouchers.value = Array.isArray(voucherRes?.data) ? voucherRes.data : [];
    } else {
      const [detailRes, voucherRes] = await Promise.all([
        fetchShopDetail(shop.id),
        fetchShopVouchers(shop.id),
      ]);
      if (detailRes?.data) selectedShop.value = detailRes.data;
      vouchers.value = Array.isArray(voucherRes?.data) ? voucherRes.data : [];
    }
  } catch (err) {
    detailError.value = err.message || '加载门店详情失败';
  } finally {
    loadingDetail.value = false;
  }
}

function pollLiveOrderStatus(record) {
  let attempts = 0;
  const maxAttempts = 15;

  const tick = async () => {
    attempts += 1;
    try {
      const res = await fetchSeckillOrderStatus(record.orderId, props.token);
      const data = res?.data;
      const state = typeof data === 'string' ? data : data?.status || data?.state || 'PROCESSING';
      record.status = state;
      record.stageIndex = state === 'SUCCESS' || state === 'FAILED' ? 4 : 2;
      record.deliveryState = typeof data === 'object' ? data?.deliveryState || state : state;
      record.detail =
        state === 'SUCCESS'
          ? 'RabbitMQ 消费落库成功（MySQL 已提交并执行 Manual ACK）'
          : state === 'FAILED'
            ? '下单失败，任务行裁决与库存已核对'
            : '正在等待 RabbitMQ 消费者异步落库...';
      if (state === 'SUCCESS' || state === 'FAILED' || attempts >= maxAttempts) {
        if (state === 'SUCCESS' && selectedShop.value?.id) {
          selectShop(selectedShop.value);
        }
        return;
      }
    } catch (err) {
      record.detail = err.message || '状态轮询异常';
      if (attempts >= maxAttempts) return;
    }
    const id = setTimeout(() => {
      pollTimers.delete(id);
      tick();
    }, 600);
    pollTimers.add(id);
  };

  tick();
}

function runShowcaseTimeline(record, timeline) {
  for (const step of timeline) {
    const timerId = setTimeout(() => {
      pollTimers.delete(timerId);
      record.status = step.status;
      record.stageIndex = step.stageIndex;
      record.deliveryState = step.deliveryState;
      record.detail = step.detail;
      if ((step.status === 'SUCCESS' || step.status === 'FAILED') && selectedShop.value?.id) {
        const refreshed = showcaseApi.getShopVouchers(selectedShop.value.id);
        vouchers.value = Array.isArray(refreshed?.data) ? refreshed.data : vouchers.value;
      }
    }, step.delayMs);
    pollTimers.add(timerId);
  }
}

async function handleSeckill(voucher) {
  if (!props.showcaseEnabled && !props.isLoggedIn) {
    emit('require-login');
    return;
  }
  busyVoucherId.value = voucher.id;
  const record = {
    localId: `${Date.now()}-${voucher.id}`,
    voucherId: voucher.id,
    title: voucher.title,
    orderId: '',
    status: 'SUBMITTING',
    stageIndex: 0,
    deliveryState: 'LUA_PRE_DEDUCT',
    detail: '正在执行 Redis + seckill.lua 原子预扣与写入待投递索引...',
  };
  seckillOrders.value.unshift(record);

  try {
    if (props.showcaseEnabled) {
      const sim = showcaseApi.submitSeckill(voucher.id);
      record.orderId = sim.orderId;
      record.status = 'PROCESSING';
      record.stageIndex = 0;
      runShowcaseTimeline(record, sim.timeline);
    } else {
      const res = await submitSeckillOrder(voucher.id, props.token);
      record.orderId = res.data;
      record.status = 'PROCESSING';
      record.stageIndex = 1;
      record.detail = '预扣成功，正在轮询 RabbitMQ 异步落库状态...';
      pollLiveOrderStatus(record);
    }
  } catch (err) {
    record.status = 'FAILED';
    record.stageIndex = 0;
    record.deliveryState = 'REJECTED';
    record.detail = err.message || '抢券失败';
  } finally {
    busyVoucherId.value = null;
  }
}

async function initializeExplore() {
  clearTimers();
  try {
    const res = props.showcaseEnabled ? showcaseApi.getShopTypes() : await fetchShopTypes();
    types.value = Array.isArray(res?.data) ? res.data : [];
    if (types.value.length > 0) {
      await loadShopsByType(types.value[0].id);
    } else {
      await handleSearch();
    }
  } catch (err) {
    listError.value = err.message || '初始化商铺分类失败（若本地后端未启动，可切换顶部「静态演示」）';
  }
}

watch(
  () => [props.showcaseEnabled, props.resetSignal],
  () => {
    seckillOrders.value = [];
    initializeExplore();
  }
);

onMounted(() => {
  initializeExplore();
});

onBeforeUnmount(() => {
  clearTimers();
});
</script>

<template>
  <div class="explore-shell">
    <section class="explore-main">
      <header class="explore-header">
        <div>
          <h1>杭州商铺探索与高并发秒杀</h1>
          <p class="muted">
            Cache Aside 防穿透击穿 + 同事务 Outbox 删缓存 + Redis Lua → RabbitMQ Quorum → MySQL Savepoint 缩锁落库
          </p>
        </div>
        <form class="explore-search" @submit.prevent="handleSearch">
          <input
            v-model="keyword"
            type="text"
            placeholder="搜索商铺或商圈，如：103、寿司、远洋、火锅..."
          />
          <button type="submit" class="btn-primary">搜索</button>
        </form>
      </header>

      <div v-if="types.length" class="category-bar">
        <button
          v-for="t in types"
          :key="t.id"
          type="button"
          class="cat-pill"
          :class="{ active: activeTypeId === t.id }"
          @click="loadShopsByType(t.id)"
        >
          {{ t.name }}
        </button>
      </div>

      <p v-if="listError" class="error-text">{{ listError }}</p>
      <p v-else-if="loadingList" class="muted" style="padding: 12px 0">正在读取商铺缓存...</p>
      <p v-else-if="shops.length === 0" class="muted" style="padding: 12px 0">
        暂无匹配商铺，换个关键词或分类试试。
      </p>

      <div class="shop-grid">
        <article
          v-for="shop in shops"
          :key="shop.id"
          class="shop-card"
          :class="{ active: selectedShop?.id === shop.id }"
          @click="selectShop(shop)"
        >
          <div class="shop-card-top">
            <h3>{{ shop.name }}</h3>
            <span class="score-badge tabular">{{ formatScore(shop.score) }} 分</span>
          </div>
          <p class="shop-meta tabular">
            人均 ¥{{ shop.avgPrice ?? '-' }} · {{ shop.area || '热门商圈' }}
          </p>
          <p class="shop-addr">{{ shop.address || '暂无地址信息' }}</p>
          <div class="shop-card-footer">
            <span class="muted tabular">营业 {{ shop.openHours || '见门店' }}</span>
            <button
              type="button"
              class="btn-link"
              @click.stop="
                emit('ask-ai', `帮我看看 ${shop.name} 的探店评价、优缺点和可用优惠券`)
              "
            >
              交由 AI 核验
            </button>
          </div>
        </article>
      </div>
    </section>

    <aside class="explore-detail">
      <template v-if="selectedShop">
        <div class="detail-head">
          <div>
            <div class="detail-pills">
              <span class="tag-pill mono">商铺 #{{ selectedShop.id }}</span>
              <span v-if="selectedShop.cacheTag" class="cache-pill mono">
                {{ selectedShop.cacheTag }}
              </span>
            </div>
            <h2>{{ selectedShop.name }}</h2>
          </div>
          <button
            type="button"
            class="btn-secondary"
            @click="emit('ask-ai', `帮我看看 ${selectedShop.name} 的探店评价、优缺点和可用优惠券`)"
          >
            AI 探店分析
          </button>
        </div>

        <div class="detail-meta-card tabular">
          <div><span class="muted">评分：</span><strong>{{ formatScore(selectedShop.score) }} / 5</strong></div>
          <div><span class="muted">人均：</span><strong>¥{{ selectedShop.avgPrice ?? '-' }}</strong></div>
          <div><span class="muted">商圈：</span>{{ selectedShop.area || '-' }}</div>
          <div><span class="muted">营业：</span>{{ selectedShop.openHours || '-' }}</div>
          <div class="span-two"><span class="muted">地址：</span>{{ selectedShop.address || '-' }}</div>
        </div>

        <!-- 静态作品集专属：故障注入模拟器 -->
        <section v-if="showcaseEnabled" class="fault-simulator">
          <div class="fault-sim-head">
            <strong>秒杀故障注入模拟（对应 29 项容器测试）</strong>
          </div>
          <div class="fault-mode-btns">
            <button
              v-for="fm in FAULT_MODES"
              :key="fm.id"
              type="button"
              class="fault-btn"
              :class="{ active: showcaseState.faultMode === fm.id }"
              @click="showcaseState.faultMode = fm.id"
            >
              {{ fm.label }}
            </button>
          </div>
          <p class="fault-hint">
            {{ FAULT_MODES.find((m) => m.id === showcaseState.faultMode)?.hint }}
          </p>
        </section>

        <section class="detail-block">
          <h3>门店优惠券与限时秒杀券</h3>
          <p v-if="detailError" class="error-text">{{ detailError }}</p>
          <p v-else-if="loadingDetail" class="muted">正在查询优惠券...</p>
          <p v-else-if="vouchers.length === 0" class="muted">
            该商铺当前暂无上架优惠券（可切换 #1 103茶餐厅、#4 Mamala、#8 浅草屋寿司 或 #11 INLOVE KTV 体验秒杀）。
          </p>

          <div class="voucher-list">
            <div v-for="v in vouchers" :key="v.id" class="voucher-card">
              <div class="voucher-top">
                <span class="voucher-type" :class="{ seckill: v.type === 1 }">
                  {{ v.type === 1 ? '限时秒杀' : '普通代金券' }}
                </span>
                <span class="voucher-price tabular">
                  ¥<strong>{{ formatYuan(v.payValue) }}</strong>
                  <del>¥{{ formatYuan(v.actualValue) }}</del>
                </span>
              </div>
              <div class="voucher-title">{{ v.title }}</div>
              <p v-if="v.subTitle" class="muted" style="margin: 2px 0 8px; font-size: 12px">
                {{ v.subTitle }}
              </p>
              <div class="voucher-actions">
                <span v-if="v.type === 1" class="muted tabular">剩余库存：{{ v.stock ?? '-' }}</span>
                <span v-else class="muted">到店可用（无需秒杀）</span>
                <button
                  v-if="v.type === 1"
                  type="button"
                  class="btn-primary"
                  :disabled="busyVoucherId === v.id || (showcaseState.faultMode !== 'sold_out' && v.stock != null && v.stock <= 0)"
                  @click="handleSeckill(v)"
                >
                  {{
                    busyVoucherId === v.id
                      ? '预扣中...'
                      : showcaseState.faultMode !== 'sold_out' && v.stock != null && v.stock <= 0
                        ? '已抢光'
                        : '立即秒杀'
                  }}
                </button>
              </div>
            </div>
          </div>
        </section>

        <section v-if="seckillOrders.length > 0" class="detail-block">
          <h3>异步秒杀链路状态追踪</h3>
          <div class="order-list">
            <div v-for="ord in seckillOrders" :key="ord.localId" class="order-item">
              <div class="order-top">
                <strong>{{ ord.title }}</strong>
                <span class="status-badge" :class="ord.status.toLowerCase()">{{ ord.status }}</span>
              </div>
              <div v-if="ord.orderId" class="mono order-id-line">
                64-bit Order ID: {{ ord.orderId }}
                <span class="delivery-chip">{{ ord.deliveryState }}</span>
              </div>

              <div class="pipeline-dots">
                <span
                  v-for="(stName, idx) in PIPELINE_STAGES"
                  :key="stName"
                  class="pipe-step"
                  :class="{
                    done: idx <= (ord.stageIndex ?? 0) && ord.status !== 'FAILED',
                    fail: idx === (ord.stageIndex ?? 0) && ord.status === 'FAILED',
                  }"
                >
                  {{ stName }}
                </span>
              </div>

              <div class="order-detail-text">{{ ord.detail }}</div>
            </div>
          </div>
        </section>
      </template>

      <div v-else class="muted" style="padding: 24px 0">
        点击左侧任意商铺查看缓存详情与秒杀优惠券。
      </div>
    </aside>
  </div>
</template>
