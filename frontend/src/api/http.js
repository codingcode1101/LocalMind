const API_BASE = '/api';
const TOKEN_KEY = 'localmind_auth_token';

let unauthorizedHandler = null;

export function setUnauthorizedHandler(handler) {
  unauthorizedHandler = handler;
}

export function getStoredToken() {
  try {
    return localStorage.getItem(TOKEN_KEY) || '';
  } catch {
    return '';
  }
}

export function setStoredToken(token) {
  try {
    if (token) {
      localStorage.setItem(TOKEN_KEY, token.trim());
    } else {
      localStorage.removeItem(TOKEN_KEY);
    }
  } catch {
    // 忽略沙盒或隐私模式下的 Storage 访问限制
  }
}

export function buildAuthHeaders(token = getStoredToken(), extra = {}) {
  const headers = { ...extra };
  if (token) {
    // 后端 RefreshTokenInterceptor 直接读取原始 Authorization Token（不带 Bearer 前缀）
    headers.Authorization = token;
  }
  return headers;
}

export async function requestJson(path, options = {}) {
  const { method = 'GET', body, token = getStoredToken(), headers = {}, signal } = options;
  const finalHeaders = buildAuthHeaders(token, {
    ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
    ...headers,
  });

  const response = await fetch(`${API_BASE}${path}`, {
    method,
    headers: finalHeaders,
    body: body !== undefined ? JSON.stringify(body) : undefined,
    signal,
  });

  if (response.status === 401) {
    unauthorizedHandler?.();
    const detail = await response.json().catch(() => ({}));
    throw new Error(detail.error || detail.errorMsg || '登录状态已失效，请重新登录。');
  }

  const payload = await response.json().catch(() => null);
  if (!response.ok) {
    throw new Error(payload?.error || payload?.errorMsg || `请求失败（HTTP ${response.status}）`);
  }

  if (payload && typeof payload.success === 'boolean' && !payload.success) {
    throw new Error(payload.errorMsg || '业务处理失败，请重试。');
  }

  return payload;
}

export function sendSmsCode(phone) {
  const query = new URLSearchParams({ phone }).toString();
  return requestJson(`/user/code?${query}`, { method: 'POST' });
}

export function loginWithCode(phone, code) {
  return requestJson('/user/login', {
    method: 'POST',
    body: { phone, code },
  });
}

export function fetchCurrentUser(token) {
  return requestJson('/user/me', { method: 'GET', token });
}

export function logoutUser(token) {
  return requestJson('/user/logout', { method: 'POST', token });
}

export function fetchShopTypes() {
  return requestJson('/shop-type/list', { method: 'GET' });
}

export function fetchShopsByType(typeId, current = 1) {
  const query = new URLSearchParams({ typeId: String(typeId), current: String(current) }).toString();
  return requestJson(`/shop/of/type?${query}`, { method: 'GET' });
}

export function searchShopsByName(name = '', current = 1) {
  const params = new URLSearchParams({ current: String(current) });
  if (name.trim()) params.set('name', name.trim());
  return requestJson(`/shop/of/name?${params.toString()}`, { method: 'GET' });
}

export function fetchShopDetail(shopId) {
  return requestJson(`/shop/${encodeURIComponent(String(shopId))}`, { method: 'GET' });
}

export function fetchShopVouchers(shopId) {
  return requestJson(`/voucher/list/${encodeURIComponent(String(shopId))}`, { method: 'GET' });
}

export async function submitSeckillOrder(voucherId, token = getStoredToken()) {
  const response = await fetch(`${API_BASE}/voucher-order/seckill/${encodeURIComponent(String(voucherId))}`, {
    method: 'POST',
    headers: buildAuthHeaders(token),
  });
  if (response.status === 401) {
    unauthorizedHandler?.();
    throw new Error('请先登录后再参与秒杀抢券。');
  }
  const rawText = await response.text();
  // 防止 Java 64 位 Long 订单 ID 被 JSON.parse 舍入精度
  const safeText = rawText.replace(/"data"\s*:\s*(\d{15,})/g, '"data":"$1"');
  let payload = null;
  try {
    payload = JSON.parse(safeText);
  } catch {
    throw new Error(`秒杀接口返回异常（HTTP ${response.status}）`);
  }
  if (!response.ok || (payload && payload.success === false)) {
    throw new Error(payload?.errorMsg || payload?.error || `抢券失败（HTTP ${response.status}）`);
  }
  return { ...payload, data: payload?.data != null ? String(payload.data) : '' };
}

export function fetchSeckillOrderStatus(orderId, token = getStoredToken()) {
  return requestJson(`/voucher-order/${encodeURIComponent(String(orderId))}/status`, {
    method: 'GET',
    token,
  });
}
