// ui.js — DOM rendering and interaction. Goes through store.js; never calls the bridge directly.
// See AGENTS.md for the platform rules.

import * as store from './store.js';
import * as bridge from './bridge.js';
import { createBackupDialog } from './backup.js';
import { createUpdates } from './updates.js';

const updateScreens = createUpdates({ updates: bridge.updates, name: 'Starter Demo', toast: (message) => toast(message) });
updateScreens.start();

const $ = (id) => document.getElementById(id);

const ACCENTS = ['#3b82f6', '#10b981', '#f59e0b', '#ef4444', '#a855f7', '#ec4899'];

const PROMPTS = [
  'Add a search field at the top of the Demo tab that filters notes as I type.',
  'Group the saved notes by day with a date heading above each group.',
  'Add a reminder that uses scheduleNotification and asks for precise alarms only if it needs the exact time.'
];

let pendingPhoto = null;   // filename of a photo saved but not yet attached to a note
let toastTimer = null;
let onToastExpire = null;

const backupDialog = createBackupDialog({
  hostSettings: bridge.hostSettings,
  toast: (message) => toast(message),
  classes: {
    sheet: 'picker-sheet backup-sheet', sheetBody: 'picker-panel', handle: 'sheet-handle',
    dialog: 'picker-sheet', body: 'picker-panel', actions: 'sheet-actions',
    secondary: 'btn btn-ghost', danger: 'btn btn-danger'
  }
});

// --- Toast (replaces alert/confirm — see AGENTS.md §4) ---

export function toast(message, undoLabel = null, onUndo = null, onExpire = null) {
  runPendingExpiry();

  $('toast-text').textContent = message;
  const action = $('toast-action');
  action.hidden = !undoLabel;
  if (undoLabel) action.textContent = undoLabel;
  $('toast').hidden = false;

  onToastExpire = onExpire;
  action.onclick = () => {
    onToastExpire = null;
    clearTimeout(toastTimer);
    $('toast').hidden = true;
    if (onUndo) onUndo();
  };

  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => {
    $('toast').hidden = true;
    runPendingExpiry();
  }, undoLabel ? 5000 : 2500);
}

/** Runs a queued expiry callback exactly once (e.g. deleting a photo after the undo window). */
function runPendingExpiry() {
  const pending = onToastExpire;
  onToastExpire = null;
  if (pending) pending();
}

// --- Feed ---

export function renderFeed() {
  const feed = $('feed');
  feed.textContent = '';
  const entries = store.entries;

  $('entry-count').textContent = `${entries.length} ${entries.length === 1 ? 'note' : 'notes'}`;

  if (!entries.length) {
    const empty = document.createElement('div');
    empty.className = 'empty';
    empty.innerHTML = '<span>✨</span>Nothing saved yet. Write something above &mdash; it is saved to a real file on this phone.';
    feed.appendChild(empty);
    return;
  }

  entries.forEach((entry) => feed.appendChild(entryRow(entry)));
}

function entryRow(entry) {
  const row = document.createElement('div');
  row.className = 'entry';

  if (entry.photo) {
    const img = document.createElement('img');
    img.className = 'entry-photo';
    img.src = entry.photo;   // served straight from the workspace
    img.alt = '';
    row.appendChild(img);
  }

  const body = document.createElement('div');
  body.className = 'entry-body';

  const text = document.createElement('div');
  text.className = 'entry-text';
  text.textContent = entry.text;      // textContent, not innerHTML
  body.appendChild(text);

  const meta = document.createElement('div');
  meta.className = 'entry-meta';
  const when = document.createElement('span');
  when.textContent = relativeTime(entry.createdAt);
  meta.appendChild(when);
  body.appendChild(meta);
  row.appendChild(body);

  const del = document.createElement('button');
  del.className = 'entry-delete';
  del.textContent = '✕';
  del.setAttribute('aria-label', 'Delete note');
  del.onclick = () => deleteEntry(entry.id);
  row.appendChild(del);

  return row;
}

function deleteEntry(id) {
  let removed;
  try { removed = store.remove(id); } catch (error) { toast(error.message); return; }
  if (!removed) return;
  renderFeed();
  toast(
    'Note deleted',
    'Undo',
    () => {
      try { store.restore(removed.entry, removed.index); renderFeed(); }
      catch (error) { toast(error.message); }
    },
    () => store.discardPhoto(removed.entry)   // photo survives until undo expires
  );
}

