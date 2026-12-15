<script setup>
defineProps({
  sessions: { type: Array, required: true },
  activeLocalId: { type: String, required: true },
  activeView: { type: String, default: 'chat' },
  streaming: { type: Boolean, default: false },
  isLoggedIn: { type: Boolean, default: false },
  user: { type: Object, default: null },
});

const emit = defineEmits(['create', 'select', 'remove', 'open-login', 'logout', 'switch-view']);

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
        <span class="brand-dot"></span>
        <div>
          <strong class="brand-name">LocalMind</strong>
          <p class="brand-sub">本地生活 AI Agent</p>
        </div>
      </div>

      <div class="view-switch" role="tablist" aria-label="主视图切换">
        <button
          type="button"
          class="view-tab"
          :class="{ active: activeView === 'chat' }"
          @click="emit('switch-view', 'chat')"
        >
          AI 助手
        </button>
        <button
          type="button"
          class="view-tab"
          :class="{ active: activeView === 'explore' }"
          @click="emit('switch-view', 'explore')"
        >
          逛店秒杀
        </button>
      </div>

      <button
        v-if="activeView === 'chat'"
        type="button"
        class="btn-primary full"
        :disabled="streaming"
        @click="emit('create')"
      >
        + 新建会话
      </button>
    </div>

    <div class="session-list" role="navigation" aria-label="会话列表">
      <div
        v-for="item in sessions"
        :key="item.localId"
        class="session-item"
        :class="{ active: item.localId === activeLocalId, disabled: streaming }"
        @click="emit('select', item.localId)"
      >
        <div class="session-meta">
          <span class="session-title">{{ item.title }}</span>
          <span class="session-time">{{ formatTime(item.updatedAt) }}</span>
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

    <footer class="sidebar-footer">
      <div v-if="isLoggedIn" class="user-card">
        <div class="user-info">
          <span class="avatar">{{ (user?.nickName || 'U').slice(0, 1).toUpperCase() }}</span>
          <div>
            <div class="user-name">{{ user?.nickName || '已登录用户' }}</div>
            <div class="user-sub">ID: {{ user?.id ?? '-' }}</div>
          </div>
        </div>
        <button type="button" class="btn-ghost" :disabled="streaming" @click="emit('logout')">
          退出
        </button>
      </div>
      <button v-else type="button" class="btn-secondary full" @click="emit('open-login')">
        登录 / 填写 Token
      </button>
    </footer>
  </aside>
</template>
