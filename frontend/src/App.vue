<script setup>
import { nextTick, onMounted, ref, watch } from 'vue';
import ArchitectureModal from './components/ArchitectureModal.vue';
import AssistantMessageBody from './components/AssistantMessageBody.vue';
import EvidencePanel from './components/EvidencePanel.vue';
import LoginModal from './components/LoginModal.vue';
import SessionSidebar from './components/SessionSidebar.vue';
import ShopExploreView from './components/ShopExploreView.vue';
import ShowcaseTopbar from './components/ShowcaseTopbar.vue';
import XRayView from './components/XRayView.vue';
import { useAuth } from './composables/useAuth.js';
import { useChatSessions } from './composables/useChatSessions.js';
import { PRESET_AGENT_SCENARIOS } from './showcase/showcaseData.js';
import { resetShowcaseData, showcaseState } from './showcase/showcaseRuntime.js';

const auth = useAuth();
const activeView = ref(showcaseState.enabled ? 'chat' : 'explore'); // 'chat' | 'explore' | 'xray'
const archModalOpen = ref(showcaseState.enabled);
const loginModalOpen = ref(false);
const mobileViewport = ref(false);
const mobileInspectorOpen = ref(false);
const xrayTab = ref('benchmark');
const focusTraceId = ref('');
const resetSignal = ref(0);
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
  if (!showcaseState.enabled) {
    await auth.restoreSession();
  }
});

async function handleSend() {
  if (!showcaseState.enabled && !auth.isLoggedIn.value) {
    loginModalOpen.value = true;
    return;
  }
  const text = draft.value;
  if (!text.trim()) return;
  draft.value = '';
  const ok = await chat.sendMessage(text);
  if (!ok && !chat.streaming.value) {
    draft.value = text;
  }
}

async function triggerScenarioReplay(scenario) {
  if (!scenario || chat.streaming.value) return;
  activeView.value = 'chat';
  mobileInspectorOpen.value = false;
  if (!showcaseState.enabled) {
    draft.value = scenario.prompt;
    return;
  }
  if ((chat.activeSession.value?.messages.length || 0) > 0) {
    chat.createSession();
  }
  await nextTick();
  await chat.sendMessage(scenario.prompt);
}

function handleArchJump(target) {
  if (!target?.view) return;
  activeView.value = target.view;
  if (target.view === 'xray' && target.xrayTab) {
    xrayTab.value = target.xrayTab;
  }
  if (target.view === 'chat' && target.scenarioId) {
    const found = PRESET_AGENT_SCENARIOS.find((s) => s.id === target.scenarioId);
    if (found) {
      triggerScenarioReplay(found);
    }
  }
}

function handleInspectTrace(traceId) {
  focusTraceId.value = traceId;
  xrayTab.value = 'traces';
  activeView.value = 'xray';
  mobileInspectorOpen.value = false;
}

function handleResetDemo() {
  resetShowcaseData();
  chat.resetToShowcaseSeed();
  resetSignal.value += 1;
}

function handleToggleMode() {
  showcaseState.enabled = !showcaseState.enabled;
  if (showcaseState.enabled) {
    handleResetDemo();
  } else {
    auth.restoreSession();
    resetSignal.value += 1;
  }
}

function handleKeydown(event) {
  if (event.key === 'Enter' && !event.shiftKey) {
    event.preventDefault();
    handleSend();
  }
}

