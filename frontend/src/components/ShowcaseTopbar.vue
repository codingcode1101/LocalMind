<script setup>
import { SHOWCASE_META } from '../showcase/showcaseData.js';

defineProps({
  showcaseEnabled: { type: Boolean, default: true },
  mobileViewport: { type: Boolean, default: false },
});

const emit = defineEmits(['open-arch', 'toggle-viewport', 'reset-demo', 'toggle-mode']);
</script>

<template>
  <header class="showcase-topbar">
    <div class="topbar-left">
      <span class="mode-pill" :class="showcaseEnabled ? 'static' : 'live'">
        <span class="mode-dot"></span>
        {{ showcaseEnabled ? '静态作品集演示' : '本地后端联调' }}
      </span>
      <span class="topbar-note">
        {{
          showcaseEnabled
            ? '免登录 · 走真实 ReadableStream SSE 帧解析 · 预置 qwen-plus 轨迹与 3,600 单压测实证'
            : '当前直连本地 127.0.0.1:8081 Spring Boot + MySQL + Redis + RabbitMQ'
        }}
      </span>
    </div>

    <div class="topbar-actions">
      <button type="button" class="top-btn primary" @click="emit('open-arch')">
        架构与压测导览
      </button>
      <button
        type="button"
        class="top-btn"
        :class="{ active: mobileViewport }"
        @click="emit('toggle-viewport')"
      >
        {{ mobileViewport ? '返回桌面视口' : '手机视口预览' }}
      </button>
      <button
        v-if="showcaseEnabled"
        type="button"
        class="top-btn"
        @click="emit('reset-demo')"
      >
        重置演示数据
      </button>
      <button
        type="button"
        class="top-btn subtle"
        :title="showcaseEnabled ? '切换为请求本地 8081 后端' : '切换为纯静态离线作品集模式'"
        @click="emit('toggle-mode')"
      >
        {{ showcaseEnabled ? '切至本地后端' : '切至静态演示' }}
      </button>
      <a
        class="top-btn link"
        :href="SHOWCASE_META.repoUrl"
        target="_blank"
        rel="noopener noreferrer"
      >
        GitHub 源码 ↗
      </a>
    </div>
  </header>
</template>
