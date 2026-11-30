/*
 * Adapted from PG Proxy (https://github.com/print-yuhuan/PG-Proxy, MIT License)
 * Copyright (c) 2025 欤歡
 * Copyright (c) 2026 print-yuhuan and PG Proxy contributors
 */
const BRIDGE_APP = 'aistudio_login_bridge';
const REQUIRED_COOKIES = ['SAPISID', '__Secure-1PAPISID', '__Secure-3PAPISID', '__Secure-1PSID'];

let selectedAuthUser = '0';
let readyPage = null;
let revision = 0;
let reportSequence = 0;
let port = null;

function ensurePort() {
  if (port) return port;
  try {
    port = browser.runtime.connectNative(BRIDGE_APP);
    const connectedPort = port;
    connectedPort.onDisconnect.addListener(() => {
      if (port === connectedPort) port = null;
    });
    connectedPort.onMessage.addListener((message) => {
      if (!message || message.op !== 'extract_cookies' || port !== connectedPort) return;
      return handleExtractCookies(message, connectedPort);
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
      const authUser = String(header.value);
      if (authUser !== selectedAuthUser) {
        selectedAuthUser = authUser;
        invalidateReadyPage();
      }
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

function invalidateReadyPage() {
  const previous = readyPage;
  readyPage = null;
  revision++;
  reportSequence++;
  if (previous) postToApp({ op: 'ready_state', url: previous.url, ready: false, revision });
}

browser.cookies.onChanged.addListener(({ cookie }) => {
  if (REQUIRED_COOKIES.includes(cookie.name) && /(^|\\.)google\\.com$/i.test(cookie.domain)) {
    invalidateReadyPage();
  }
});

browser.runtime.onMessage.addListener(async (message, sender) => {
  if (!message || sender.frameId !== 0 || !sender.tab?.active || !Number.isInteger(sender.tab.id)) return;
  if (message.op !== 'page_ready' && message.op !== 'page_not_ready') return;

  const { url, tab } = sender;
  if (readyPage && (readyPage.tabId !== tab.id || readyPage.url !== url)) {
    invalidateReadyPage();
  }
  const sequence = ++reportSequence;
  let ready = false;
  try {
    ready = message.op === 'page_ready' && isValidPlaygroundUrl(url) &&
      selectedAuthUser === '0' && await hasRequiredCookies();
  } catch (_) {
    ready = false;
  }
  if (sequence !== reportSequence) return;
  if (ready) {
    if (!readyPage) readyPage = { url, tabId: tab.id };
  } else if (readyPage) {
    invalidateReadyPage();
    return;
  }
  postToApp({ op: 'ready_state', url, ready, revision });
});

async function handleExtractCookies(message, sourcePort) {
  const reply = (payload) => {
    if (port !== sourcePort) return;
    try {
      sourcePort.postMessage({
        ...payload,
        epoch: message.epoch,
        requestId: message.requestId,
        revision: message.revision
      });
    } catch (_) {
      return;
    }
  };
  const page = readyPage;
  const isCurrent = () => page && page === readyPage &&
    page.url === message.url && message.revision === revision &&
    selectedAuthUser === '0' && isValidPlaygroundUrl(page.url);

  try {
    if (!isCurrent()) {
      reply({ op: 'extract_error', reason: 'session_changed' });
      return;
    }
    const rawCookies = await browser.cookies.getAll({ domain: 'google.com' });
    const currentTab = await browser.tabs.get(page.tabId).catch(() => null);
    if (!isCurrent() || !currentTab?.active || currentTab.url !== page.url) {
      reply({ op: 'extract_error', reason: 'session_changed' });
      return;
    }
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
      reply({ op: 'extract_error', reason: 'missing_cookies' });
      return;
    }
    reply({ op: 'cookies_payload', cookies: minimal });
  } catch (_) {
    reply({ op: 'extract_error', reason: 'capture_error' });
  }
}