function relativeTime(ts) {
  const mins = Math.floor((Date.now() - ts) / 60000);
  if (mins < 1) return 'just now';
  if (mins < 60) return `${mins} min ago`;
  const hours = Math.floor(mins / 60);
  if (hours < 24) return `${hours} h ago`;
  return new Date(ts).toLocaleDateString();
}

// --- Composer ---

export function initComposer() {
  const input = $('note-input');
  const fileInput = $('photo-input');
  const photoBtn = $('btn-photo');

  input.addEventListener('input', () => {
    input.classList.remove('invalid');
    $('note-hint').textContent = '';
  });

  photoBtn.onclick = () => fileInput.click();

  fileInput.onchange = async () => {
    const file = fileInput.files && fileInput.files[0];
    fileInput.value = '';           // so picking the same file twice still fires
    if (!file) return;
    try {
      pendingPhoto = await store.savePhoto(file);
      $('photo-thumb').src = pendingPhoto;
      $('photo-preview').hidden = false;
      photoBtn.textContent = '📷 Change photo';
    } catch (err) {
      toast(err.message);
    }
  };

  $('photo-remove').onclick = () => clearPhoto();

  $('btn-save').onclick = () => {
    const text = input.value.trim();
    if (!text) {
      input.classList.add('invalid');
      $('note-hint').textContent = 'Write something first';
      input.focus();
      return;
    }
    try { store.add({ text, photo: pendingPhoto }); }
    catch (error) { toast(error.message); return; }
    input.value = '';
    clearPhoto();
    renderFeed();
  };
}

function clearPhoto() {
  pendingPhoto = null;
  $('photo-preview').hidden = true;
  $('photo-thumb').removeAttribute('src');
  $('btn-photo').textContent = '📷 Add photo';
}

// --- Style & Notifications tab ---

export function applyAccent(hex) {
  document.documentElement.style.setProperty('--accent', hex);
  document.querySelectorAll('.swatch').forEach((el) => {
    el.classList.toggle('selected', el.dataset.hex === hex);
  });
}

export function initSwatches() {
  const wrap = $('swatches');
  ACCENTS.forEach((hex) => {
    const swatch = document.createElement('button');
    swatch.className = 'swatch';
    swatch.style.background = hex;
    swatch.dataset.hex = hex;
    swatch.setAttribute('aria-label', `Accent ${hex}`);
    swatch.onclick = () => { store.setAccent(hex); applyAccent(hex); };
    wrap.appendChild(swatch);
  });
  applyAccent(store.accent());
}

export function initNotificationPlayground() {
  const statusBox = $('notif-status-box');
  const statusText = $('notif-status-text');
  const cancelBtn = $('btn-notif-cancel');

  const TEST_REMINDER_ID = 721004;
  const alarmPill = $('alarm-pill');
  const alarmHint = $('alarm-hint');
  const alarmButton = $('btn-alarm-permission');

  function refreshAlarmPermission() {
    const nativeScheduler = bridge.canScheduleWhileClosed;
    const precise = bridge.canScheduleExactly();
    // Hosts below level 17 schedule nothing without exact access.
    const approximate = bridge.host.capabilities().inexactAlarms;
    if (alarmPill) alarmPill.textContent = !nativeScheduler ? 'Unavailable in browser' : precise ? 'Allowed' : approximate ? 'Optional' : 'Access needed';
    if (alarmButton) alarmButton.hidden = !nativeScheduler || precise;
    if (alarmHint) alarmHint.textContent = !nativeScheduler
      ? 'Background reminders require the App² Android host.'
      : precise ? 'Scheduled reminders use precise Android alarms.'
      : approximate ? 'Reminders arrive approximately on time. Enable Alarms & reminders for the exact time.'
      : 'Enable Alarms & reminders to schedule this test.';
    return nativeScheduler && (precise || approximate);
  }

  function scheduleTestNotification() {
    if (!bridge.hasNotificationPermission()) {
      toast('Turn on notifications above first');
      return;
    }
    if (!refreshAlarmPermission()) {
      toast('Enable precise reminders first');
      return;
    }
    const at = Date.now() + 60_000;
    const scheduled = bridge.scheduleNotification(TEST_REMINDER_ID, at, 'App² Demo', 'Your one-minute reminder arrived.');
    const when = bridge.canScheduleExactly() ? '1 minute' : 'about 1 minute';
    if (statusText) statusText.textContent = scheduled ? `⏰ Reminder scheduled for ${when} from now.` : 'Reminder could not be scheduled. Check alarm and notification access.';
    if (statusBox) statusBox.hidden = false;
    toast(scheduled ? 'Reminder scheduled' : 'Reminder was not scheduled');
  }

  const sampleBtn = $('btn-notif-sample');
  if (sampleBtn) {
    sampleBtn.onclick = () => {
      if (!bridge.hasNotificationPermission()) {
        toast('Turn on notifications above first');
        return;
      }
      bridge.notify('App² Demo', '✨ Sample notification from the native Android bridge!');
      toast('Sample notification sent');
    };
  }

  const btn1m = $('btn-notif-1m');
  if (btn1m) btn1m.onclick = scheduleTestNotification;

  alarmButton?.addEventListener('click', () => bridge.requestExactNotificationPermission());
  addEventListener('app2:alarmperm', refreshAlarmPermission);
  addEventListener('focus', refreshAlarmPermission);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') refreshAlarmPermission();
  });
  refreshAlarmPermission();

  if (cancelBtn) {
    cancelBtn.onclick = () => {
      const cancelled = bridge.cancelScheduledNotification(TEST_REMINDER_ID);
      if (statusBox) statusBox.hidden = true;
      toast(cancelled ? 'Scheduled reminder cancelled' : 'Could not cancel reminder');
    };
  }
}

