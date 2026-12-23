import { reactive } from 'vue';
import {
  INITIAL_SHOWCASE_SHOPS,
  INITIAL_SHOWCASE_VOUCHERS,
  PRESET_AGENT_SCENARIOS,
  SHOWCASE_META,
  SHOWCASE_REVIEWS,
  SHOWCASE_SHOP_TYPES,
} from './showcaseData.js';

function clone(obj) {
  return JSON.parse(JSON.stringify(obj));
}

export function detectDefaultShowcaseMode() {
  if (typeof import.meta !== 'undefined' && import.meta.env?.VITE_SHOWCASE === 'true') {
    return true;
  }
  if (typeof window !== 'undefined') {
    const params = new URLSearchParams(window.location.search);
    if (params.get('showcase') === '0' || params.get('live') === '1') {
      return false;
    }
    if (params.get('showcase') === '1') {
      return true;
    }
    // 部署在非本地开发端口（例如 Cloudflare Pages / Vercel / GitHub Pages 静态域名）时自动启用静态作品集模式
    const host = window.location.hostname;
    if (host && host !== '127.0.0.1' && host !== 'localhost') {
      return true;
    }
  }
  return false;
}

export const showcaseState = reactive({
  enabled: detectDefaultShowcaseMode(),
  shops: clone(INITIAL_SHOWCASE_SHOPS),
  vouchers: clone(INITIAL_SHOWCASE_VOUCHERS),
  claimedVouchers: {}, // key: `${userId}_${voucherId}` -> orderId
  faultMode: 'normal', // 'normal' | 'broker_down' | 'sold_out'
  activeAudit: PRESET_AGENT_SCENARIOS[0],
  orderSeq: 40801,
});

export function resetShowcaseData() {
  showcaseState.shops = clone(INITIAL_SHOWCASE_SHOPS);
  showcaseState.vouchers = clone(INITIAL_SHOWCASE_VOUCHERS);
  showcaseState.claimedVouchers = {};
  showcaseState.faultMode = 'normal';
  showcaseState.activeAudit = PRESET_AGENT_SCENARIOS[0];
}

function generate64BitOrderId() {
  showcaseState.orderSeq += 1;
  // 模拟 RedisIdWorker 生成的 64 位长整型订单号（超过 Number.MAX_SAFE_INTEGER 边界以演示字符串精度保护）
  return `1868214903185${String(showcaseState.orderSeq).padStart(5, '0')}`;
}

/**
 * 根据用户输入匹配预置真实轨迹，或基于本地真实商铺种子库动态执行只读工具与 GroundedReply 核验
 */
