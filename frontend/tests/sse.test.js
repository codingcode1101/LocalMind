import { describe, expect, it, vi } from 'vitest';
import { consumeSseStream, parseSseBlock, streamAgentChat } from '../src/api/sse.js';

function createChunkedStream(chunks) {
  const encoder = new TextEncoder();
  return new ReadableStream({
    start(controller) {
      for (const chunk of chunks) {
        controller.enqueue(encoder.encode(chunk));
      }
      controller.close();
    },
  });
}

describe('SSE parser', () => {
  it('parses event name and JSON payload', () => {
    const parsed = parseSseBlock('event: start\ndata: {"sessionId":"abc","traceId":"t1"}');
    expect(parsed).toEqual({
      name: 'start',
      data: { sessionId: 'abc', traceId: 't1' },
    });
  });

  it('ignores comment lines and empty blocks', () => {
    expect(parseSseBlock(': heartbeat\n')).toBeNull();
    expect(parseSseBlock('   ')).toBeNull();
  });

  it('reassembles split chunks across CRLF and UTF-8 boundaries', async () => {
    const stream = createChunkedStream([
      'event: start\r\ndata: {"sessionId":"s-1"}\r\n\r',
      '\nevent: tool_started\ndata: {"tool":"search_shops","step":1}\n\n',
      'event: text\ndata: {"text":"推荐 103 茶餐',
      '厅\\n"}\n\n',
      'event: done\ndata: {"status":"SUCCESS","text":"推荐 103 茶餐厅","steps":1}\n\n',
    ]);

    const events = [];
    await consumeSseStream(stream, (name, data) => events.push({ name, data }));

    expect(events).toHaveLength(4);
    expect(events[0]).toEqual({ name: 'start', data: { sessionId: 's-1' } });
    expect(events[1]).toEqual({ name: 'tool_started', data: { tool: 'search_shops', step: 1 } });
    expect(events[2]).toEqual({ name: 'text', data: { text: '推荐 103 茶餐厅\n' } });
    expect(events[3].name).toBe('done');
  });

  it('sends raw Authorization header and triggers onUnauthorized on 401', async () => {
    const mockFetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      json: async () => ({ error: '请先登录。' }),
    });
    vi.stubGlobal('fetch', mockFetch);

    const onUnauthorized = vi.fn();
    await expect(
      streamAgentChat({
        message: '找日料店',
        token: 'raw-token-123',
        onUnauthorized,
      })
    ).rejects.toThrow('请先登录。');

    expect(onUnauthorized).toHaveBeenCalledTimes(1);
    const [, init] = mockFetch.mock.calls[0];
    expect(init.method).toBe('POST');
    expect(init.headers.Authorization).toBe('raw-token-123');
    vi.unstubAllGlobals();
  });
});
