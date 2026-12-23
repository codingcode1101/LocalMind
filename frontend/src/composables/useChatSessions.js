import { computed, ref, watch } from 'vue';
import { consumeSseStream, streamAgentChat } from '../api/sse.js';
import { PRESET_AGENT_SCENARIOS } from '../showcase/showcaseData.js';
import {
  createShowcaseSseStream,
  resolveShowcaseScenario,
  showcaseState,
} from '../showcase/showcaseRuntime.js';

const STORAGE_KEY = 'localmind_chat_sessions_v2';

export const TOOL_LABELS = {
  search_shops: '搜索商铺 (search_shops)',
  get_shop_detail: '查询商铺详情 (get_shop_detail)',
  get_shop_reviews: '读取探店笔记 (get_shop_reviews)',
  get_available_vouchers: '查询可用优惠券 (get_available_vouchers)',
  create_order: '写入订单 (create_order · 未授权写工具)',
  unregistered: '未注册写工具拦截',
};

export const TOOL_STATUS_LABELS = {
  RUNNING: '执行中',
  OK: '完成',
  EMPTY: '无匹配数据',
  FORBIDDEN: '越权已拒',
  INVALID_ARGUMENTS: '参数有误',
  FAILURE: '查询失败',
  TIMEOUT: '已超时',
  BUSY: '繁忙',
};

export function createPreloadedShowcaseSession() {
  const seed = PRESET_AGENT_SCENARIOS[0];
  return {
    localId: `showcase_seed_${Date.now()}`,
    sessionId: seed.sessionId,
    title: seed.prompt,
    updatedAt: Date.now(),
    messages: [
      {
        id: 'u_seed_1',
        role: 'user',
        text: seed.prompt,
        createdAt: Date.now() - 6000,
      },
      {
        id: 'a_seed_1',
        role: 'assistant',
        text: seed.replyText,
        createdAt: Date.now(),
        status: seed.status,
      },
    ],
    lastSteps: seed.toolCalls.map((c, idx) => ({
      key: `${c.step}_${c.tool}_${idx}`,
      step: c.step,
      tool: c.tool,
      label: TOOL_LABELS[c.tool] || c.tool,
      status: c.status,
      statusLabel: TOOL_STATUS_LABELS[c.status] || c.status,
    })),
    lastEvidence: seed.evidence,
    lastStats: {
      status: seed.status,
      steps: seed.stepsCount,
      elapsedMs: seed.elapsedMs,
      inputTokens: seed.inputTokens,
      outputTokens: seed.outputTokens,
      traceId: seed.traceId,
    },
    lastAudit: seed,
  };
}

function createEmptySession() {
  return {
    localId: `local_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
    sessionId: null,
    title: '新对话',
    updatedAt: Date.now(),
    messages: [],
    lastSteps: [],
    lastEvidence: [],
    lastStats: null,
    lastAudit: null,
  };
}

function loadInitialSessions() {
  if (showcaseState.enabled) {
    return [createPreloadedShowcaseSession()];
  }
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
      if (showcaseState.enabled) return;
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

  function resetToShowcaseSeed() {
    if (streaming.value) {
      abortController?.abort();
    }
    const seeded = createPreloadedShowcaseSession();
    sessions.value = [seeded];
    activeLocalId.value = seeded.localId;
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

  function buildEventHandler(session, assistantMsg) {
    return function onEvent(name, data) {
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
    };
  }

  async function sendMessage(rawText) {
    const question = rawText.trim();
    if (!question || streaming.value) return false;
    if (!showcaseState.enabled && !token.value) {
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
    session.lastAudit = null;
    session.updatedAt = Date.now();

    streaming.value = true;
    statusMessage.value = showcaseState.enabled
      ? '正在通过 ReadableStream SSE 回放工具调用与 GroundedReply 核验...'
      : 'Agent 正在思考并调用工具...';
    abortController = new AbortController();

    try {
      const handleEvent = buildEventHandler(session, assistantMsg);
      if (showcaseState.enabled) {
        const scenario = resolveShowcaseScenario(question);
        showcaseState.activeAudit = scenario;
        const stream = createShowcaseSseStream(scenario, {
          signal: abortController.signal,
        });
        await consumeSseStream(stream, handleEvent);
        session.lastAudit = scenario;
      } else {
        await streamAgentChat({
          message: question,
          sessionId: session.sessionId,
          token: token.value,
          signal: abortController.signal,
          onUnauthorized,
          onEvent: handleEvent,
        });
      }
      statusMessage.value = '';
      session.updatedAt = Date.now();
      return true;
    } catch (err) {
      if (err.name === 'AbortError') {
        assistantMsg.status = 'ABORTED';
        if (!assistantMsg.text) {
          assistantMsg.text = '（已通过 AbortController 中断本次 SSE 流式生成）';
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
    resetToShowcaseSeed,
    selectSession,
    removeSession,
    sendMessage,
    stopStreaming,
  };
}
