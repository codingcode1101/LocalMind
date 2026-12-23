import { describe, expect, it } from 'vitest';
import { createSSRApp } from 'vue';
import { renderToString } from 'vue/server-renderer';
import App from '../src/App.vue';
import { consumeSseStream } from '../src/api/sse.js';
import {
  createShowcaseSseStream,
  resetShowcaseData,
  resolveShowcaseScenario,
  showcaseApi,
  showcaseState,
} from '../src/showcase/showcaseRuntime.js';

describe('showcase static portfolio runtime', () => {
  it('streams real SSE frames through consumeSseStream for multi-tool scenario', async () => {
    const scenario = resolveShowcaseScenario('找一家适合约会、有优惠券的餐厅');
    const events = [];
    const stream = createShowcaseSseStream(scenario, { stepDelayMs: 5 });

    await consumeSseStream(stream, (name, data) => {
      events.push({ name, data });
    });

    expect(events[0].name).toBe('start');
    expect(events.some((e) => e.name === 'tool_started' && e.data.tool === 'search_shops')).toBe(
      true
    );
    const done = events.at(-1);
    expect(done.name).toBe('done');
    expect(done.data.status).toBe('SUCCESS');
    expect(done.data.evidence.length).toBeGreaterThan(0);
  });

  it('blocks write escalation requests with read-only whitelist guard', () => {
    const blocked = resolveShowcaseScenario('代我直接创建一张浅草屋寿司的秒杀订单');
    expect(blocked.status).toBe('TOOL_ERROR');
    expect(blocked.toolCalls[0].tool).toBe('create_order');
    expect(blocked.toolCalls[0].status).toBe('FORBIDDEN');
  });

  it('flags hallucinated quotes and degrades status to PARTIAL', () => {
    const partial = resolveShowcaseScenario('推荐远洋乐堤港适合纪念日的西餐厅，必须附上探店原话评价');
    expect(partial.status).toBe('PARTIAL');
    expect(partial.groundingAudit.invalidPlan).toBe(true);
  });

  it('enforces one-order-per-user and 64-bit string orderId in seckill simulation', () => {
    resetShowcaseData();
    showcaseState.faultMode = 'normal';
    const first = showcaseApi.submitSeckill(101);
    expect(typeof first.orderId).toBe('string');
    expect(first.orderId.length).toBeGreaterThanOrEqual(16);

    expect(() => showcaseApi.submitSeckill(101)).toThrow(/一人一单拦截/);
    resetShowcaseData();
  });

  it('renders root App.vue in showcase mode even when localStorage throws SecurityError', async () => {
    globalThis.localStorage = {
      getItem: () => {
        throw new Error('SecurityError: storage disabled');
      },
      setItem: () => {
        throw new Error('SecurityError: storage disabled');
      },
      removeItem: () => {
        throw new Error('SecurityError: storage disabled');
      },
    };
    showcaseState.enabled = true;
    const html = await renderToString(createSSRApp(App));
    expect(html).toContain('LocalMind');
  });
});
