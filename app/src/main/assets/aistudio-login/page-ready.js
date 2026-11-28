/*
 * Adapted from PG Proxy (https://github.com/print-yuhuan/PG-Proxy, MIT License)
 * Copyright (c) 2025 欤歡
 * Copyright (c) 2026 print-yuhuan and PG Proxy contributors
 * Isolated extension world: checks Playground prompt readiness only; never reads passwords or form values.
 */
(() => {
  const selector = [
    'ms-prompt-input textarea',
    'ms-autosize-textarea textarea',
    'textarea[placeholder*="prompt" i]',
    'textarea[aria-label*="prompt" i]',
    'textarea[placeholder*="提示"]',
    'textarea[aria-label*="提示"]',
    '[contenteditable="true"][aria-label*="prompt" i]',
    '[contenteditable="true"][aria-label*="提示"]'
  ].join(', ');
  let running = false;
  let lastState = null;

  async function report(ready) {
    if (ready === lastState && !ready) return;
    lastState = ready;
    await browser.runtime.sendMessage({ op: ready ? 'page_ready' : 'page_not_ready' });
  }

  async function poll() {
    if (running) return;
    running = true;
    try {
      if (location.origin !== 'https://aistudio.google.com' || !location.pathname.startsWith('/prompts/')) {
        await report(false);
        return;
      }
      const authuser = new URL(location.href).searchParams.get('authuser');
      if (authuser && authuser !== '0') {
        await report(false);
        return;
      }
      const visible = Array.from(document.querySelectorAll(selector)).some(
        el => el.getClientRects().length > 0 && !el.disabled && getComputedStyle(el).visibility !== 'hidden'
      );
      const dialog = Array.from(document.querySelectorAll('[role="dialog"], mat-dialog-container, dialog[open]')).some(
        el => el.getClientRects().length > 0
      );
      await report(Boolean(visible && !dialog));
    } catch (_) {
      // Never log web content, credentials, or account identifiers.
    } finally {
      running = false;
    }
  }

  setInterval(poll, 1500);
  poll();
})();
