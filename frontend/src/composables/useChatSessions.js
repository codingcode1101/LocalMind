import { computed, ref, watch } from 'vue';
import { streamAgentChat } from '../api/sse.js';

const STORAGE_KEY = 'localmind_chat_sessions_v1';

export const TOOL_LABELS = {
  search_shops: '搜索商铺',
  get_shop_detail: '查询商铺详情',
  get_shop_reviews: '读取探店笔记与评论',
  get_available_vouchers: '查询可用优惠券',
};

export const TOOL_STATUS_LABELS = {
  RUNNING: '查询中',
  OK: '完成',
  EMPTY: '无匹配数据',
  FORBIDDEN: '已拒绝',
  INVALID_ARGUMENTS: '参数有误',
  FAILURE: '查询失败',
  TIMEOUT: '已超时',
  BUSY: '繁忙',
};

function createEmptySession() {
  return {
    localId: `local_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
    sessionId: null, // 后端 UUID，首次对话后由 start/done 事件回填
    title: '新对话',
    updatedAt: Date.now(),
    messages: [],
    lastSteps: [],
    lastEvidence: [],
    lastStats: null,
  };
}

function loadInitialSessions() {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return [createEmptySession()];
    const parsed = JSON.parse(raw);
    if (Array.isArray(parsed) && parsed.length > 0) {
      return parsed;
    }
  } catch {
    // 忽略损坏的本地缓存
  }
  return [createEmptySession()];
}

export function useChatSessions({ token, onUnauthorized }) {
  const sessions = ref(loadInitialSessions());
  const activeLocalId = ref(sessions.value[0].localId);
  const streaming = ref(false);
  const statusMessage = ref('');
  let abortController = null;

  const activeSession = computed(
    () => sessions.value.find((s) => s.localId === activeLocalId.value) || sessions.value[0]
  );

  watch(
    sessions,
    (list) => {
      try {
        localStorage.setItem(STORAGE_KEY, JSON.stringify(list.slice(0, 20)));
      } catch {
        // 忽略存储空间超限
      }
    },
    { deep: true }
  );

  function createSession() {
    if (streaming.value) return;
    const next = createEmptySession();
    sessions.value.unshift(next);
    activeLocalId.value = next.localId;
    statusMessage.value = '';
  }

  function selectSession(localId) {
    if (streaming.value) return;
    activeLocalId.value = localId;
    statusMessage.value = '';
  }

  function removeSession(localId) {
    if (streaming.value) return;
    if (sessions.value.length === 1) {
      const fresh = createEmptySession();
      sessions.value = [fresh];
      activeLocalId.value = fresh.localId;
      return;
    }
    const idx = sessions.value.findIndex((s) => s.localId === localId);
    if (idx === -1) return;
    sessions.value.splice(idx, 1);
    if (activeLocalId.value === localId) {
      activeLocalId.value = sessions.value[Math.max(0, idx - 1)].localId;
    }
  }

  function stopStreaming() {
    abortController?.abort();
  }

  async function sendMessage(rawText) {
    const question = rawText.trim();
    if (!question || streaming.value) return false;
    if (!token.value) {
      statusMessage.value = '请先登录后再发起对话。';
      return false;
    }

    const session = activeSession.value;
    if (session.messages.length === 0) {
      session.title = question.length > 18 ? `${question.slice(0, 18)}…` : question;
    }

    const userMsg = {
      id: `u_${Date.now()}`,
      role: 'user',
      text: question,
      createdAt: Date.now(),
    };
    const assistantMsg = {
      id: `a_${Date.now() + 1}`,
      role: 'assistant',
      text: '',
      createdAt: Date.now(),
      status: 'STREAMING',
    };

    session.messages.push(userMsg, assistantMsg);
    session.lastSteps = [];
    session.lastEvidence = [];
    session.lastStats = null;
    session.updatedAt = Date.now();

    streaming.value = true;
    statusMessage.value = 'Agent 正在思考并调用工具...';
    abortController = new AbortController();

    try {
      await streamAgentChat({
        message: question,
        sessionId: session.sessionId,
        token: token.value,
        signal: abortController.signal,
        onUnauthorized,
        onEvent(name, data) {
          if (name === 'start' && data?.sessionId) {
            session.sessionId = data.sessionId;
          } else if (name === 'tool_started') {
            session.lastSteps.push({
              key: `${data.step || 0}_${data.tool}_${session.lastSteps.length}`,
              step: data.step ?? session.lastSteps.length + 1,
              tool: data.tool || 'unknown',
              label: TOOL_LABELS[data.tool] || data.tool || '工具校验',
              status: 'RUNNING',
              statusLabel: TOOL_STATUS_LABELS.RUNNING,
            });
          } else if (name === 'tool_finished') {
            const target = [...session.lastSteps]
              .reverse()
              .find((item) => item.tool === data.tool && item.status === 'RUNNING');
            if (target) {
              target.status = data.status || 'OK';
              target.statusLabel = TOOL_STATUS_LABELS[data.status] || data.status || '完成';
            } else {
              session.lastSteps.push({
                key: `${data.step || 0}_${data.tool}_${session.lastSteps.length}`,
                step: data.step ?? session.lastSteps.length + 1,
                tool: data.tool || 'unknown',
                label: TOOL_LABELS[data.tool] || data.tool || '工具校验',
                status: data.status || 'OK',
                statusLabel: TOOL_STATUS_LABELS[data.status] || data.status || '完成',
              });
            }
          } else if (name === 'text' && typeof data?.text === 'string') {
            assistantMsg.text += data.text;
          } else if (name === 'done' && data) {
            if (data.sessionId) session.sessionId = data.sessionId;
            if (typeof data.text === 'string') assistantMsg.text = data.text;
            assistantMsg.status = data.status || 'SUCCESS';
            session.lastEvidence = Array.isArray(data.evidence) ? data.evidence : [];
            session.lastStats = {
              status: data.status,
              steps: data.steps,
              elapsedMs: data.elapsedMs,
              inputTokens: data.inputTokens,
              outputTokens: data.outputTokens,
              traceId: data.traceId,
            };
          }
        },
      });
      statusMessage.value = '';
      session.updatedAt = Date.now();
      return true;
    } catch (err) {
      if (err.name === 'AbortError') {
        assistantMsg.status = 'ABORTED';
        if (!assistantMsg.text) {
          assistantMsg.text = '（已手动停止本次生成）';
        }
        statusMessage.value = '已停止生成';
      } else {
        assistantMsg.status = 'ERROR';
        if (!assistantMsg.text) {
          session.messages.pop();
        }
        statusMessage.value = err.message || '请求失败，请重试。';
      }
      return false;
    } finally {
      streaming.value = false;
      abortController = null;
    }
  }

  return {
    sessions,
    activeLocalId,
    activeSession,
    streaming,
    statusMessage,
    createSession,
    selectSession,
    removeSession,
    sendMessage,
    stopStreaming,
  };
}
