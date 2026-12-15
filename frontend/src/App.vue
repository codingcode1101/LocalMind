<script setup>
import { nextTick, onMounted, ref, watch } from 'vue';
import AssistantMessageBody from './components/AssistantMessageBody.vue';
import EvidencePanel from './components/EvidencePanel.vue';
import LoginModal from './components/LoginModal.vue';
import SessionSidebar from './components/SessionSidebar.vue';
import ShopExploreView from './components/ShopExploreView.vue';
import { useAuth } from './composables/useAuth.js';
import { useChatSessions } from './composables/useChatSessions.js';

const EXAMPLES = [
  '找一家人均 100 元以内、评分较高的日料店',
  '推荐一家适合约会且有可用优惠券的餐厅',
  '看看 103 茶餐厅的探店笔记，帮我整理优缺点',
];

const auth = useAuth();
const activeView = ref('explore'); // 'explore' | 'chat'
const loginModalOpen = ref(false);
const draft = ref('');
const messagesEl = ref(null);

const chat = useChatSessions({
  token: auth.token,
  onUnauthorized() {
    auth.clearAuthState();
    loginModalOpen.value = true;
  },
});

function scrollToBottom() {
  nextTick(() => {
    if (messagesEl.value) {
      messagesEl.value.scrollTop = messagesEl.value.scrollHeight;
    }
  });
}

watch(
  () => chat.activeSession.value?.messages.map((m) => m.text).join('|'),
  () => scrollToBottom()
);

onMounted(async () => {
  await auth.restoreSession();
});

async function handleSend() {
  if (!auth.isLoggedIn.value) {
    loginModalOpen.value = true;
    return;
  }
  const text = draft.value;
  if (!text.trim()) return;
  draft.value = '';
  const ok = await chat.sendMessage(text);
  if (!ok && !chat.streaming.value) {
    // 失败时保留用户输入便于修改重试
    draft.value = text;
  }
}

function handleKeydown(event) {
  if (event.key === 'Enter' && !event.shiftKey) {
    event.preventDefault();
    handleSend();
  }
}

function useExample(example) {
  draft.value = example;
}

function handleAskAiFromShop(promptText) {
  activeView.value = 'chat';
  draft.value = promptText;
}

async function handleRequestCode(phone, done) {
  try {
    await auth.requestCode(phone);
    done(true);
  } catch (err) {
    done(false, err.message);
  }
}

async function handleLoginSms({ phone, code }) {
  const ok = await auth.loginBySms(phone, code);
  if (ok) loginModalOpen.value = false;
}

async function handleLoginToken(rawToken) {
  const ok = await auth.loginByToken(rawToken);
  if (ok) loginModalOpen.value = false;
}
</script>

<template>
  <div class="app-shell" :class="{ 'explore-mode': activeView === 'explore' }">
    <SessionSidebar
      :sessions="chat.sessions.value"
      :active-local-id="chat.activeLocalId.value"
      :active-view="activeView"
      :streaming="chat.streaming.value"
      :is-logged-in="auth.isLoggedIn.value"
      :user="auth.user.value"
      @create="chat.createSession"
      @select="(id) => { activeView = 'chat'; chat.selectSession(id); }"
      @remove="chat.removeSession"
      @switch-view="(v) => { activeView = v; }"
      @open-login="loginModalOpen = true"
      @logout="auth.logout"
    />

    <ShopExploreView
      v-if="activeView === 'explore'"
      :is-logged-in="auth.isLoggedIn.value"
      :token="auth.token.value"
      @ask-ai="handleAskAiFromShop"
      @require-login="loginModalOpen = true"
    />

    <template v-else>
      <main class="chat-pane">
      <header class="chat-header">
        <div>
          <h1>{{ chat.activeSession.value?.title || '新对话' }}</h1>
          <p class="muted">
            Session:
            <code class="mono">{{ chat.activeSession.value?.sessionId || '首次提问后自动生成' }}</code>
          </p>
        </div>
        <button
          v-if="!auth.isLoggedIn.value"
          type="button"
          class="btn-secondary"
          @click="loginModalOpen = true"
        >
          请先登录
        </button>
      </header>

      <div ref="messagesEl" class="message-stream" role="log" aria-live="polite">
        <section v-if="chat.activeSession.value?.messages.length === 0" class="welcome-box">
          <h2>今天想去哪儿逛逛？</h2>
          <p class="muted">
            直接用自然语言提问，LocalMind 会通过 SSE 流式返回推理步骤、商铺数据、探店笔记与可用优惠券。
          </p>
          <div class="example-grid">
            <button
              v-for="example in EXAMPLES"
              :key="example"
              type="button"
              class="example-card"
              @click="useExample(example)"
            >
              {{ example }}
            </button>
          </div>
        </section>

        <article
          v-for="msg in chat.activeSession.value?.messages || []"
          :key="msg.id"
          class="bubble"
          :class="msg.role"
        >
          <div class="bubble-role">
            {{ msg.role === 'user' ? '你' : 'LocalMind' }}
            <span v-if="msg.status === 'STREAMING'" class="typing-dot">生成中</span>
          </div>
          <div v-if="msg.role === 'user'" class="bubble-text">{{ msg.text }}</div>
          <AssistantMessageBody
            v-else
            :text="msg.text"
            :streaming="msg.status === 'STREAMING'"
          />
        </article>
      </div>

      <form class="composer" @submit.prevent="handleSend">
        <textarea
          v-model="draft"
          rows="3"
          maxlength="800"
          :disabled="chat.streaming.value"
          placeholder="输入你的问题（Enter 发送，Shift + Enter 换行），最多 800 字..."
          @keydown="handleKeydown"
        />
        <div class="composer-bar">
          <span class="status-text" role="status">
            {{ chat.statusMessage.value || `${draft.length} / 800` }}
          </span>
          <div class="composer-actions">
            <button
              v-if="chat.streaming.value"
              type="button"
              class="btn-danger"
              @click="chat.stopStreaming"
            >
              停止生成
            </button>
            <button
              type="submit"
              class="btn-primary"
              :disabled="chat.streaming.value || !draft.trim()"
            >
              发送
            </button>
          </div>
        </div>
      </form>
    </main>

      <EvidencePanel
        :steps="chat.activeSession.value?.lastSteps || []"
        :evidence="chat.activeSession.value?.lastEvidence || []"
        :stats="chat.activeSession.value?.lastStats || null"
        :streaming="chat.streaming.value"
      />
    </template>

    <LoginModal
      :open="loginModalOpen"
      :loading="auth.authLoading.value"
      :error="auth.authError.value"
      @close="loginModalOpen = false"
      @request-code="handleRequestCode"
      @login-sms="handleLoginSms"
      @login-token="handleLoginToken"
    />
  </div>
</template>