// --- Guide tab ---

const FILE_ROLES = {
  'index.html': { icon: '🌐', desc: 'Web markup & UI shell', group: 'code' },
  'css/style.css': { icon: '🎨', desc: 'Theme & safe-area styles', group: 'code' },
  'js/ai-demo.js': { icon: '✨', desc: 'Recoverable AI request example', group: 'code' },
  'data/ai-demo.json': { icon: '💾', desc: 'Pending request and latest AI result', group: 'data' },
  'js/app.js': { icon: '⚡', desc: 'Entry point & bootstrap', group: 'code' },
  'js/ui.js': { icon: '🖌️', desc: 'DOM rendering & interactions', group: 'code' },
  'js/store.js': { icon: '💾', desc: 'Data persistence & preferences', group: 'code' },
  'js/bridge.js': { icon: '🔌', desc: 'Native Android bridge wrapper', group: 'code' },
  'manifest.json': { icon: '📦', desc: 'App metadata & settings', group: 'config' },
  'AGENTS.md': { icon: '🤖', desc: 'AI developer instructions', group: 'config' },
  'data/entries.json': { icon: '📝', desc: 'User saved notes database', group: 'data' },
  'app.log': { icon: '📜', desc: 'Runtime console logs', group: 'data' }
};

function getFileInfo(name) {
  if (FILE_ROLES[name]) return FILE_ROLES[name];
  const lower = name.toLowerCase();
  if (lower.endsWith('.html') || lower.endsWith('.htm')) return { icon: '🌐', desc: 'HTML document', group: 'code' };
  if (lower.endsWith('.css')) return { icon: '🎨', desc: 'Stylesheet', group: 'code' };
  if (lower.endsWith('.js') || lower.endsWith('.mjs')) return { icon: '⚡', desc: 'JavaScript module', group: 'code' };
  if (lower.endsWith('.json')) return { icon: '📄', desc: 'JSON data file', group: 'data' };
  if (lower.endsWith('.md') || lower.endsWith('.txt')) return { icon: '📝', desc: 'Documentation text', group: 'config' };
  if (/\.(png|jpe?g|gif|webp|svg|ico)$/i.test(name)) return { icon: '🖼️', desc: 'Image asset', group: 'data' };
  return { icon: '📄', desc: 'Project file', group: 'code' };
}

const FILE_GROUPS = [
  { id: 'code', title: '⚡ Core Code', badge: 'Source' },
  { id: 'config', title: '⚙️ App Config & Docs', badge: 'Config' },
  { id: 'data', title: '💾 Data & Media', badge: 'Runtime' }
];

