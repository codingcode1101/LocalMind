<script setup>
import { computed } from 'vue';
import { parseAssistantReply } from '../utils/replyFormatter.js';

const props = defineProps({
  text: { type: String, default: '' },
  streaming: { type: Boolean, default: false },
});

const parsed = computed(() => parseAssistantReply(props.text));
</script>

<template>
  <div class="reply-rich">
    <p v-if="!text && streaming" class="reply-loading">正在调用业务工具并核对数据库事实...</p>

    <template v-else>
      <p v-for="(line, i) in parsed.intro" :key="`intro-${i}`" class="reply-intro">
        {{ line }}
      </p>

      <div v-if="parsed.shops.length > 0" class="reply-shop-list">
        <div v-for="shop in parsed.shops" :key="`shop-${shop.index}-${shop.name}`" class="reply-shop-item">
          <div class="reply-shop-head">
            <span class="reply-shop-rank">{{ shop.index }}</span>
            <strong class="reply-shop-name">{{ shop.name }}</strong>
            <div class="reply-shop-badges">
              <span v-if="shop.rating" class="reply-badge rating">{{ shop.rating }}</span>
              <span v-if="shop.price" class="reply-badge price">{{ shop.price }}</span>
            </div>
          </div>

          <div v-if="shop.address || shop.hours" class="reply-shop-meta">
            <span v-if="shop.address">地址：{{ shop.address }}</span>
            <span v-if="shop.hours">营业：{{ shop.hours }}</span>
          </div>

          <div v-for="(v, vi) in shop.vouchers" :key="`v-${vi}`" class="reply-voucher-line">
            {{ v }}
          </div>

          <blockquote v-for="(q, qi) in shop.quotes" :key="`q-${qi}`" class="reply-quote">
            {{ q }}
          </blockquote>

          <div v-for="(n, ni) in shop.notices" :key="`n-${ni}`" class="reply-notice-line">
            {{ n }}
          </div>
        </div>
      </div>
    </template>
  </div>
</template>
