// ui.js — DOM rendering and interaction. Goes through store.js; never calls the bridge directly.
// See AGENTS.md for the platform rules.

import * as store from './store.js';
import * as bridge from './bridge.js';

const $ = (id) => document.getElementById(id);

const ACCENTS = ['#3b82f6', '#10b981', '#f59e0b', '#ef4444', '#a855f7', '#ec4899'];

const PROMPTS = [
  'Add a search field at the top of the Demo tab that filters notes as I type.',
  'Group the saved notes by day with a date heading above each group.',
  'Add a reminder that uses scheduleNotification and explains how to enable precise alarms.'
];

let pendingPhoto = null;   // filename of a photo saved but not yet attached to a note
let toastTimer = null;
let onToastExpire = null;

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
    if (alarmPill) alarmPill.textContent = !nativeScheduler ? 'Unavailable in browser' : precise ? 'Allowed' : 'Access needed';
    if (alarmButton) alarmButton.hidden = !nativeScheduler || precise;
    if (alarmHint) alarmHint.textContent = !nativeScheduler
      ? 'Background reminders require the App² Android host.'
      : precise ? 'Scheduled reminders use precise Android alarms.' : 'Enable Alarms & reminders to schedule this test.';
    return nativeScheduler && precise;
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
    if (statusText) statusText.textContent = scheduled ? '⏰ Precise reminder scheduled for 1 minute from now.' : 'Reminder could not be scheduled. Check alarm and notification access.';
    if (statusBox) statusBox.hidden = false;
    toast(scheduled ? 'Precise reminder scheduled' : 'Reminder was not scheduled');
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

export async function refreshHostSettings() {
  const aiList = $('settings-ai-providers');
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

      if (aiList) {
        aiList.textContent = '';
        for (const p of status.providers || []) {
          const row = document.createElement('button');
          row.type = 'button';
          row.className = 'settings-row';
          const name = document.createElement('span');
          name.textContent = p.canAdd && !p.connected ? `Add ${p.name}` : p.name;
          const badge = document.createElement('span');
          const activeChoice = status.active === p.id || (status.active === 'combined' && p.enabled);
          badge.className = `settings-badge${p.enabled ? ' active' : ''}`;
          badge.textContent = activeChoice && p.enabled
            ? 'Active'
            : p.enabled ? 'Enabled' : p.connected ? 'Hidden' : 'Set up';
          row.append(name, badge);
          row.onclick = () => bridge.hostSettings.openProvider(p.id, currentThemePayload()).catch((err) => toast(err.message));
          aiList.appendChild(row);
        }
      }
      if (aiFallback) aiFallback.hidden = true;
      if (aiStatus) {
        const hasEnabled = (status.providers || []).some((p) => p.enabled);
        aiStatus.textContent = hasEnabled
          ? (status.aiGranted ? 'Connected providers are available to this app.' : 'Connected providers will ask for per-app AI access when used.')
          : 'Choose a provider above to connect or enable it for this app.';
      }

      if (notifBtn) {
        notifBtn.hidden = !status.notifications;
        notifBtn.onclick = () => bridge.hostSettings.openNotifications(currentThemePayload()).catch((err) => toast(err.message));
      }
      if (notifBadge) {
        const ok = bridge.hasNotificationPermission() && (!bridge.canScheduleWhileClosed || bridge.canScheduleExactly());
        notifBadge.textContent = ok ? 'Ready' : 'Action needed';
        notifBadge.className = `settings-badge${ok ? ' active' : ''}`;
      }
      if (backupBtn) {
        backupBtn.hidden = !status.backup;
        backupBtn.onclick = () => bridge.hostSettings.openBackup(currentThemePayload()).catch((err) => toast(err.message));
      }
      if (permBtn) {
        permBtn.hidden = !status.permissions;
        permBtn.onclick = () => bridge.hostSettings.openPermissions(currentThemePayload()).catch((err) => toast(err.message));
      }
    } catch (err) {
      if (aiStatus) aiStatus.textContent = err.message || 'Host settings could not be loaded.';
    }
  } else {
    if (aiList) aiList.textContent = '';
    const canFallbackAi = await bridge.ai.settingsSupported?.().catch(() => false);
    if (aiFallback) {
      aiFallback.hidden = !canFallbackAi;
      aiFallback.onclick = () => bridge.ai.openSettings().catch((err) => toast(err.message));
    }
    if (aiStatus) {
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
          : 'Opens native App² update review or source linking.';
      }
      const btn = $('settings-btn-updates');
      if (btn) btn.onclick = () => bridge.updates.open().catch((err) => toast(err.message));
    }
  }
}

export function initSettings() {
  document.querySelectorAll('[data-theme-mode]').forEach((btn) => {
    btn.onclick = () => {
      const mode = store.setTheme(btn.dataset.themeMode);
      applyTheme(mode);
    };
  });
  colorSchemeQuery?.addEventListener('change', () => {
    if (store.theme() === 'system') applyTheme('system');
  });
  applyTheme(store.theme());
  refreshHostSettings();
}