async function handleAskAiFromShop(promptText) {
  activeView.value = 'chat';
  if (showcaseState.enabled && !chat.streaming.value) {
    if ((chat.activeSession.value?.messages.length || 0) > 0) {
      chat.createSession();
    }
    await nextTick();
    await chat.sendMessage(promptText);
  } else {
    draft.value = promptText;
  }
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
  <div class="root-frame" :class="{ 'is-mobile-preview': mobileViewport }">
    <ShowcaseTopbar
      :showcase-enabled="showcaseState.enabled"
      :mobile-viewport="mobileViewport"
      @open-arch="archModalOpen = true"
      @toggle-viewport="mobileViewport = !mobileViewport"
      @reset-demo="handleResetDemo"
      @toggle-mode="handleToggleMode"
    />

    <div class="viewport-stage">
      <div
        class="app-shell"
        :class="{
          'wide-mode': activeView === 'explore' || activeView === 'xray',
          'mobile-shell': mobileViewport,
        }"
      >
        <SessionSidebar
          v-if="!mobileViewport"
          :sessions="chat.sessions.value"
          :active-local-id="chat.activeLocalId.value"
          :active-view="activeView"
          :streaming="chat.streaming.value"
          :is-logged-in="auth.isLoggedIn.value"
          :showcase-enabled="showcaseState.enabled"
          :user="auth.user.value"
          @create="chat.createSession"
          @select="(id) => { activeView = 'chat'; chat.selectSession(id); }"
          @remove="chat.removeSession"
          @switch-view="(v) => { activeView = v; }"
          @open-login="loginModalOpen = true"
          @logout="auth.logout"
          @open-arch="archModalOpen = true"
        />

        <!-- 视图 2：逛店秒杀 -->
        <ShopExploreView
          v-if="activeView === 'explore'"
          :is-logged-in="auth.isLoggedIn.value"
          :showcase-enabled="showcaseState.enabled"
          :token="auth.token.value"
          :reset-signal="resetSignal"
          @ask-ai="handleAskAiFromShop"
          @require-login="loginModalOpen = true"
        />

        <!-- 视图 3：运行透视与压测台 -->
        <XRayView
          v-else-if="activeView === 'xray'"
          :initial-tab="xrayTab"
          :focus-trace-id="focusTraceId"
          @jump-chat="(sid) => handleArchJump({ view: 'chat', scenarioId: sid })"
        />

        <!-- 视图 1：AI 助手 -->
        <template v-else>
          <main class="chat-pane">
            <header class="chat-header">
              <div>
                <h1>{{ chat.activeSession.value?.title || '新对话' }}</h1>
                <p class="muted">
                  Session:
                  <code class="mono">{{
                    chat.activeSession.value?.sessionId || '首次提问后自动生成'
                  }}</code>
                </p>
              </div>
              <div class="chat-header-actions">
                <button
                  v-if="mobileViewport"
                  type="button"
                  class="btn-secondary"
                  @click="mobileInspectorOpen = !mobileInspectorOpen"
                >
                  {{ mobileInspectorOpen ? '返回对话' : '核验与证据' }}
                </button>
                <button
                  v-if="!showcaseState.enabled && !auth.isLoggedIn.value"
                  type="button"
                  class="btn-secondary"
                  @click="loginModalOpen = true"
                >
                  请先登录
                </button>
              </div>
            </header>

            <!-- 典型工程场景流式回放芯片条 -->
            <div class="scenario-bar" aria-label="典型工程场景快捷回放">
              <span class="scenario-bar-label">实测场景回放：</span>
              <button
                v-for="sc in PRESET_AGENT_SCENARIOS"
                :key="sc.id"
                type="button"
                class="scenario-chip"
                :class="{
                  guard: sc.id === 'write-forbidden' || sc.id === 'hallucination-guard',
                }"
                :disabled="chat.streaming.value"
                @click="triggerScenarioReplay(sc)"
              >
                <span class="chip-badge">{{ sc.badge }}</span>
                <span>{{ sc.title }}</span>
              </button>
            </div>

            <div
              v-if="mobileViewport && mobileInspectorOpen"
              class="mobile-inspector-drawer"
            >
              <EvidencePanel
                :steps="chat.activeSession.value?.lastSteps || []"
                :evidence="chat.activeSession.value?.lastEvidence || []"
                :stats="chat.activeSession.value?.lastStats || null"
                :audit="chat.activeSession.value?.lastAudit || null"
                :streaming="chat.streaming.value"
                @inspect-trace="handleInspectTrace"
              />
            </div>

            <div
              v-else
              ref="messagesEl"
              class="message-stream"
              role="log"
              aria-live="polite"
            >
              <section
                v-if="chat.activeSession.value?.messages.length === 0"
                class="welcome-box"
              >
                <h2>输入本地生活需求，实时观察工具轨迹与事实核验</h2>
                <p class="muted">
                  LocalMind 通过 POST SSE 流式推送白名单工具执行状态，所有商铺价格、评分、券额与探店摘录均经服务端 GroundedReply 逐字核对。
                </p>
                <div class="example-grid">
                  <button
                    v-for="sc in PRESET_AGENT_SCENARIOS.slice(0, 4)"
                    :key="sc.id"
                    type="button"
                    class="example-card"
                    @click="triggerScenarioReplay(sc)"
                  >
                    <strong>{{ sc.title }}</strong>
                    <span>{{ sc.prompt }}</span>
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
                  <span>{{ msg.role === 'user' ? '用户请求' : 'LocalMind (GroundedReply 已核验)' }}</span>
                  <span v-if="msg.status === 'STREAMING'" class="typing-dot">SSE 流式输出中</span>
                  <span
                    v-else-if="msg.role === 'assistant' && msg.status && msg.status !== 'SUCCESS'"
                    class="pill warn"
                  >
                    {{ msg.status }}
                  </span>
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
                rows="2"
                maxlength="800"
                :disabled="chat.streaming.value"
                placeholder="输入问题（如：推荐火锅、找 100 元内 KTV、或测试“帮我直接下单”）..."
                @keydown="handleKeydown"
              />
              <div class="composer-bar">
                <span class="status-text tabular" role="status">
                  {{ chat.statusMessage.value || `${draft.length} / 800 字符` }}
                </span>
                <div class="composer-actions">
                  <button
                    v-if="chat.streaming.value"
                    type="button"
                    class="btn-danger"
                    @click="chat.stopStreaming"
                  >
                    中断 SSE 流
                  </button>
                  <button
                    type="submit"
                    class="btn-primary"
                    :disabled="chat.streaming.value || !draft.trim()"
                  >
                    发送请求
                  </button>
                </div>
              </div>
            </form>
          </main>

          <EvidencePanel
            v-if="!mobileViewport"
            :steps="chat.activeSession.value?.lastSteps || []"
            :evidence="chat.activeSession.value?.lastEvidence || []"
            :stats="chat.activeSession.value?.lastStats || null"
            :audit="chat.activeSession.value?.lastAudit || null"
            :streaming="chat.streaming.value"
            @inspect-trace="handleInspectTrace"
          />
        </template>

        <!-- 移动视口底部导航栏 -->
        <nav v-if="mobileViewport" class="mobile-bottom-nav">
          <button
            type="button"
            :class="{ active: activeView === 'chat' }"
            @click="activeView = 'chat'"
          >
            AI 助手
          </button>
          <button
            type="button"
            :class="{ active: activeView === 'explore' }"
            @click="activeView = 'explore'"
          >
            逛店秒杀
          </button>
          <button
            type="button"
            :class="{ active: activeView === 'xray' }"
            @click="activeView = 'xray'"
          >
            运行透视
          </button>
        </nav>
      </div>
    </div>

    <ArchitectureModal
      :open="archModalOpen"
      @close="archModalOpen = false"
      @jump="handleArchJump"
    />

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
