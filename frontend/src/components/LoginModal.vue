<script setup>
import { onBeforeUnmount, ref, watch } from 'vue';

const props = defineProps({
  open: { type: Boolean, default: false },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
});

const emit = defineEmits(['close', 'request-code', 'login-sms', 'login-token']);

const mode = ref('sms'); // 'sms' | 'token'
const phone = ref('');
const code = ref('');
const rawToken = ref('');
const localNotice = ref('');
const countdown = ref(0);
let timerId = null;

function startCountdown() {
  countdown.value = 60;
  clearInterval(timerId);
  timerId = setInterval(() => {
    countdown.value -= 1;
    if (countdown.value <= 0) {
      clearInterval(timerId);
      timerId = null;
    }
  }, 1000);
}

async function handleSendCode() {
  localNotice.value = '';
  if (!/^1\d{10}$/.test(phone.value.trim())) {
    localNotice.value = '请输入 11 位手机号。';
    return;
  }
  emit('request-code', phone.value.trim(), (ok, msg) => {
    if (ok) {
      localNotice.value = '验证码已发送（本地开发可在后端控制台日志查看）。';
      startCountdown();
    } else {
      localNotice.value = msg || '发送验证码失败。';
    }
  });
}

function handleSubmitSms() {
  localNotice.value = '';
  if (!phone.value.trim() || !code.value.trim()) {
    localNotice.value = '请填写手机号和验证码。';
    return;
  }
  emit('login-sms', { phone: phone.value.trim(), code: code.value.trim() });
}

function handleSubmitToken() {
  localNotice.value = '';
  if (!rawToken.value.trim()) {
    localNotice.value = '请粘贴后端颁发的登录 Token。';
    return;
  }
  emit('login-token', rawToken.value.trim());
}

function resetForm() {
  phone.value = '';
  code.value = '';
  rawToken.value = '';
  localNotice.value = '';
  countdown.value = 0;
  if (timerId) {
    clearInterval(timerId);
    timerId = null;
  }
}

watch(
  () => props.open,
  (isOpen) => {
    if (!isOpen) {
      resetForm();
    }
  }
);

onBeforeUnmount(() => {
  if (timerId) clearInterval(timerId);
});
</script>

<template>
  <div v-if="open" class="modal-backdrop" @click.self="emit('close')">
    <div class="modal-card" role="dialog" aria-modal="true" aria-labelledby="login-title">
      <header class="modal-header">
        <div>
          <h2 id="login-title">登录 LocalMind</h2>
          <p class="muted">登录后可通过 Authorization Token 访问 Agent 流式对话。</p>
        </div>
        <button type="button" class="icon-btn" aria-label="关闭" @click="emit('close')">×</button>
      </header>

      <div class="tab-bar">
        <button
          type="button"
          class="tab-btn"
          :class="{ active: mode === 'sms' }"
          @click="mode = 'sms'"
        >
          手机验证码登录
        </button>
        <button
          type="button"
          class="tab-btn"
          :class="{ active: mode === 'token' }"
          @click="mode = 'token'"
        >
          调试直填 Token
        </button>
      </div>

      <form v-if="mode === 'sms'" class="auth-form" @submit.prevent="handleSubmitSms">
        <label class="field">
          <span>手机号</span>
          <input
            v-model="phone"
            type="tel"
            maxlength="11"
            placeholder="例如 13800138000"
            autocomplete="off"
          />
        </label>

        <label class="field">
          <span>验证码</span>
          <div class="inline-row">
            <input
              v-model="code"
              type="text"
              maxlength="6"
              placeholder="6 位验证码"
              autocomplete="one-time-code"
            />
            <button
              type="button"
              class="btn-secondary"
              :disabled="loading || countdown > 0"
              @click="handleSendCode"
            >
              {{ countdown > 0 ? `${countdown}s 后重试` : '获取验证码' }}
            </button>
          </div>
        </label>

        <button type="submit" class="btn-primary full" :disabled="loading">
          {{ loading ? '登录中...' : '登录' }}
        </button>
      </form>

      <form v-else class="auth-form" @submit.prevent="handleSubmitToken">
        <label class="field">
          <span>Redis 登录 Token</span>
          <input
            v-model="rawToken"
            type="password"
            maxlength="128"
            placeholder="粘贴 /user/login 返回的原始 Token"
            autocomplete="off"
          />
        </label>
        <p class="hint">
          会调用 <code>GET /api/user/me</code> 校验 Token 有效性并自动持久化到 localStorage。
        </p>
        <button type="submit" class="btn-primary full" :disabled="loading">
          {{ loading ? '校验中...' : '校验并登录' }}
        </button>
      </form>

      <p v-if="localNotice" class="notice">{{ localNotice }}</p>
      <p v-if="error" class="error-text">{{ error }}</p>
    </div>
  </div>
</template>
