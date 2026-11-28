/*
 * Adapted from PG Proxy (https://github.com/print-yuhuan/PG-Proxy, MIT License)
 * Copyright (c) 2025 欤歡
 * Copyright (c) 2026 print-yuhuan and PG Proxy contributors
 * Runs inside an isolated per-launch Gecko profile.
 * Reports Playground readiness only; extracts minimal Cookies only upon explicit user action.
 */
const BRIDGE_APP = 'aistudio_login_bridge';
const REQUIRED_COOKIES = ['SAPISID', '__Secure-1PAPISID', '__Secure-3PAPISID', '__Secure-1PSID'];

let selectedAuthUser = '0';
let lastReadyTabUrl = '';
let port = null;

function ensurePort() {
  if (port) return port;
  try {
    port = browser.runtime.connectNative(BRIDGE_APP);
    port.onDisconnect.addListener(() => {
      port = null;
    });
    port.onMessage.addListener(async (message) => {
      if (!message || message.op !== 'extract_cookies') return;
      await handleExtractCookies(message.epoch);
    });
  } catch (_) {
    port = null;
  }
  return port;
}

function postToApp(payload) {
  const activePort = ensurePort();
  if (!activePort) return;
  try {
    activePort.postMessage(payload);
  } catch (_) {
    port = null;
  }
}

ensurePort();

browser.webRequest.onBeforeSendHeaders.addListener(
  (details) => {
    const header = (details.requestHeaders || []).find(
      (h) => h.name && h.name.toLowerCase() === 'x-goog-authuser'
    );
    if (header && header.value != null) {
      selectedAuthUser = String(header.value);
    }
  },
  { urls: ['https://alkalimakersuite-pa.clients6.google.com/*/ListModels'] },
  ['requestHeaders']
);

function isValidPlaygroundUrl(rawUrl) {
  try {
    const url = new URL(rawUrl);
    if (url.origin !== 'https://aistudio.google.com') return false;
    if (!url.pathname.startsWith('/prompts/')) return false;
    if (url.searchParams.has('authuser') && url.searchParams.get('authuser') !== '0') return false;
    return true;
  } catch (_) {
    return false;
  }
}

async function hasRequiredCookies() {
  const cookies = await browser.cookies.getAll({ domain: 'google.com' });
  const names = new Set(cookies.filter((c) => c && c.value).map((c) => c.name));
  return REQUIRED_COOKIES.every((name) => names.has(name));
}

browser.runtime.onMessage.addListener(async (message, sender) => {
  if (!message || sender.frameId !== 0) return;
  if (message.op === 'page_not_ready') {
    lastReadyTabUrl = '';
    postToApp({ op: 'ready_state', ready: false, reason: 'not_playground' });
    return;
  }
  if (message.op !== 'page_ready') return;

  if (!isValidPlaygroundUrl(sender.url)) {
    lastReadyTabUrl = '';
    postToApp({ op: 'ready_state', ready: false, reason: 'not_playground' });
    return;
  }
  if (selectedAuthUser !== '0') {
    lastReadyTabUrl = '';
    postToApp({ op: 'ready_state', ready: false, reason: 'multi_account' });
    return;
  }
  try {
    const ok = await hasRequiredCookies();
    if (!ok) {
      lastReadyTabUrl = '';
      postToApp({ op: 'ready_state', ready: false, reason: 'missing_cookies' });
      return;
    }
    lastReadyTabUrl = sender.url;
    postToApp({ op: 'ready_state', ready: true, reason: 'ok' });
  } catch (_) {
    lastReadyTabUrl = '';
    postToApp({ op: 'ready_state', ready: false, reason: 'error' });
  }
});

async function handleExtractCookies(epoch) {
  try {
    if (!isValidPlaygroundUrl(lastReadyTabUrl)) {
      postToApp({ op: 'extract_error', epoch, reason: 'not_playground' });
      return;
    }
    if (selectedAuthUser !== '0') {
      postToApp({ op: 'extract_error', epoch, reason: 'multi_account' });
      return;
    }
    const rawCookies = await browser.cookies.getAll({ domain: 'google.com' });
    const minimal = [];
    const names = new Set();
    for (const c of rawCookies) {
      if (!c || !c.name || !c.value) continue;
      names.add(c.name);
      const item = {
        name: c.name,
        value: c.value,
        domain: c.domain,
        path: c.path || '/',
        secure: Boolean(c.secure),
        httpOnly: Boolean(c.httpOnly)
      };
      if (c.sameSite) item.sameSite = c.sameSite;
      if (typeof c.expirationDate === 'number') item.expirationDate = c.expirationDate;
      minimal.push(item);
    }
    if (!REQUIRED_COOKIES.every((name) => names.has(name))) {
      postToApp({ op: 'extract_error', epoch, reason: 'missing_cookies' });
      return;
    }
    postToApp({ op: 'cookies_payload', epoch, cookies: minimal });
  } catch (_) {
    postToApp({ op: 'extract_error', epoch, reason: 'capture_error' });
  }
}