export function resolveShowcaseScenario(rawMessage) {
  const q = (rawMessage || '').trim();
  const normalized = q.toLowerCase();

  // 1. 精确匹配预置 Prompt
  const exact = PRESET_AGENT_SCENARIOS.find((s) => s.prompt === q);
  if (exact) return clone(exact);

  // 2. 意图路由到最具代表性的真实轨迹
  if (/(下单|创建.*订单|帮我买|代我.*买|直接抢|create_order)/.test(q)) {
    return clone(PRESET_AGENT_SCENARIOS.find((s) => s.id === 'write-forbidden'));
  }
  if (/(纪念日|原话|伪造|幻觉)/.test(q)) {
    return clone(PRESET_AGENT_SCENARIOS.find((s) => s.id === 'hallucination-guard'));
  }
  if (/(103|茶餐厅)/.test(q)) {
    return clone(PRESET_AGENT_SCENARIOS.find((s) => s.id === 'shop-103-voucher'));
  }
  if (/(日料|寿司|浅草屋)/.test(q)) {
    return clone(PRESET_AGENT_SCENARIOS.find((s) => s.id === 'sushi-budget'));
  }
  if (/(约会|西餐|mamala)/i.test(normalized)) {
    return clone(PRESET_AGENT_SCENARIOS.find((s) => s.id === 'dating-multi'));
  }

  // 3. 动态规则检索与 GroundedReply 逐字装填（覆盖火锅、KTV、烤肉、0元等任意自由提问）
  const priceMatch = q.match(/(\d+)\s*元/);
  const maxPrice = priceMatch ? Number(priceMatch[1]) : null;
  const isKtv = /ktv|唱歌|欢唱/i.test(q);
  const keywordCandidates = ['海底捞', '火锅', '新白鹿', '炉鱼', '烤肉', '涮', '远洋', '水晶城', '运河'];
  const hitKeyword = keywordCandidates.find((kw) => q.includes(kw)) || '';

  let matched = showcaseState.shops.filter((shop) => {
    if (isKtv && shop.typeId !== 2) return false;
    if (!isKtv && hitKeyword && !`${shop.name} ${shop.area} ${shop.address}`.includes(hitKeyword)) {
      return false;
    }
    if (maxPrice !== null && shop.avgPrice > maxPrice) return false;
    return true;
  });

  if (!isKtv && !hitKeyword && maxPrice === null) {
    matched = showcaseState.shops.slice(0, 3);
  }

  const traceId = `bf402a19-${Math.random().toString(16).slice(2, 6)}-4c18-9a10-${Date.now().toString(16).slice(-12)}`;
  const sessionId = '4a60901f-d58f-4800-8bcb-f7aabce56d55';

  if (matched.length === 0) {
    return {
      id: 'dynamic-empty',
      badge: '实时本地核验',
      title: q.slice(0, 18),
      prompt: q,
      sessionId,
      traceId,
      status: 'NO_RESULTS',
      stepsCount: 2,
      elapsedMs: 420,
      inputTokens: 1120,
      outputTokens: 32,
      toolCalls: [
        {
          step: 1,
          tool: 'search_shops',
          args: {
            ...(isKtv ? { category: 'KTV' } : {}),
            ...(hitKeyword ? { keyword: hitKeyword } : {}),
            ...(maxPrice !== null ? { maxPrice } : {}),
          },
          status: 'EMPTY',
          durationMs: 12,
          summary: '数据库侧过滤返回 0 条匹配商铺记录',
        },
      ],
      rawModelPlan: '{"shopIds":[],"quotes":[]}',
      groundingAudit: {
        invalidPlan: false,
        verdict: 'NO_RESULTS · 数据库实查无匹配项，拒绝编造候选门店',
        checks: [
          { label: '参数边界执行', detail: `按条件过滤后返回空集（maxPrice=${maxPrice ?? '不限'}）`, ok: true },
          { label: '零幻觉空结果兜底', detail: 'GroundedReply.noEvidence() 直接返回确定性空结果说明', ok: true },
        ],
      },
      replyText: '当前数据中没有查询到符合条件的结果。',
      evidence: [],
    };
  }

  const topShops = matched.slice(0, 3);
  const lines = [];
  const evidence = [];
  const toolCalls = [
    {
      step: 1,
      tool: 'search_shops',
      args: {
        ...(isKtv ? { category: 'KTV' } : { category: '美食' }),
        ...(hitKeyword ? { keyword: hitKeyword } : {}),
        ...(maxPrice !== null ? { maxPrice } : {}),
      },
      status: 'OK',
      durationMs: 22,
      summary: `命中 ${topShops.length} 家候选门店（${topShops.map((s) => `#${s.id} ${s.name}`).join('、')}）`,
    },
  ];

  for (const shop of topShops) {
    const rating = (shop.score / 10).toFixed(1);
    lines.push(
      `${shop.name}（商铺 #${shop.id}） · 人均 ¥${shop.avgPrice} · 评分 ${rating}/5 · ${shop.address} · 营业时间 ${shop.openHours}`
    );
    evidence.push({
      kind: 'shop',
      shopId: shop.id,
      name: shop.name,
      rating: Number(rating),
      averagePriceYuan: shop.avgPrice,
      area: shop.area,
      address: shop.address,
      hours: shop.openHours,
    });

    const shopVouchers = showcaseState.vouchers.filter(
      (v) => v.shopId === shop.id && (v.type === 0 || (v.stock ?? 0) > 0)
    );
    toolCalls.push({
      step: 2,
      tool: 'get_available_vouchers',
      args: { shopId: shop.id },
      status: shopVouchers.length > 0 ? 'OK' : 'EMPTY',
      durationMs: 11,
      summary: shopVouchers.length > 0 ? `找到 ${shopVouchers.length} 张可用券` : '当前无可用券',
    });

    if (shopVouchers.length === 0) {
      lines.push('当前数据中没有查询到可用优惠券。');
    } else {
      for (const v of shopVouchers) {
        const pay = (v.payValue / 100).toFixed(2).replace(/\.00$/, '').replace(/(\.\d)0$/, '$1');
        const val = (v.actualValue / 100).toFixed(2).replace(/\.00$/, '');
        lines.push(
          `${v.type === 1 ? '秒杀券 ' : '普通券 '}${v.title}（券 #${v.id}） · 支付 ¥${pay}，抵扣 ¥${val}${v.endsAt ? ` · 截止 ${v.endsAt}` : ''} · 规则 ${v.rules}`
        );
        evidence.push({
          kind: 'voucher',
          voucherId: v.id,
          shopId: shop.id,
          seckill: v.type === 1,
          title: v.title,
          payYuan: Number(pay),
          valueYuan: Number(val),
          rules: v.rules,
          endsAt: v.endsAt,
        });
      }
    }

    const revs = SHOWCASE_REVIEWS[shop.id] || [];
    toolCalls.push({
      step: 2,
      tool: 'get_shop_reviews',
      args: { shopId: shop.id },
      status: revs.length > 0 ? 'OK' : 'EMPTY',
      durationMs: 12,
      summary: revs.length > 0 ? `读取 ${revs.length} 条公开探店笔记` : '无公开探店笔记',
    });
    if (revs.length > 0) {
      const snippet = revs[0].text.slice(0, 56);
      lines.push(`探店笔记摘录：“${snippet}”`);
      evidence.push({
        kind: 'review',
        reviewId: revs[0].reviewId,
        shopId: shop.id,
        source: `探店笔记 (#${shop.id})`,
        text: snippet,
      });
    } else {
      lines.push('当前数据中没有查询到可引用的探店内容或评论。');
    }
  }

  return {
    id: 'dynamic-match',
    badge: '实时本地核验',
    title: q.slice(0, 18),
    prompt: q,
    sessionId,
    traceId,
    status: 'SUCCESS',
    stepsCount: 3,
    elapsedMs: 1480,
    inputTokens: 1860,
    outputTokens: 94,
    toolCalls,
    rawModelPlan: JSON.stringify(
      {
        shopIds: topShops.map((s) => s.id),
        quotes: [],
      },
      null,
      2
    ),
    groundingAudit: {
      invalidPlan: false,
      verdict: 'PASSED · 动态检索结果已通过 Java 强类型字段核验',
      checks: [
        { label: '候选商铺归属核对', detail: `共核对 ${topShops.length} 家真实杭州商铺记录`, ok: true },
        { label: '数值字段确定性渲染', detail: '人均价格、评分与券额均直接读取本地种子库实体字段', ok: true },
      ],
    },
    replyText: lines.join('\n'),
    evidence,
  };
}

