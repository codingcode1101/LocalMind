import { buildAuthHeaders } from './http.js';

/**
 * 纯函数：解析单个 SSE 事件块，返回 { name, data } 或 null
 */
export function parseSseBlock(block) {
  if (!block || !block.trim()) return null;
  let name = 'message';
  const dataLines = [];

  for (const rawLine of block.split(/\r?\n/)) {
    if (!rawLine || rawLine.startsWith(':')) continue;
    if (rawLine.startsWith('event:')) {
      name = rawLine.slice(6).trim() || 'message';
    } else if (rawLine.startsWith('data:')) {
      dataLines.push(rawLine.slice(5).trimStart());
    }
  }

  if (dataLines.length === 0) return null;
  const rawData = dataLines.join('\n');
  try {
    return { name, data: JSON.parse(rawData) };
  } catch {
    return { name, data: rawData };
  }
}

/**
 * 读取 ReadableStream 并按 SSE 协议帧（空行分隔）回调
 */
export async function consumeSseStream(body, onEvent) {
  if (!body || typeof body.getReader !== 'function') {
    throw new Error('当前浏览器不支持流式响应读取。');
  }

  const reader = body.getReader();
  const decoder = new TextDecoder('utf-8');
  let buffer = '';

  try {
    while (true) {
      const { done, value } = await reader.read();
      buffer += done ? decoder.decode() : decoder.decode(value, { stream: true });

      const blocks = buffer.split(/\r?\n\r?\n/);
      buffer = blocks.pop() ?? '';

      for (const block of blocks) {
        const parsed = parseSseBlock(block);
        if (parsed) {
          onEvent(parsed.name, parsed.data);
        }
      }

      if (done) {
        const tail = parseSseBlock(buffer);
        if (tail) {
          onEvent(tail.name, tail.data);
        }
        break;
      }
    }
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

function mapHttpError(status, detail) {
  if (detail?.error) return detail.error;
  if (status === 401) return '登录 Token 无效或已过期，请重新登录。';
  if (status === 409) return '当前会话正在处理上一条请求，请稍后再试。';
  if (status === 503) return '服务暂不可用（模型未配置或服务繁忙），请检查后端配置。';
  if (status === 504) return 'Agent 执行超时，请精简问题后重试。';
  return `流式请求失败（HTTP ${status}）`;
}

/**
 * 调用 POST /api/agent/stream
 * 说明：不使用原生 EventSource，因为其仅支持 GET 且无法自定义 Authorization Header。
 */
export async function streamAgentChat({ message, sessionId, token, signal, onEvent, onUnauthorized }) {
  const payload = sessionId ? { message, sessionId } : { message };
  const response = await fetch('/api/agent/stream', {
    method: 'POST',
    headers: buildAuthHeaders(token, {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream, application/json',
    }),
    body: JSON.stringify(payload),
    signal,
  });

  if (!response.ok) {
    if (response.status === 401) {
      onUnauthorized?.();
    }
    const detail = await response.json().catch(() => ({}));
    throw new Error(mapHttpError(response.status, detail));
  }

  let completed = false;
  await consumeSseStream(response.body, (name, data) => {
    if (name === 'done') completed = true;
    if (name === 'error') {
      throw new Error(typeof data === 'object' ? data.error || '流式执行异常' : String(data));
    }
    onEvent?.(name, data);
  });

  if (!completed) {
    throw new Error('SSE 连接提前断开，未收到完成事件，请重试。');
  }
}