export function renderFiles() {
  const container = $('file-list');
  container.textContent = '';
  const rawFiles = bridge.listFiles();

  const grouped = { code: [], config: [], data: [] };
  rawFiles.forEach((file) => {
    const info = getFileInfo(file.name);
    if (!grouped[info.group]) grouped[info.group] = [];
    grouped[info.group].push({ ...file, ...info });
  });

  FILE_GROUPS.forEach((grp) => {
    const items = grouped[grp.id] || [];
    if (!items.length) return;

    items.sort((a, b) => a.name.localeCompare(b.name));

    const groupEl = document.createElement('div');
    groupEl.className = 'file-group';

    const header = document.createElement('div');
    header.className = 'file-group-header';
    header.innerHTML = `<span>${grp.title}</span><span class="badge">${items.length} ${items.length === 1 ? 'file' : 'files'}</span>`;
    groupEl.appendChild(header);

    const list = document.createElement('div');
    list.className = 'file-list';

    items.forEach((file) => {
      const row = document.createElement('div');
      row.className = 'file-row';

      const main = document.createElement('div');
      main.className = 'file-row-main';

      const nameEl = document.createElement('span');
      nameEl.className = 'file-row-name';
      nameEl.textContent = `${file.icon} ${file.name}`;

      const descEl = document.createElement('span');
      descEl.className = 'file-row-desc';
      descEl.textContent = file.desc;

      main.append(nameEl, descEl);

      const sizeEl = document.createElement('span');
      sizeEl.className = 'file-row-size';
      sizeEl.textContent = formatBytes(file.size);

      row.append(main, sizeEl);
      list.appendChild(row);
    });

    groupEl.appendChild(list);
    container.appendChild(groupEl);
  });

  const stats = bridge.storageStats();
  $('storage-line').textContent =
    `This app uses ${formatBytes(stats.appFilesBytes)} across ${stats.appFilesCount} files · ${formatBytes(stats.usableSpaceBytes)} free on device`;
}

export function renderConsole() {
  const log = bridge.readFile('app.log');
  const lines = log.trim().split('\n').slice(-40);
  $('console-out').textContent = log.trim() ? lines.join('\n') : 'Nothing logged yet.';
  $('console-out').scrollTop = $('console-out').scrollHeight;
}

export function initGuide() {
  $('btn-log-refresh').onclick = () => renderConsole();
  $('btn-log-clear').onclick = () => { bridge.writeFile('app.log', ''); renderConsole(); };

  const wrap = $('prompts');
  PROMPTS.forEach((text) => {
    const btn = document.createElement('button');
    btn.className = 'prompt';
    btn.textContent = text;
    btn.onclick = () => copy(text);
    wrap.appendChild(btn);
  });
}

function copy(text) {
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(() => toast('Prompt copied'), () => fallbackCopy(text));
  } else {
    fallbackCopy(text);
  }
}

function fallbackCopy(text) {
  const area = document.createElement('textarea');
  area.value = text;
  area.style.position = 'fixed';
  area.style.opacity = '0';
  document.body.appendChild(area);
  area.select();
  try {
    document.execCommand('copy');
    toast('Prompt copied');
  } catch (err) {
    toast('Could not copy — select it manually');
  }
  document.body.removeChild(area);
}

