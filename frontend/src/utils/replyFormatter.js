/**
 * 将后端 GroundedReply 返回的纯文本解析为结构化段落与商铺推荐卡片，
 * 同时清洗掉字面量 \n、HTML <br> 以及生硬的（商铺 #4）/（券 #1）内部编号。
 */
export function cleanRawText(raw) {
  if (!raw || typeof raw !== 'string') return '';
  return raw
    .replace(/\\r\\n|\\n|\\r/g, '\n')
    .replace(/<br\s*\/?>/gi, '\n')
    .replace(/（商铺\s*#\d+）/g, '')
    .replace(/（券\s*#\d+）/g, '')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
}

export function parseAssistantReply(rawText) {
  const cleaned = cleanRawText(rawText);
  if (!cleaned) {
    return { intro: [], shops: [] };
  }

  const lines = cleaned
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean);

  const intro = [];
  const shops = [];
  let current = null;

  for (const line of lines) {
    // 识别商铺主行：含“人均 ¥”或“评分 X/5”且以“ · ”分隔
    const isShopLine =
      line.includes(' · ') &&
      (line.includes('人均 ¥') || line.includes('评分 ') || line.includes('营业时间 '));

    if (isShopLine) {
      const parts = line.split(' · ').map((p) => p.trim()).filter(Boolean);
      const name = parts[0] || '';
      let price = '';
      let rating = '';
      let hours = '';
      const addressParts = [];

      for (let i = 1; i < parts.length; i += 1) {
        const seg = parts[i];
        if (seg.startsWith('人均')) {
          price = seg;
        } else if (seg.startsWith('评分')) {
          rating = seg;
        } else if (seg.startsWith('营业时间')) {
          hours = seg.replace(/^营业时间\s*/, '');
        } else {
          addressParts.push(seg);
        }
      }

      current = {
        index: shops.length + 1,
        name,
        price,
        rating,
        address: addressParts.join(' · '),
        hours,
        vouchers: [],
        quotes: [],
        notices: [],
      };
      shops.push(current);
      continue;
    }

    if (!current) {
      intro.push(line);
      continue;
    }

    if (line.startsWith('普通券 ') || line.startsWith('秒杀券 ')) {
      current.vouchers.push(line);
    } else if (
      line.includes('摘录：') ||
      line.startsWith('正向反馈') ||
      line.startsWith('负向反馈') ||
      line.startsWith('场景线索')
    ) {
      current.quotes.push(line);
    } else {
      current.notices.push(line);
    }
  }

  return { intro, shops };
}
