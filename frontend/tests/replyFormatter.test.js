import { describe, expect, it } from 'vitest';
import { cleanRawText, parseAssistantReply } from '../src/utils/replyFormatter.js';

describe('replyFormatter', () => {
  it('cleans literal escaped newlines, html br tags, and internal #ID markers', () => {
    const raw = 'Mamala（商铺 #4） · 人均 ¥290 · 评分 4.9/5\\n普通券 50元代金券（券 #1）<br/>探店笔记摘录：“环境很棒”';
    const cleaned = cleanRawText(raw);
    expect(cleaned).not.toContain('\\n');
    expect(cleaned).not.toContain('<br');
    expect(cleaned).not.toContain('#4');
    expect(cleaned).not.toContain('#1');
    expect(cleaned).toContain('Mamala · 人均 ¥290 · 评分 4.9/5');
  });

  it('parses grounded reply into structured shop cards', () => {
    const raw = [
      'Mamala(远洋乐堤港店)（商铺 #4） · 人均 ¥290 · 评分 4.9/5 · 丽水路66号 · 营业时间 11:00-22:00',
      '普通券 50元代金券（券 #1） · 支付 ¥47.50，抵扣 ¥50',
      '探店笔记摘录：“小筑里浪漫花园餐厅”',
      '当前数据中没有查询到可用优惠券。',
    ].join('\n');
    const parsed = parseAssistantReply(raw);
    expect(parsed.shops).toHaveLength(1);
    expect(parsed.shops[0].name).toBe('Mamala(远洋乐堤港店)');
    expect(parsed.shops[0].price).toBe('人均 ¥290');
    expect(parsed.shops[0].rating).toBe('评分 4.9/5');
    expect(parsed.shops[0].vouchers).toHaveLength(1);
    expect(parsed.shops[0].quotes).toHaveLength(1);
    expect(parsed.shops[0].notices).toHaveLength(1);
  });
});