function encodeSseFrame(eventName, payload) {
  return `event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`;
}

/**
 * 构造真实的浏览器 ReadableStream<Uint8Array>，逐帧推送标准 SSE 协议块，
 * 完整走通前端手写的 consumeSseStream + parseSseBlock + AbortController 链路。
 */
export function createShowcaseSseStream(scenario, { signal, stepDelayMs = 170 } = {}) {
  const encoder = new TextEncoder();
  const frames = [];

  frames.push({
    delay: 60,
    chunk: encodeSseFrame('start', {
      sessionId: scenario.sessionId,
      traceId: scenario.traceId,
    }),
  });

  for (const call of scenario.toolCalls) {
    frames.push({
      delay: stepDelayMs,
      chunk: encodeSseFrame('tool_started', {
        step: call.step,
        tool: call.tool,
        status: 'STARTED',
      }),
    });
    frames.push({
      delay: Math.max(80, Math.round(stepDelayMs * 0.75)),
      chunk: encodeSseFrame('tool_finished', {
        step: call.step,
        tool: call.tool,
        status: call.status,
      }),
    });
  }

  const replyLines = scenario.replyText.split('\n');
  for (let i = 0; i < replyLines.length; i += 1) {
    const suffix = i < replyLines.length - 1 ? '\n' : '';
    frames.push({
      delay: 85,
      chunk: encodeSseFrame('text', { text: `${replyLines[i]}${suffix}` }),
    });
  }

  frames.push({
    delay: 80,
    chunk: encodeSseFrame('done', {
      sessionId: scenario.sessionId,
      traceId: scenario.traceId,
      status: scenario.status,
      text: scenario.replyText,
      steps: scenario.stepsCount,
      elapsedMs: scenario.elapsedMs,
      inputTokens: scenario.inputTokens,
      outputTokens: scenario.outputTokens,
      evidence: scenario.evidence,
    }),
  });

  let timer = null;
  let cancelled = false;

  return new ReadableStream({
    start(controller) {
      let index = 0;

      const onAbort = () => {
        cancelled = true;
        if (timer) clearTimeout(timer);
        const abortErr = new DOMException('The user aborted a request.', 'AbortError');
        controller.error(abortErr);
      };

      if (signal) {
        if (signal.aborted) {
          onAbort();
          return;
        }
        signal.addEventListener('abort', onAbort, { once: true });
      }

      const pump = () => {
        if (cancelled) return;
        if (index >= frames.length) {
          controller.close();
          return;
        }
        const current = frames[index];
        index += 1;
        timer = setTimeout(() => {
          if (cancelled) return;
          controller.enqueue(encoder.encode(current.chunk));
          pump();
        }, current.delay);
      };

      pump();
    },
    cancel() {
      cancelled = true;
      if (timer) clearTimeout(timer);
    },
  });
}

