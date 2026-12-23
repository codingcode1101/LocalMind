<script setup>
import { SHOWCASE_META } from '../showcase/showcaseData.js';

defineProps({
  sessions: { type: Array, required: true },
  activeLocalId: { type: String, required: true },
  activeView: { type: String, default: 'chat' },
  streaming: { type: Boolean, default: false },
  isLoggedIn: { type: Boolean, default: false },
  showcaseEnabled: { type: Boolean, default: true },
  user: { type: Object, default: null },
});

const emit = defineEmits([
  'create',
  'select',
  'remove',
  'open-login',
  'logout',
  'switch-view',
  'open-arch',
]);

function formatTime(ts) {
  if (!ts) return '';
  const d = new Date(ts);
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}
</script>

<template>
  <aside class="sidebar">
    <div class="sidebar-top">
      <div class="brand-block">
        <span class="brand-mark">LM</span>
        <div>
          <strong class="brand-name">LocalMind</strong>
          <p class="brand-sub">Agent Harness & 秒杀一致性</p>
        </div>
      </div>

      <nav class="nav-stack" aria-label="主功能视图切换">
        <button
          type="button"
          class="nav-item"
          :class="{ active: activeView === 'chat' }"
          @click="emit('switch-view', 'chat')"
        >
          <span>AI 助手 · 事实核验</span>
          <span class="nav-tag">SSE</span>
        </button>
        <button
          type="button"
          class="nav-item"
          :class="{ active: activeView === 'explore' }"
          @click="emit('switch-view', 'explore')"
        >
          <span>逛店秒杀 · 异步追踪</span>
          <span class="nav-tag">MQ</span>
        </button>
        <button
          type="button"
          class="nav-item"
          :class="{ active: activeView === 'xray' }"
          @click="emit('switch-view', 'xray')"
        >
          <span>运行透视 · 锁剖析台</span>
          <span class="nav-tag accent">3,600单</span>
        </button>
      </nav>

      <button
        v-if="activeView === 'chat'"
        type="button"
        class="btn-primary full"
        :disabled="streaming"
        @click="emit('create')"
      >
        + 新建对话会话
      </button>
    </div>

    <div v-if="activeView === 'chat'" class="session-list" role="navigation" aria-label="会话列表">
      <div class="list-caption">Redis 4 轮窗口会话</div>
      <div
        v-for="item in sessions"
        :key="item.localId"
        class="session-item"
        :class="{ active: item.localId === activeLocalId, disabled: streaming }"
        @click="emit('select', item.localId)"
      >
        <div class="session-meta">
          <span class="session-title">{{ item.title }}</span>
          <span class="session-time tabular">{{ formatTime(item.updatedAt) }}</span>
        </div>
        <button
          type="button"
          class="delete-btn"
          title="删除会话"
          :disabled="streaming"
          @click.stop="emit('remove', item.localId)"
        >
          ×
        </button>
      </div>
    </div>

    <div v-else class="sidebar-guide">
      <div class="guide-box">
        <strong>{{ activeView === 'explore' ? '秒杀与缓存验证指南' : '工程实证看点' }}</strong>
        <p v-if="activeView === 'explore'">
          点击任意门店可查看 Cache Aside 缓存状态与秒杀券；右侧支持切换「Broker 断连补发」与「库存耗尽 Savepoint 回滚」故障注入。
        </p>
        <p v-else>
          对照查看 MySQL Performance Schema 热行锁重排（-81.6%）、Langfuse v4 qwen-plus 调优前后对比与 OTLP Span 瀑布流。
        </p>
        <button type="button" class="btn-secondary full" @click="emit('open-arch')">
          查看系统架构图
        </button>
      </div>
    </div>

    <footer class="sidebar-footer">
      <div v-if="showcaseEnabled" class="user-card">
        <div class="user-info">
          <span class="avatar">鱼</span>
          <div>
            <div class="user-name">{{ SHOWCASE_META.demoUser.nickName }}</div>
            <div class="user-sub mono">MVC Context ID: {{ SHOWCASE_META.demoUser.id }}</div>
          </div>
        </div>
        <span class="pill ok">免登演示</span>
      </div>

      <div v-else-if="isLoggedIn" class="user-card">
        <div class="user-info">
          <span class="avatar">{{ (user?.nickName || 'U').slice(0, 1).toUpperCase() }}</span>
          <div>
            <div class="user-name">{{ user?.nickName || '已登录用户' }}</div>
            <div class="user-sub mono">ID: {{ user?.id ?? '-' }}</div>
          </div>
        </div>
        <button type="button" class="btn-ghost" :disabled="streaming" @click="emit('logout')">
          退出
        </button>
      </div>

      <button v-else type="button" class="btn-secondary full" @click="emit('open-login')">
        登录本地后端 / 填 Token
      </button>
    </footer>
  </aside>
</template>
