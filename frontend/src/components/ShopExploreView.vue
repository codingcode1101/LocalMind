<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue';
import {
  fetchSeckillOrderStatus,
  fetchShopDetail,
  fetchShopsByType,
  fetchShopTypes,
  fetchShopVouchers,
  searchShopsByName,
  submitSeckillOrder,
} from '../api/http.js';

const props = defineProps({
  isLoggedIn: { type: Boolean, default: false },
  token: { type: String, default: '' },
});

const emit = defineEmits(['ask-ai', 'require-login']);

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

function formatScore(score) {
  if (score == null) return '-';
  const num = Number(score);
  if (Number.isNaN(num)) return String(score);
  return num > 5 ? (num / 10).toFixed(1) : num.toFixed(1);
}

function formatYuan(fen) {
  if (fen == null) return '-';
  return (Number(fen) / 100).toFixed(2).replace(/\.00$/, '');
}

async function loadShopsByType(typeId) {
  activeTypeId.value = typeId;
  keyword.value = '';
  loadingList.value = true;
  listError.value = '';
  try {
    const res = await fetchShopsByType(typeId, 1);
    shops.value = Array.isArray(res?.data) ? res.data : [];
    if (shops.value.length > 0 && !selectedShop.value) {
      selectShop(shops.value[0]);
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
    const res = await searchShopsByName(keyword.value, 1);
    shops.value = Array.isArray(res?.data) ? res.data : [];
    if (shops.value.length > 0) {
      selectShop(shops.value[0]);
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
    const [detailRes, voucherRes] = await Promise.all([
      fetchShopDetail(shop.id),
      fetchShopVouchers(shop.id),
    ]);
    if (detailRes?.data) {
      selectedShop.value = detailRes.data;
    }
    vouchers.value = Array.isArray(voucherRes?.data) ? voucherRes.data : [];
  } catch (err) {
    detailError.value = err.message || '加载门店详情失败';
  } finally {
    loadingDetail.value = false;
  }
}

function pollOrderStatus(record) {
  let attempts = 0;
  const maxAttempts = 15;

  const tick = async () => {
    attempts += 1;
    try {
      const res = await fetchSeckillOrderStatus(record.orderId, props.token);
      const data = res?.data;
      const state = typeof data === 'string' ? data : data?.status || data?.state || 'PROCESSING';
      record.status = state;
      record.detail = typeof data === 'object' && data?.deliveryState
        ? `投递状态：${data.deliveryState}`
        : state === 'SUCCESS'
          ? 'RabbitMQ 消费落库成功'
          : state === 'FAILED'
            ? '下单失败，库存已核对'
            : '正在等待 RabbitMQ 异步落库...';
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

async function handleSeckill(voucher) {
  if (!props.isLoggedIn) {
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
    detail: '正在执行 Redis + Lua 原子预扣...',
  };
  seckillOrders.value.unshift(record);
  try {
    const res = await submitSeckillOrder(voucher.id, props.token);
    record.orderId = res.data;
    record.status = 'PROCESSING';
    record.detail = '预扣成功，正在轮询 RabbitMQ 异步落库状态...';
    pollOrderStatus(record);
  } catch (err) {
    record.status = 'FAILED';
    record.detail = err.message || '抢券失败';
  } finally {
    busyVoucherId.value = null;
  }
}

onMounted(async () => {
  try {
    const res = await fetchShopTypes();
    types.value = Array.isArray(res?.data) ? res.data : [];
    if (types.value.length > 0) {
      await loadShopsByType(types.value[0].id);
    } else {
      await handleSearch();
    }
  } catch (err) {
    listError.value = err.message || '初始化商铺分类失败';
  }
});

onBeforeUnmount(() => {
  for (const id of pollTimers) clearTimeout(id);
  pollTimers.clear();
});
</script>

<template>
  <div class="explore-shell">
    <section class="explore-main">
      <header class="explore-header">
        <div>
          <h1>商铺探索 & 秒杀券</h1>
          <p class="muted">对接 Redis Cache Aside 商铺查询与 RabbitMQ 异步秒杀状态追踪</p>
        </div>
        <form class="explore-search" @submit.prevent="handleSearch">
          <input
            v-model="keyword"
            type="text"
            placeholder="搜索商铺名称，如：103、寿司、火锅..."
          />
          <button type="submit" class="btn-primary">搜索</button>
        </form>
      </header>

      <div class="category-bar" v-if="types.length">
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
      <p v-else-if="loadingList" class="muted" style="padding: 12px 0">正在加载商铺数据...</p>
      <p v-else-if="shops.length === 0" class="muted" style="padding: 12px 0">暂无匹配商铺，换个关键词或分类试试。</p>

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
            <span class="score-badge">{{ formatScore(shop.score) }} 分</span>
          </div>
          <p class="shop-meta">
            人均 ¥{{ shop.avgPrice ?? '-' }} · {{ shop.area || '热门商圈' }}
          </p>
          <p class="shop-addr">{{ shop.address || '暂无地址信息' }}</p>
          <div class="shop-card-footer">
            <span class="muted">营业：{{ shop.openHours || '见门店' }}</span>
            <button
              type="button"
              class="btn-link"
              @click.stop="emit('ask-ai', `帮我看看 ${shop.name} 的探店评价、优缺点和可用优惠券`)"
            >
              问 AI →
            </button>
          </div>
        </article>
      </div>
    </section>

    <aside class="explore-detail">
      <template v-if="selectedShop">
        <div class="detail-head">
          <div>
            <span class="tag-pill">商铺 #{{ selectedShop.id }}</span>
            <h2>{{ selectedShop.name }}</h2>
          </div>
          <button
            type="button"
            class="btn-secondary"
            @click="emit('ask-ai', `帮我看看 ${selectedShop.name} 的探店评价、优缺点和可用优惠券`)"
          >
            让 AI 分析
          </button>
        </div>

        <div class="detail-meta-card">
          <div><span class="muted">评分：</span><strong>{{ formatScore(selectedShop.score) }} / 5</strong></div>
          <div><span class="muted">人均：</span><strong>¥{{ selectedShop.avgPrice ?? '-' }}</strong></div>
          <div><span class="muted">地址：</span>{{ selectedShop.address || '-' }}</div>
          <div><span class="muted">营业时间：</span>{{ selectedShop.openHours || '-' }}</div>
        </div>

        <section class="detail-block">
          <h3>门店优惠券与秒杀券</h3>
          <p v-if="detailError" class="error-text">{{ detailError }}</p>
          <p v-else-if="loadingDetail" class="muted">正在查询优惠券...</p>
          <p v-else-if="vouchers.length === 0" class="muted">该商铺当前暂无上架优惠券。</p>

          <div class="voucher-list">
            <div v-for="v in vouchers" :key="v.id" class="voucher-card">
              <div class="voucher-top">
                <span class="voucher-type" :class="{ seckill: v.type === 1 }">
                  {{ v.type === 1 ? '限时秒杀' : '普通代金券' }}
                </span>
                <span class="voucher-price">
                  ¥<strong>{{ formatYuan(v.payValue) }}</strong>
                  <del>¥{{ formatYuan(v.actualValue) }}</del>
                </span>
              </div>
              <div class="voucher-title">{{ v.title }}</div>
              <p v-if="v.subTitle" class="muted" style="margin: 2px 0 8px; font-size: 12px">{{ v.subTitle }}</p>
              <div class="voucher-actions">
                <span v-if="v.type === 1" class="muted">剩余库存：{{ v.stock ?? '-' }}</span>
                <span v-else class="muted">到店可用</span>
                <button
                  v-if="v.type === 1"
                  type="button"
                  class="btn-primary"
                  :disabled="busyVoucherId === v.id || (v.stock != null && v.stock <= 0)"
                  @click="handleSeckill(v)"
                >
                  {{ busyVoucherId === v.id ? '抢购中...' : (v.stock != null && v.stock <= 0 ? '已抢光' : '立即秒杀') }}
                </button>
              </div>
            </div>
          </div>
        </section>

        <section class="detail-block" v-if="seckillOrders.length > 0">
          <h3>异步秒杀订单追踪</h3>
          <div class="order-list">
            <div v-for="ord in seckillOrders" :key="ord.localId" class="order-item">
              <div class="order-top">
                <strong>{{ ord.title }}</strong>
                <span class="status-badge" :class="ord.status.toLowerCase()">{{ ord.status }}</span>
              </div>
              <div v-if="ord.orderId" class="mono" style="font-size: 11px; color: var(--muted)">
                Order ID: {{ ord.orderId }}
              </div>
              <div style="font-size: 12px; margin-top: 4px">{{ ord.detail }}</div>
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