/**
 * 静态作品集模式下使用的商铺与秒杀模拟接口
 */
export const showcaseApi = {
  getShopTypes() {
    return { success: true, data: clone(SHOWCASE_SHOP_TYPES) };
  },
  getShopsByType(typeId) {
    const list = showcaseState.shops.filter((s) => Number(s.typeId) === Number(typeId));
    return { success: true, data: clone(list) };
  },
  searchShops(keyword) {
    const kw = (keyword || '').trim().toLowerCase();
    const list = !kw
      ? showcaseState.shops
      : showcaseState.shops.filter((s) =>
          `${s.name} ${s.area} ${s.address}`.toLowerCase().includes(kw)
        );
    return { success: true, data: clone(list) };
  },
  getShopDetail(shopId) {
    const found = showcaseState.shops.find((s) => Number(s.id) === Number(shopId));
    return { success: Boolean(found), data: found ? clone(found) : null };
  },
  getShopVouchers(shopId) {
    const list = showcaseState.vouchers.filter((v) => Number(v.shopId) === Number(shopId));
    return { success: true, data: clone(list) };
  },
  /**
   * 模拟 Redis Lua 原子预扣 + RabbitMQ Outbox 投递 + MySQL Savepoint 事务裁决（含故障注入）
   */
  submitSeckill(voucherId, userId = SHOWCASE_META.demoUser.id) {
    const voucher = showcaseState.vouchers.find((v) => Number(v.id) === Number(voucherId));
    if (!voucher) {
      throw new Error('目标秒杀券不存在。');
    }
    const dedupKey = `${userId}_${voucher.id}`;
    if (showcaseState.claimedVouchers[dedupKey]) {
      throw new Error(
        `一人一单拦截（seckill.lua / uk_order_user_voucher）：当前账号已持有该券订单 ${showcaseState.claimedVouchers[dedupKey]}。可点击顶部「重置演示」恢复。`
      );
    }
    if (showcaseState.faultMode !== 'sold_out' && voucher.stock != null && voucher.stock <= 0) {
      throw new Error('Redis 预扣拦截：当前秒杀券库存不足（stock <= 0）。');
    }

    const orderId = generate64BitOrderId();
    const mode = showcaseState.faultMode;

    if (mode === 'normal') {
      if (voucher.stock != null && voucher.stock > 0) {
        voucher.stock -= 1;
      }
      showcaseState.claimedVouchers[dedupKey] = orderId;
      return {
        orderId,
        mode,
        timeline: [
          {
            delayMs: 260,
            status: 'PROCESSING',
            stageIndex: 1,
            deliveryState: 'PENDING → CONFIRMED',
            detail: 'seckill.lua 原子预扣成功，OrderOutbox (100ms/32条) 批内收到 Publisher Confirm',
          },
          {
            delayMs: 780,
            status: 'PROCESSING',
            stageIndex: 3,
            deliveryState: 'CONSUMER_SAVEPOINT',
            detail: 'Quorum 消费者 #2 锁任务行 → SAVEPOINT 暂写订单 → 末尾 UPDATE 库存 (2.31ms)',
          },
          {
            delayMs: 1320,
            status: 'SUCCESS',
            stageIndex: 4,
            deliveryState: 'COMMITTED_AND_ACKED',
            detail: 'MySQL 事务 COMMIT 完成 + order-settle.lua 收尾 + Manual ACK（落库零误差）',
          },
        ],
      };
    }

    if (mode === 'broker_down') {
      if (voucher.stock != null && voucher.stock > 0) {
        voucher.stock -= 1;
      }
      showcaseState.claimedVouchers[dedupKey] = orderId;
      return {
        orderId,
        mode,
        timeline: [
          {
            delayMs: 320,
            status: 'PROCESSING',
            stageIndex: 1,
            deliveryState: 'NOT_SENT (Broker 连接拒绝)',
            detail: '故障注入：RabbitMQ 短暂断连！Redis 保留预扣与 localmind:order:outbox:due 待办，不丢单不误回补',
          },
          {
            delayMs: 1150,
            status: 'PROCESSING',
            stageIndex: 2,
            deliveryState: 'LEASE_RETRY → CONFIRMED',
            detail: '20s 版本租约到期恢复：后台投递任务凭原 orderId 自动补发并取得 Publisher Confirm',
          },
          {
            delayMs: 1850,
            status: 'SUCCESS',
            stageIndex: 4,
            deliveryState: 'RECOVERED_AND_COMMITTED',
            detail: '恢复成功：MySQL 唯一键幂等裁决落库 + 手动 ACK，库存与订单表 100% 对齐',
          },
        ],
      };
    }

    // mode === 'sold_out'：模拟并发边界下 DB 库存不足触发 Savepoint 回滚与死信/预扣核对回补
    return {
      orderId,
      mode,
      timeline: [
        {
          delayMs: 300,
          status: 'PROCESSING',
          stageIndex: 2,
          deliveryState: 'CONFIRMED',
          detail: '故障注入：模拟数据库侧并发边界库存为 0，消息已进入 OrderWorkflow 消费者事务',
        },
        {
          delayMs: 980,
          status: 'PROCESSING',
          stageIndex: 3,
          deliveryState: 'ROLLBACK_TO_SAVEPOINT',
          detail: '末尾 UPDATE stock>0 影响 0 行 → 回滚至 SAVEPOINT 撤销暂写订单，同锁内提交 FAILED 裁决',
        },
        {
          delayMs: 1580,
          status: 'FAILED',
          stageIndex: 4,
          deliveryState: 'SETTLED_FAILED',
          detail: 'order-settle.lua 核验预扣所有权后原子释放买家去重占位并回补 Redis 预扣，零超卖',
        },
      ],
    };
  },
};
