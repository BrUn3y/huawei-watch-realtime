'use strict';

const $ = (id) => document.getElementById(id);
const previewFrame = $('preview-frame');
const previewControls = $('preview-controls');
const previewToggle = $('preview-toggle');
const zoneButtons = previewControls.querySelectorAll('[data-zone]');

window.addEventListener('message', (event) => {
  if (event.origin !== location.origin || event.source !== previewFrame.contentWindow ||
      event.data?.type !== 'wristwave-preview-state') return;
  const { zone, paused } = event.data;
  for (const button of zoneButtons) {
    button.setAttribute('aria-pressed', String(button.dataset.zone === zone));
  }
  previewToggle.textContent = paused ? 'Resume' : 'Pause';
  previewControls.disabled = false;
});

previewControls.addEventListener('click', (event) => {
  const button = event.target.closest('button');
  if (!button) return;
  previewFrame.contentWindow.postMessage({
    type: 'wristwave-preview-control',
    zone: button.dataset.zone,
    togglePaused: button === previewToggle,
  }, location.origin);
});

previewFrame.src = './live.html?preview=1';

// --- Copy buttons for code blocks ---
document.querySelectorAll('.copy-btn').forEach((btn) => {
  btn.addEventListener('click', async () => {
    const targetId = btn.dataset.copy;
    const el = $(targetId);
    if (!el) return;
    try {
      await navigator.clipboard.writeText(el.textContent.trim());
      const prev = btn.textContent;
      btn.textContent = 'Copied!';
      setTimeout(() => { btn.textContent = prev; }, 1600);
    } catch {
      btn.textContent = 'Press Ctrl+C';
    }
  });
});
