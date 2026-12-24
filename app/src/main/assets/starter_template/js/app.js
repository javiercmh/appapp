// app.js — entry point. Boots the app, handles tab navigation and notifications.
// Platform rules and the bridge API are in AGENTS.md in this workspace.
//
// Loaded as <script type="module">, which defers execution — DOMContentLoaded has usually already
// fired by now, so setup runs at top level rather than inside a listener. See AGENTS.md §1.

import * as store from './store.js';
import * as bridge from './bridge.js';
import * as ui from './ui.js';
import { initAiDemo } from './ai-demo.js';
import { installBack, openDialogs, cancelDialog } from './back.js';

const $ = (id) => document.getElementById(id);

// --- Tab navigation ---

function initTabs() {
  document.querySelectorAll('.tab').forEach((tab) => {
    tab.onclick = () => {
      document.querySelectorAll('.tab').forEach((t) => t.classList.remove('active'));
      document.querySelectorAll('.pane').forEach((p) => p.classList.remove('active'));
      tab.classList.add('active');
      $(`pane-${tab.dataset.pane}`).classList.add('active');

      if (tab.dataset.pane === 'guide') { ui.renderFiles(); ui.renderConsole(); }
      if (tab.dataset.pane === 'demo') refreshNotifications();
      if (tab.dataset.pane === 'settings') ui.refreshHostSettings();
      window.scrollTo(0, 0);
    };
  });
}

// Android Back closes the topmost dialog, then returns to the Demo tab. Only from there does it close the app.
function initBack() {
  installBack({
    isOpen: () => openDialogs().length > 0 || !$('pane-demo').classList.contains('active'),
    closeTop() {
      const dialog = openDialogs().at(-1);
      if (dialog) cancelDialog(dialog);
      else document.querySelector('.tab[data-pane="demo"]').click();
    }
  });
}

// Hide bottom chrome only for the on-screen keyboard, not merely because a field has focus.
function initKeyboardHandling() {
  let nativeImeVisible = null;
  let baselineHeight = window.visualViewport?.height || window.innerHeight;
  let baselineWidth = window.innerWidth;
  const viewportHeight = () => window.visualViewport?.height || window.innerHeight;
  const setKeyboardVisible = (visible) => document.body.classList.toggle('kb', visible);

  addEventListener('app2:insets', (e) => {
    if (typeof e.detail?.imeVisible !== 'boolean') return;
    nativeImeVisible = e.detail.imeVisible;
    setKeyboardVisible(nativeImeVisible);
  });

  const updateFromViewport = () => {
    if (nativeImeVisible !== null) return;
    const width = window.innerWidth;
    const height = viewportHeight();
    if (Math.abs(width - baselineWidth) > 80) {
      baselineWidth = width;
      baselineHeight = height;
      setKeyboardVisible(false);
      return;
    }
    const visible = baselineHeight - height > 120;
    setKeyboardVisible(visible);
    if (!visible) baselineHeight = height;
  };

  window.visualViewport?.addEventListener('resize', updateFromViewport);
  addEventListener('resize', updateFromViewport);
  updateFromViewport();
}

// --- Notification permission ---
// requestNotificationPermission() returns before the user answers, so never trust its return
// value. The host fires `app2:notifperm` with the real outcome; polling is only a fallback.

let permPoll = null;

function refreshNotifications() {
  const granted = bridge.hasNotificationPermission();
  const pill = $('notif-pill');
  const btnNotif = $('btn-notif');
  const controls = $('notif-controls');

  if (pill) {
    pill.textContent = granted ? 'Active' : 'Off';
  }
  if (btnNotif) {
    btnNotif.hidden = granted;
  }
  if (controls) {
    controls.hidden = !granted;
  }
  if (granted) {
    const hint = $('notif-hint');
    if (hint) hint.textContent = '';
    stopPolling();
  }
  return granted;
}

function stopPolling() {
  if (permPoll) { clearInterval(permPoll); permPoll = null; }
}

function initNotifications() {
  const btnNotif = $('btn-notif');
  if (btnNotif) {
    btnNotif.onclick = () => {
      bridge.requestNotificationPermission();
      const pill = $('notif-pill');
      if (pill) pill.textContent = 'Waiting for Android…';
      btnNotif.disabled = true;

      stopPolling();
      let waited = 0;
      permPoll = setInterval(() => {
        waited += 500;
        if (refreshNotifications()) {
          btnNotif.disabled = false;
        } else if (waited >= 30000) {
          stopPolling();
          btnNotif.disabled = false;
          const p = $('notif-pill');
          if (p) p.textContent = 'Off';
          const hint = $('notif-hint');
          if (hint) {
            hint.textContent =
              'Android did not grant it. If you dismissed the prompt twice, enable notifications in Settings → Apps → App².';
          }
        }
      }, 500);
    };
  }

  addEventListener('app2:notifperm', () => {
    const btn = $('btn-notif');
    if (btn) btn.disabled = false;
    refreshNotifications();
  });

  addEventListener('focus', refreshNotifications);
  addEventListener('pageshow', refreshNotifications);
  refreshNotifications();
}

// --- Boot ---

store.load();
initTabs();
initBack();
initKeyboardHandling();
ui.initComposer();
ui.initSwatches();
ui.initNotificationPlayground();
ui.initGuide();
ui.initTip();
ui.initSettings();
initNotifications();
initAiDemo(bridge, store);
['app2:settings', 'chimera:settings', 'app2:ai:connection', 'app2:updates', 'app2:notifperm', 'app2:alarmperm'].forEach((name) => {
  addEventListener(name, () => ui.refreshHostSettings());
});
const openSettingsTab = () => document.querySelector('.tab[data-pane="settings"]')?.click();
addEventListener('app2:open-settings', openSettingsTab);
// The request can arrive before this module runs; the host leaves a flag for that case.
if (window.app2OpenSettingsRequested) openSettingsTab();
document.addEventListener('visibilitychange', () => {
  if (!document.hidden) ui.refreshHostSettings();
});
ui.renderFeed();

console.log(`[Starter Demo] Ready — ${store.entries.length} notes, native bridge ${bridge.isNative ? 'connected' : 'unavailable (browser fallback)'}.`);