function formatBytes(bytes) {
  if (!bytes) return '0 B';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1048576).toFixed(1)} MB`;
  return `${(bytes / 1073741824).toFixed(1)} GB`;
}

// --- Tip banner ---

export function showTip() { $('tip').hidden = false; }

export function initTip() {
  const dismiss = () => { store.dismissTip(); $('tip').hidden = true; };
  $('tip-dismiss').onclick = dismiss;
  const closeBtn = $('tip-close');
  if (closeBtn) closeBtn.onclick = dismiss;
  $('btn-show-tip').onclick = () => { store.resetTip(); showTip(); };
  if (!store.tipDismissed()) showTip();
}

// --- Settings tab ---

const colorSchemeQuery = window.matchMedia?.('(prefers-color-scheme: dark)');

function resolveThemeValue(mode) {
  if (mode === 'light' || mode === 'dark') return mode;
  return colorSchemeQuery?.matches ? 'dark' : 'light';
}

export function currentThemePayload() {
  const mode = store.theme();
  return { theme: resolveThemeValue(mode), followSystem: mode === 'system' };
}

export function applyTheme(mode = store.theme()) {
  const resolved = resolveThemeValue(mode);
  document.documentElement.dataset.theme = resolved;
  document.querySelectorAll('[data-theme-mode]').forEach((btn) => {
    const active = btn.dataset.themeMode === mode;
    btn.classList.toggle('active', active);
    btn.setAttribute('aria-pressed', String(active));
  });
  bridge.hostSettings.syncTheme(resolved, mode === 'system');
}

const PROVIDER_PATHS = {
  chatgpt: { fill: true, d: 'M22.28 9.82a5.98 5.98 0 0 0-.52-4.91 6.05 6.05 0 0 0-6.51-2.9A6.07 6.07 0 0 0 4.98 4.18a5.98 5.98 0 0 0-4 2.9 6.05 6.05 0 0 0 .75 7.1 5.98 5.98 0 0 0 .51 4.91 6.05 6.05 0 0 0 6.51 2.9A5.98 5.98 0 0 0 13.26 24a6.06 6.06 0 0 0 5.77-4.21 5.99 5.99 0 0 0 4-2.9 6.06 6.06 0 0 0-.75-7.07Zm-9.02 12.61a4.48 4.48 0 0 1-2.88-1.04l.14-.08 4.78-2.76a.79.79 0 0 0 .39-.68v-6.74l2.02 1.17a.07.07 0 0 1 .04.05v5.58a4.5 4.5 0 0 1-4.49 4.5ZM3.6 18.3a4.47 4.47 0 0 1-.54-3.01l.14.08 4.78 2.76a.77.77 0 0 0 .78 0l5.84-3.37v2.33a.08.08 0 0 1-.03.06L9.74 19.95a4.5 4.5 0 0 1-6.14-1.65ZM2.34 7.9A4.49 4.49 0 0 1 4.71 5.92V11.6a.77.77 0 0 0 .39.68l5.81 3.35-2.02 1.17a.08.08 0 0 1-.07 0L4 14.01a4.5 4.5 0 0 1-1.66-6.12Zm16.6 3.85-5.84-3.39L15.12 7.2a.08.08 0 0 1 .07 0l4.83 2.79a4.49 4.49 0 0 1-.68 8.1v-5.68a.79.79 0 0 0-.41-.66Zm2.01-3.02-.14-.09-4.77-2.78a.78.78 0 0 0-.79 0L9.41 9.23V6.9a.07.07 0 0 1 .03-.06l4.83-2.79a4.5 4.5 0 0 1 6.68 4.66ZM8.31 12.86l-2.02-1.16a.08.08 0 0 1-.04-.06V6.07a4.5 4.5 0 0 1 7.38-3.45l-.14.08-4.79 2.76a.79.79 0 0 0-.39.68v6.72Zm1.1-2.36 2.6-1.5 2.61 1.5v3l-2.6 1.5-2.61-1.5v-3Z' },
  openrouter: { fill: false, d: 'M3 12h17m-5-5 5 5-5 5M3 4h5l4 8M3 20h5l4-8' },
  gemini: { fill: true, d: 'M12 2C12.8 7.2 16.8 11.2 22 12c-5.2.8-9.2 4.8-10 10-.8-5.2-4.8-9.2-10-10 5.2-.8 9.2-4.8 10-10Z' },
  claude: { fill: true, d: 'M7 14c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2Zm5.65-4C11.83 7.67 9.61 6 7 6a6 6 0 1 0 5.65 8H17v4h4v-4h2v-4H12.65Z' },
  custom: { fill: true, d: 'M20 4H4c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V6c0-1.1-.9-2-2-2Zm0 14H4V8h16v10Zm-8-4H8v-2h4v2Zm6 0h-4v-2h4v2Z' }
};

const PROVIDER_SUMMARIES = {
  chatgpt: 'Sign in with your ChatGPT account',
  openrouter: 'Connect with an OpenRouter API key',
  gemini: 'Connect with a Google AI Studio API key',
  claude: 'Connect with a Claude API key',
  custom: 'Use your own compatible server'
};

let servicesExpanded = false;
let availableProviderCount = 0;

function makeIcon(d, fill, extraClass = '') {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('class', `icon-svg ${fill ? 'icon-fill' : 'icon-stroke'}${extraClass ? ` ${extraClass}` : ''}`);
  const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
  path.setAttribute('d', d);
  svg.appendChild(path);
  return svg;
}

function makeProviderBadge(id, className) {
  const kind = id.startsWith('custom') ? 'custom' : id;
  const spec = PROVIDER_PATHS[kind] || PROVIDER_PATHS.custom;
  const box = document.createElement('span');
  box.className = className;
  box.setAttribute('aria-hidden', 'true');
  box.appendChild(makeIcon(spec.d, spec.fill));
  return box;
}

function paintAiShell(connectedCount) {
  const header = $('settings-ai-header');
  const icon = $('settings-ai-header-icon');
  const body = $('settings-ai-body');
  const open = connectedCount > 0 && servicesExpanded;
  if (body) body.hidden = !open;
  if (header) header.setAttribute('aria-expanded', String(open));
  if (icon) {
    const d = !connectedCount ? 'M12 5v14M5 12h14' : open ? 'm18 15-6-6-6 6' : 'm6 9 6 6 6-6';
    icon.replaceChildren(makeIcon(d, false));
  }
}

const servicesSupported = bridge.ai.services ? bridge.ai.services.supported() : Promise.resolve(false);
let servicesListing = null;
// Adding a service is the consent to send it content, so say what is sent the first time.
function acceptAiNotice() {
  const added = servicesListing?.services.some((s) => s.status !== 'not_connected');
  if (!servicesListing || added || store.aiNoticeSeen()) return Promise.resolve(true);
  const dialog = $('settings-ai-notice');
  dialog.returnValue = '';
  dialog.showModal();
  return new Promise((resolve) => dialog.addEventListener('close', () => {
    const accepted = dialog.returnValue === 'continue';
    if (accepted) store.setAiNoticeSeen();
    resolve(accepted);
  }, { once: true }));
}

async function openProvider(id) {
  if (!await acceptAiNotice()) return;
  const open = servicesListing
    ? bridge.ai.services.connect(id)
    : bridge.hostSettings.openProvider(id, currentThemePayload());
  return open.catch((err) => toast(err.message));
}

// With ai.services this page also offers removal, which is how the user withdraws this app's AI access.
function manageProvider(provider) {
  if (!servicesListing) return openProvider(provider.id);
  const dialog = $('settings-ai-manage');
  $('settings-ai-manage-title').textContent = provider.name;
  const change = $('settings-ai-manage-change');
  change.textContent = provider.id === 'chatgpt' ? 'Sign in again' : 'Change key';
  change.onclick = () => { dialog.close(); openProvider(provider.id); };
  $('settings-ai-manage-remove').onclick = async () => {
    dialog.close();
    try {
      await bridge.ai.services.disconnect(provider.id);
    } catch (err) {
      toast(err.message);
    }
    refreshHostSettings();
  };
  dialog.showModal();
}

export async function refreshHostSettings() {
  const aiHeader = $('settings-ai-header');
  const aiSummary = $('settings-ai-summary');
  const aiList = $('settings-ai-providers');
  const aiAdd = $('settings-ai-add');
  const aiAvailable = $('settings-ai-available');
  const aiPicker = $('settings-ai-picker');
  const aiFallback = $('settings-ai-fallback');
  const aiStatus = $('settings-ai-status');
  const notifBtn = $('settings-btn-notifications');
  const notifBadge = $('settings-notif-badge');
  const backupBtn = $('settings-btn-backup');
  const permBtn = $('settings-btn-permissions');
  const deviceStatus = $('settings-device-status');
  const updatesCard = $('settings-updates-card');
  const updatesLabel = $('settings-updates-label');
  const updatesBadge = $('settings-updates-badge');
  const updatesNote = $('settings-updates-note');

  if (bridge.hostSettings.available) {
    try {
      const status = await bridge.hostSettings.status();
      if (deviceStatus) deviceStatus.hidden = true;
      // Hosts with ai.services let this page draw its own list. A minimal version: status plus Connect.
      // A fuller one (details, models, disconnect) is in the LingoMage subapp.
      servicesListing = null;
      if (await servicesSupported) {
        try {
          servicesListing = await bridge.ai.services.list();
          status.providers = servicesListing.services.map((s) => ({
            id: s.id, name: s.name, enabled: s.enabled, connected: s.status !== 'not_connected'
          }));
          if (servicesListing.maxCustomEndpoints > servicesListing.services.filter((s) => s.kind === 'custom').length) {
            status.providers.push({ id: 'custom:new', name: '', connected: false, enabled: false, canAdd: true });
          }
        } catch { /* falls back to the host's own list */ }
      }

      const connectedRows = [];
      const availableRows = [];
      const enabledNames = [];
      const connectedNames = [];
      for (const p of status.providers || []) {
        const isConnected = Boolean(p.connected && !p.canAdd);
        if (isConnected) {
          connectedNames.push(p.name);
          if (p.enabled) enabledNames.push(p.name);
          const row = document.createElement('button');
          row.type = 'button';
          row.className = 'settings-row settings-service-row';
          const text = document.createElement('span');
          text.className = 'settings-service-text';
          const title = document.createElement('span');
          title.textContent = p.name;
          const activeChoice = status.active === p.id || (status.active === 'combined' && p.enabled);
          const state = document.createElement('span');
          state.className = `settings-service-state${p.enabled ? ' is-connected' : ''}`;
          state.textContent = !p.enabled ? 'Hidden' : activeChoice ? 'Active' : 'Connected';
          text.append(title, state);
          row.append(makeProviderBadge(p.id, 'settings-service-icon'), text, makeIcon('m9 6 6 6-6 6', false, 'settings-chevron'));
          row.onclick = () => manageProvider(p);
          connectedRows.push(row);
        } else {
          const kind = p.id.startsWith('custom') ? 'custom' : p.id;
          const row = document.createElement('button');
          row.type = 'button';
          row.className = 'picker-row';
          const text = document.createElement('span');
          text.className = 'settings-service-text';
          const title = document.createElement('span');
          title.className = 'picker-title';
          title.textContent = p.canAdd ? 'Custom endpoint' : p.name;
          const desc = document.createElement('span');
          desc.className = 'picker-desc';
          desc.textContent = PROVIDER_SUMMARIES[kind] || '';
          text.append(title, desc);
          row.append(makeProviderBadge(p.id, 'picker-icon'), text, makeIcon('m9 6 6 6-6 6', false, 'settings-chevron'));
          row.onclick = () => {
            aiPicker?.close?.();
            openProvider(p.id);
          };
          availableRows.push(row);
        }
      }
      availableProviderCount = availableRows.length;
      if (aiList) aiList.replaceChildren(...connectedRows);
      if (aiAvailable) aiAvailable.replaceChildren(...availableRows);
      if (aiAdd) aiAdd.hidden = !availableRows.length;
      if (aiSummary) {
        aiSummary.textContent = !connectedRows.length
          ? 'No services added'
          : enabledNames.length
            ? `${enabledNames.join(', ')} · available`
            : `${connectedNames.join(', ')} · hidden from this app`;
      }
      if (aiHeader) aiHeader.disabled = false;
      paintAiShell(connectedRows.length);
      if (!availableRows.length && aiPicker?.open) aiPicker.close();
      if (aiFallback) aiFallback.hidden = true;
      if (aiStatus) {
        const hasEnabled = enabledNames.length > 0;
        aiStatus.hidden = !connectedRows.length;
        if (connectedRows.length) {
          aiStatus.textContent = hasEnabled
            ? (status.aiGranted ? 'Connected providers are available to this app.' : 'Connected providers will ask for per-app AI access when used.')
            : 'The connected services are turned off for this app.';
        }
      }

      if (notifBtn) {
        notifBtn.hidden = !status.notifications;
        notifBtn.onclick = () => bridge.hostSettings.openNotifications(currentThemePayload()).catch((err) => toast(err.message));
      }
      if (notifBadge) {
        // Exact access is optional wherever the host can schedule approximately.
        const ok = bridge.hasNotificationPermission()
          && (!bridge.canScheduleWhileClosed || bridge.host.capabilities().inexactAlarms || bridge.canScheduleExactly());
        notifBadge.textContent = ok ? 'Ready' : 'Action needed';
        notifBadge.className = `settings-badge${ok ? ' active' : ''}`;
      }
      if (backupBtn) {
        backupBtn.hidden = !status.backup;
        backupBtn.onclick = status.dataBackup
          ? () => backupDialog.open()
          : () => bridge.hostSettings.openBackup(currentThemePayload()).catch((err) => toast(err.message));
      }
      if (permBtn) {
        permBtn.hidden = !status.permissions;
        permBtn.onclick = () => bridge.hostSettings.openPermissions(currentThemePayload()).catch((err) => toast(err.message));
      }
    } catch (err) {
      if (aiSummary) aiSummary.textContent = err.message || 'Host settings could not be loaded.';
    }
  } else {
    availableProviderCount = 0;
    if (aiList) aiList.textContent = '';
    if (aiAvailable) aiAvailable.textContent = '';
    if (aiAdd) aiAdd.hidden = true;
    const canFallbackAi = await bridge.ai.settingsSupported?.().catch(() => false);
    if (aiSummary) aiSummary.textContent = canFallbackAi ? 'Managed by App²' : 'Unavailable in browser';
    if (aiHeader) aiHeader.disabled = true;
    paintAiShell(0);
    if (aiFallback) {
      aiFallback.hidden = !canFallbackAi;
      aiFallback.onclick = () => bridge.ai.openSettings().catch((err) => toast(err.message));
    }
    if (aiStatus) {
      aiStatus.hidden = false;
      aiStatus.textContent = canFallbackAi
        ? 'Open host AI settings above to manage connections.'
        : 'Host AI settings are unavailable in browser previews.';
    }
    if (notifBtn) {
      const canOpenNotifs = bridge.isNative;
      notifBtn.hidden = !canOpenNotifs;
      notifBtn.onclick = () => bridge.openNotificationSettings();
    }
    if (backupBtn) backupBtn.hidden = true;
    if (permBtn) permBtn.hidden = true;
    if (deviceStatus) deviceStatus.hidden = bridge.isNative;
  }

  if (updatesCard) {
    updatesCard.hidden = !bridge.updates.available;
    if (bridge.updates.available) {
      const uStatus = await bridge.updates.status().catch(() => null);
      if (updatesLabel) {
        updatesLabel.textContent = uStatus?.version ? `Version ${uStatus.version}` : 'Check for updates';
      }
      const hasUpdate = Boolean(uStatus?.availableVersion || uStatus?.hostAvailableVersion);
      if (updatesBadge) {
        updatesBadge.hidden = !hasUpdate;
        updatesBadge.textContent = uStatus?.availableVersion
          ? `Update ${uStatus.availableVersion}`
          : 'App² update';
      }
      if (updatesNote) {
        updatesNote.textContent = uStatus?.linked && uStatus.source
          ? `Update source: ${uStatus.source}`
          : 'Review and install updates.';
      }
      const btn = $('settings-btn-updates');
      if (btn) btn.onclick = () => updateScreens.open().catch((err) => toast(err.message));
      const pullToggle = $('pull-to-check-updates');
      if (pullToggle) pullToggle.checked = store.pullToCheckUpdates();
    }
  }
}

export function initSettings() {
  $('settings-ai-manage-cancel')?.addEventListener('click', () => $('settings-ai-manage').close());
  if (bridge.hostSettings.available) backupDialog.report();
  document.querySelectorAll('[data-theme-mode]').forEach((btn) => {
    btn.onclick = () => {
      const mode = store.setTheme(btn.dataset.themeMode);
      applyTheme(mode);
    };
  });
  $('settings-ai-header')?.addEventListener('click', () => {
    const count = $('settings-ai-providers')?.children.length || 0;
    if (!count) {
      if (availableProviderCount) $('settings-ai-picker')?.showModal?.();
    } else {
      servicesExpanded = !servicesExpanded;
      paintAiShell(count);
    }
  });
  $('settings-ai-add')?.addEventListener('click', () => {
    if (availableProviderCount) $('settings-ai-picker')?.showModal?.();
  });
  $('settings-ai-picker-close')?.addEventListener('click', () => $('settings-ai-picker')?.close?.());
  $('settings-ai-picker')?.addEventListener('click', (e) => {
    if (e.target === $('settings-ai-picker')) $('settings-ai-picker').close();
  });
  colorSchemeQuery?.addEventListener('change', () => {
    if (store.theme() === 'system') applyTheme('system');
  });
  updateScreens.attachPull({
    target: $('pane-demo'),
    enabled: () => store.pullToCheckUpdates()
  });
  const pullToggle = $('pull-to-check-updates');
  if (pullToggle) {
    pullToggle.checked = store.pullToCheckUpdates();
    pullToggle.addEventListener('change', (e) => store.setPullToCheckUpdates(e.target.checked));
  }
  applyTheme(store.theme());
  refreshHostSettings();
}
