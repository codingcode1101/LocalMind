import { computed, ref } from 'vue';
import {
  fetchCurrentUser,
  getStoredToken,
  loginWithCode,
  logoutUser,
  sendSmsCode,
  setStoredToken,
  setUnauthorizedHandler,
} from '../api/http.js';

export function useAuth() {
  const token = ref(getStoredToken());
  const user = ref(null);
  const authLoading = ref(false);
  const authError = ref('');

  const isLoggedIn = computed(() => Boolean(token.value));

  function clearAuthState() {
    token.value = '';
    user.value = null;
    setStoredToken('');
  }

  setUnauthorizedHandler(() => {
    clearAuthState();
    authError.value = '登录状态已失效，请重新登录。';
  });

  async function restoreSession() {
    if (!token.value) return;
    authLoading.value = true;
    authError.value = '';
    try {
      const res = await fetchCurrentUser(token.value);
      user.value = res?.data || null;
    } catch (err) {
      clearAuthState();
      authError.value = err.message || '会话校验失败';
    } finally {
      authLoading.value = false;
    }
  }

  async function requestCode(phone) {
    authError.value = '';
    return sendSmsCode(phone);
  }

  async function loginBySms(phone, code) {
    authLoading.value = true;
    authError.value = '';
    try {
      const res = await loginWithCode(phone, code);
      const nextToken = typeof res?.data === 'string' ? res.data.trim() : '';
      if (!nextToken) {
        throw new Error('登录成功但未返回 Token。');
      }
      token.value = nextToken;
      setStoredToken(nextToken);
      const meRes = await fetchCurrentUser(nextToken);
      user.value = meRes?.data || { nickName: phone };
      return true;
    } catch (err) {
      authError.value = err.message || '登录失败';
      return false;
    } finally {
      authLoading.value = false;
    }
  }

  async function loginByToken(rawToken) {
    const trimmed = rawToken.trim();
    if (!trimmed) {
      authError.value = '请输入有效的登录 Token。';
      return false;
    }
    authLoading.value = true;
    authError.value = '';
    try {
      const meRes = await fetchCurrentUser(trimmed);
      token.value = trimmed;
      setStoredToken(trimmed);
      user.value = meRes?.data || { nickName: '调试用户' };
      return true;
    } catch (err) {
      authError.value = err.message || 'Token 校验失败';
      return false;
    } finally {
      authLoading.value = false;
    }
  }

  async function logout() {
    const current = token.value;
    clearAuthState();
    if (current) {
      await logoutUser(current).catch(() => {});
    }
  }

  return {
    token,
    user,
    isLoggedIn,
    authLoading,
    authError,
    clearAuthState,
    restoreSession,
    requestCode,
    loginBySms,
    loginByToken,
    logout,
  };
}
