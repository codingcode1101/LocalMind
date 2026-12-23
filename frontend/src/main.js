import { createApp } from 'vue';
import App from './App.vue';
import './styles/main.css';

const app = createApp(App);

app.config.errorHandler = (err, _instance, info) => {
  console.error('[LocalMind Vue Error]', info, err);
  window.__LOCALMIND_BOOT_ERROR__ = `${info}: ${err?.stack || err?.message || String(err)}`;
  const root = document.getElementById('app');
  if (root && !root.innerHTML.trim()) {
    const pre = document.createElement('pre');
    pre.id = 'boot-error';
    pre.style.cssText = 'padding:20px;color:#bf2f28;white-space:pre-wrap;font-size:13px;';
    pre.textContent = window.__LOCALMIND_BOOT_ERROR__;
    root.appendChild(pre);
  }
};

app.mount('#app');
