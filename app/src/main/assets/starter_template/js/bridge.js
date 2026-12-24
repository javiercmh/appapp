// bridge.js — the ONLY file that talks to the Android host.
// Platform rules and the full API are in AGENTS.md in this workspace.
//
// window.AndroidStorage, window.AndroidMemory and window.AndroidNotification are all the same
// native object. Browser previews use the local development server when present, otherwise localStorage.

const N = window.AndroidStorage || null;

export const isNative = !!N;

// Probe once. Once selected, a failed disk operation must never become a localStorage save.
function devRequest(action, params = {}, body) {
  const xhr = new XMLHttpRequest();
  const query = new URLSearchParams(params);
  xhr.open(body === undefined ? 'GET' : 'POST', `/__bridge/${action}?${query}`, false);
  if (body !== undefined) xhr.setRequestHeader('Content-Type', 'text/plain;charset=UTF-8');
  xhr.send(body);
  if (xhr.status !== 200) throw new Error(`Development storage ${action} failed (${xhr.status}).`);
  return xhr.responseText;
}
let DEV = null;
if (!N && !window.AppAI) {
  try {
    const info = JSON.parse(devRequest('info'));
    if (info.server === 'app2-demo-dev') DEV = info;
  } catch { /* Ordinary browser previews keep their localStorage backend. */ }
}
if (DEV?.mockAi) {
  const indicator = document.createElement('div');
  indicator.textContent = 'Development mock AI · offline · no ChatGPT usage';
  indicator.setAttribute('role', 'status');
  indicator.style.cssText = 'padding:8px;text-align:center;background:#fef3c7;color:#713f12';
  document.body.prepend(indicator);
}
function devWrite(action, params, body = '') {
  try { return JSON.parse(devRequest(action, params, body)) === true; }
  catch (error) { console.error(error); return false; }
}


// --- Native AI requests (available only in supported App² WebViews) ---
const AI = window.AppAI || null;
let aiCounter = 0;
const aiPending = new Map();
const aiResults = new Map();
if (AI) {
  window.addEventListener('message', (event) => {
    let message;
    try { message = JSON.parse(event.data); } catch { return; }
    if (message?.event === 'connection') {
      window.dispatchEvent(new CustomEvent('app2:ai:connection', { detail: message.data }));
      return;
    }
    if (message?.event === 'status') {
      window.dispatchEvent(new CustomEvent('app2:ai:status', { detail: { id: message.id, ...message.data } }));
      return;
    }
    if (message?.event !== 'complete' && message?.event !== 'error') return;
    const request = aiResults.get(message.id);
    if (request) {
      request.done = true;
      request.value = message.data;
      request.error = message.event === 'error' ? message.data : null;
      request.resolve?.(request);
      request.notify?.(request);
    }
  });
}

function aiCall(action, extra = {}) {
  if (!AI && DEV?.mockAi) {
    return fetch('/__bridge/ai', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action, ...extra }),
    }).then(async (response) => {
      const value = await response.json();
      if (!response.ok) throw Object.assign(new Error(value.error?.message || 'Development mock failed.'), { code: value.error?.code || 'service' });
      return value;
    });
  }
  if (!AI) return Promise.reject(new Error('AI is unavailable in this browser.'));
  const id = `ai-${Date.now()}-${++aiCounter}`;
  return new Promise((resolve, reject) => {
    aiPending.set(id, { resolve, reject });
    AI.postMessage(JSON.stringify({ id, action, ...extra }));
    setTimeout(() => {
      const pending = aiPending.get(id);
      if (pending) { aiPending.delete(id); reject(new Error('AI request timed out.')); }
    }, 30000);
  }).then((response) => {
    if (response.type === 'error') {
      const error = new Error(response.data?.message || String(response.data));
      error.code = response.data?.code || 'service';
      throw error;
    }
    return response.data;
  });
}

if (AI) {
  AI.onmessage = (event) => {
    let response;
    try { response = JSON.parse(event.data); } catch { return; }
    const pending = aiPending.get(response.id);
    if (!pending) return;
    aiPending.delete(response.id);
    pending.resolve(response);
  };
}

// Operation sessions and openSettings need a newer host. The capability answer is cached only when
// it is confirmed: {sessions:1,...}, or the exact "unsupported command" response of hosts without
// sessions. Anything else (timeouts, service or malformed answers) rejects and is never treated as
// "unsupported".
let capabilitiesAnswer = null;
const UNSUPPORTED_COMMAND = 'Unsupported AI command.';
async function aiCapabilities() {
  if (capabilitiesAnswer !== null) return capabilitiesAnswer;
  try {
    const value = await aiCall('capabilities');
    if (value && value.sessions === 1) return (capabilitiesAnswer = value);
    throw Object.assign(new Error('Unexpected AI capabilities response.'), { code: 'invalid_response' });
  } catch (error) {
    if (error?.code === 'invalid_request' && error.message === UNSUPPORTED_COMMAND) return (capabilitiesAnswer = false);
    throw error;
  }
}
const aiSessionSupport = async () => !!(await aiCapabilities());

export const ai = {
  // Channel presence only; discover connection separately via providers().
  available: !!AI || !!DEV?.mockAi,
  developmentMock: !AI && !!DEV?.mockAi,
  // -> {providers:[{id,name,connected}]}: the host exposes ChatGPT, OpenRouter, a custom endpoint or Combined.
  // Discover and pass the exposed ID; defaults below remain ChatGPT. No credentials.
  providers: () => aiCall('providers'),
  // -> {models:[{id,name,reasoningLevels,group?,label?,images?}]}. IDs are opaque; Combined names include source.
  // images: true = accepts images, false = text only, missing = unknown (still handle a provider error).
  models: (providerId = 'chatgpt') => aiCall('models', { providerId }),
  // -> request ID. Omit reasoningEffort for provider default; use advertised levels.
  // -> boolean. True when ai.start accepts images (host answer, or the development mock).
  imagesSupported: async () => (!AI && DEV?.mockAi ? true : !!(await aiCapabilities())?.images),
  // Optional title/body are short text for the native running-request notification, shown beside
  // the host-derived app name. They never affect the request.
  // Optional sessionId (from sessions.begin) lets the request run under an operation session.
  // Optional images: [{mimeType:'image/jpeg'|'image/png'|'image/webp', data: plain base64}], at most 4 (5 MiB
  // each, 10 MiB together). Needs a vision model; check imagesSupported() first.
  start: async ({ providerId = 'chatgpt', model, instructions = '', input, reasoningEffort, title, body, sessionId, images } = {}) => {
    const hasImages = Array.isArray(images) ? images.length > 0 : images != null;
    // Hosts without image support ignore the field, and the model would then answer about a photo it never saw.
    if (hasImages && !(await ai.imagesSupported())) {
      throw Object.assign(new Error('This host cannot send images to the AI. Update App².'), { code: 'unsupported' });
    }
    const data = { providerId, model, instructions, input, reasoningEffort };
    if (hasImages) data.images = images;
    if (title !== undefined) data.title = title;
    if (body !== undefined) data.body = body;
    if (sessionId !== undefined) data.sessionId = sessionId;
    const id = await aiCall('start', { data });
    const request = { id, done: false, value: null, error: null, listeners: new Set() };
    request.notify = (value) => request.listeners.forEach((listener) => listener(value));
    aiResults.set(id, request);
    if (!AI && DEV?.mockAi) window.dispatchEvent(new CustomEvent('app2:ai:status', { detail: { id, status: 'running' } }));
    return id;
  },
  // -> {id,done,value,error?}; native failures may reject with Error.code instead.
  // Poll persisted IDs here after recreation. Never serialize wrapper internals.
  result: async (id) => {
    const cached = aiResults.get(id);
    if (cached?.done) return cached;
    const value = await aiCall('result', { requestId: id });
    if (cached && value !== null) Object.assign(cached, { done: true, value });
    return cached || { id, done: value !== null, value };
  },
  // -> completed text. Only supports requests started in this page instance.
  // Resolves from the host's completion message, which reaches the page even after Android has
  // frozen its timers in the background (about a minute after it leaves the screen), so the next
  // step of an operation can start there. Polling remains as a fallback.
  wait: (id) => new Promise((resolve, reject) => {
    const request = aiResults.get(id);
    if (!request) { reject(new Error('Request not found.')); return; }
    let settled = false;
    const finish = (error, value) => {
      if (settled) return;
      settled = true;
      request.listeners.delete(onDone);
      error ? reject(error) : resolve(value);
    };
    const onDone = (result) => {
      if (!result?.done) return;
      if (result.error) finish(Object.assign(new Error(result.error.message), { code: result.error.code }));
      else finish(null, result.value);
    };
    if (request.done) { onDone(request); return; }
    request.listeners.add(onDone);
    const poll = async () => {
      if (settled) return;
      try {
        const result = await ai.result(id);
        if (result?.done) onDone(result);
        else setTimeout(poll, 400);
      } catch (error) { finish(error); }
    };
    poll();
  }),
  // Operation sessions: a bounded hold on the host's background service for a multi-request
  // operation. They start no inference and never promise that this page runs while it is suspended.
  sessions: {
    // -> boolean. Rejects on any answer that is not a confirmed yes or a confirmed "unsupported".
    // The host's answer also carries idle: "visible" (the idle window runs only while the app is on
    // screen) and maxOutputUnits (the longest answer text, in UTF-16 units, this device accepts).
    supported: aiSessionSupport,
    // Call from a user action while the page is visible, with the first request's real provider/model.
    // -> {sessionId}. Errors: permission, background_service, authentication, provider, invalid_request.
    begin: ({ providerId = 'chatgpt', model, title, body } = {}) => {
      const data = { providerId, model };
      if (title !== undefined) data.title = title;
      if (body !== undefined) data.body = body;
      return aiCall('beginSession', { data });
    },
    // -> true. Idempotent for your own session; not_found for an unknown or foreign id.
    end: (sessionId) => aiCall('endSession', { data: { sessionId } }),
  },
  // Manage this app's own AI services from its own UI; the host keeps credentials and sign-in native.
  // connect() shows the host's key sheet (or the ChatGPT browser sign-in) and returns once it is shown;
  // watch app2:ai:connection or call list() again for the outcome. Nothing returned is a secret.
  services: {
    // -> boolean: true only on hosts that implement these calls.
    supported: async () => { try { return !!(await aiCapabilities())?.services; } catch { return false; } },
    // -> {services:[{id,name,kind,status,connected,enabled,models?,allowPaid?,url?}],maxCustomEndpoints}
    list: () => aiCall('servicesList'),
    // providerId is a listed id, or 'custom:new' for a new custom endpoint. Call from a user action while visible.
    connect: (providerId) => aiCall('servicesConnect', { data: { providerId } }),
    setEnabled: (providerId, enabled) => aiCall('servicesSetEnabled', { data: { providerId, enabled } }),
    // models: array of model ids, or null for all models.
    setModels: (providerId, models) => aiCall('servicesSetModels', { data: { providerId, models } }),
    // Level 14: your own key form. Verifies the key with the provider, then App² stores it encrypted for this
    // app only. providerId: 'openrouter', 'gemini', 'claude', a custom endpoint id, or 'custom:new' with url
    // (and an optional name). Resolves {providerId}; errors carry code (authentication = wrong key, network,
    // timeout, invalid_url, too_many, empty_key, unknown_provider …). list() gives keyUrl, where to create a key.
    saveKey: (providerId, { key, url, name } = {}) => aiCall('servicesSaveKey', { data: { providerId, key: String(key ?? ''), url, name } }),
    // Applies at once: the host shows no confirmation, so ask the user in your own UI first.
    // Read allowPaid from list() afterwards.
    setAllowPaid: (allow) => aiCall('servicesAllowPaid', { data: { allow } }),
    disconnect: (providerId) => aiCall('servicesDisconnect', { data: { providerId } }),
    // -> {models:[{id,name,reasoningLevels}]}: everything the provider offers, not only the chosen ones.
    models: (providerId) => aiCall('servicesModels', { data: { providerId } }),
  },
  // Opening the host's AI provider settings (App² Settings → AI) over this app, so the user can
  // connect a provider without leaving it. Offer a "Set up AI" button when settingsSupported()
  // resolves true; otherwise tell the user where the setting is.
  // -> boolean. False in browsers and on hosts without it; rejects like sessions.supported().
  settingsSupported: async () => !!AI && !!(await aiCapabilities())?.settings?.includes?.('ai'),
  // -> true once the screen is shown. Call from a user action. Errors: unsupported, not_visible.
  // When the user connects or changes a provider, app2:ai:connection follows as usual.
  openSettings: () => aiCall('openSettings'),
  // Cancels and releases the native request; subsequent result() may be not_found.
  cancel: async (id) => { const result = await aiCall('cancel', { requestId: id }); aiResults.delete(id); return result; },
  // Release terminal results only after durable save or handled failure. -> true
  acknowledge: async (id) => { const result = await aiCall('acknowledge', { requestId: id }); aiResults.delete(id); return result; },
};

// --- Preferences (Android SharedPreferences) ---

export function savePref(key, value) {
  const text = typeof value === 'string' ? value : JSON.stringify(value);
  if (N) return N.saveState(key, text);
  if (DEV) return devWrite('saveState', { key }, text);
  localStorage.setItem(key, text);
  return true;
}

// Note: the native loadState has no optional-argument support — both args are always required.
export function loadPref(key, fallback = '') {
  if (N) return N.loadState(key, fallback);
  if (DEV) return devRequest('loadState', { key, fallback });
  const value = localStorage.getItem(key);
  return value === null ? fallback : value;
}

export function removePref(key) {
  if (N) return N.removeState(key);
  if (DEV) return devWrite('removeState', { key });
  localStorage.removeItem(key);
  return true;
}

// --- Files (workspace directory) ---

export function readFile(name) {
  if (N) return N.readFile(name);
  if (DEV) return devRequest('readFile', { name });
  return localStorage.getItem(`file:${name}`) || '';
}

// Objects are saved as compact JSON: pretty-printing makes files and saved versions much larger.
// Pass a string to control the exact text.
export function writeFile(name, content) {
  const text = typeof content === 'string' ? content : JSON.stringify(content);
  if (N) return N.writeFile(name, text);
  if (DEV) return devWrite('writeFile', { name }, text);
  localStorage.setItem(`file:${name}`, text);
  return true;
}

// Same as writeFile, but resolves to true/false later, so a large save blocks the page less.
// Writes keep their order, also relative to later synchronous file calls.
export function writeFileAsync(name, content) {
  const text = typeof content === 'string' ? content : JSON.stringify(content);
  if (N && typeof N.writeFileAsync === 'function') return N.writeFileAsync(name, text);
  try { return Promise.resolve(writeFile(name, text)); } catch (error) { return Promise.reject(error); }
}

// Appends one line (objects become one compact JSON line) to a bounded log such as
// `data/events.jsonl`. Past maxBytes the oldest whole lines are dropped.
export function appendFile(name, line, maxBytes = 1048576) {
  const text = typeof line === 'string' ? line : JSON.stringify(line);
  if (N && typeof N.appendFile === 'function') return N.appendFile(name, text, maxBytes);
  if (DEV) return devWrite('appendFile', { name, maxBytes }, text);
  // Hosts without appendFile, and plain browser previews: rewrite the file.
  let current = '';
  try { current = readFile(name) || ''; } catch { return false; }
  if (current && !current.endsWith('\n')) current += '\n';
  const next = text.endsWith('\n') ? text : `${text}\n`;
  if (current.length + next.length > maxBytes) {
    const keep = current.slice(current.length - Math.max(0, Math.floor(maxBytes / 2) - next.length));
    current = keep.slice(keep.indexOf('\n') + 1);
  }
  return writeFile(name, current + next);
}

// Binary write. Accepts a bare base64 payload or a full `data:...;base64,...` URL.
export function writeFileBase64(name, base64) {
  if (N) return N.writeFileBase64(name, base64);
  if (DEV) return devWrite('writeFileBase64', { name }, base64);
  localStorage.setItem(`file:${name}`, base64);
  return true;
}

export function deleteFile(name) {
  if (N) return N.deleteFile(name);
  if (DEV) return devWrite('deleteFile', { name });
  localStorage.removeItem(`file:${name}`);
  return true;
}

export function listFiles() {
  if (DEV) return JSON.parse(devRequest('listFiles'));
  if (N) {
    try {
      return JSON.parse(N.listFiles());
    } catch (err) {
      console.error('[bridge] Could not parse listFiles():', err);
      return [];
    }
  }
  return Object.keys(localStorage)
    .filter((k) => k.startsWith('file:'))
    .map((k) => ({ name: k.slice(5), size: (localStorage.getItem(k) || '').length, lastModified: Date.now() }));
}

export function storageStats() {
  if (DEV) return JSON.parse(devRequest('storageStats'));
  if (N) {
    try {
      return JSON.parse(N.getStorageStats());
    } catch (err) {
      console.error('[bridge] Could not parse getStorageStats():', err);
    }
  }
  return { usableSpaceBytes: 0, totalSpaceBytes: 0, appFilesCount: 0, appFilesBytes: 0 };
}

// --- Notifications ---

export function hasNotificationPermission() {
  if (N) return N.hasNotificationPermission();
  return 'Notification' in window && Notification.permission === 'granted';
}

// Fire-and-forget: the Android dialog is async, so this returns before the user answers.
// Listen for the `app2:notifperm` event on window for the real outcome.
export function requestNotificationPermission() {
  if (N) return N.requestNotificationPermission();
  if ('Notification' in window) {
    Notification.requestPermission().then((result) => {
      window.dispatchEvent(new CustomEvent('app2:notifperm', { detail: { granted: result === 'granted' } }));
    });
  }
  return false;
}

export function openNotificationSettings() {
  if (N && typeof N.openNotificationSettings === 'function') return N.openNotificationSettings();
  return false;
}

export const canScheduleWhileClosed = !!(N && typeof N.scheduleNotification === 'function');

export function canScheduleExactly() {
  return !!(N && typeof N.canScheduleExactNotifications === 'function' && N.canScheduleExactNotifications());
}

export function requestExactNotificationPermission() {
  return !!(N && typeof N.requestExactNotificationPermission === 'function' && N.requestExactNotificationPermission());
}

export function scheduleNotification(id, atMillis, title, message) {
  if (!canScheduleWhileClosed) return false;
  return N.scheduleNotification(id, String(Math.round(atMillis)), title, message);
}

export function cancelScheduledNotification(id) {
  if (!canScheduleWhileClosed) return false;
  return N.cancelScheduledNotification(id);
}

export function notify(title, message) {
  if (N) return N.showNotification(title, message);
  if ('Notification' in window && Notification.permission === 'granted') {
    new Notification(title, { body: message });
    return true;
  }
  console.log(`[notify] ${title}: ${message}`);
  return false;
}

// Updates. open() shows App²'s review; from level 14 (status().review === true) the app can draw it itself.
const UPDATES = window.AppUpdates || null;
const updateRequests = new Map();
if (UPDATES) UPDATES.onmessage = event => {
  let result;
  try { result = JSON.parse(event.data); } catch { return; }
  const pending = updateRequests.get(result.id);
  if (!pending) return;
  clearTimeout(pending.timer);
  updateRequests.delete(result.id);
  if (result.error) {
    pending.reject(Object.assign(new Error(result.error.message || 'Update request failed.'), { code: result.error.code || 'failed' }));
  } else if (pending.action === 'open') pending.resolve(Boolean(result.opened));
  else pending.resolve(result.value ?? null);
};
// Network-paced commands (review, install) wait as long as GitHub and the download take.
function updateCommand(action, options, { timeout = 10000 } = {}) {
  if (!UPDATES) return Promise.reject(new Error('App updates require a supported App² host.'));
  const id = `update-${Date.now()}-${Math.random().toString(36).slice(2)}`;
  return new Promise((resolve, reject) => {
    const timer = timeout ? setTimeout(() => { updateRequests.delete(id); reject(Object.assign(new Error('Update request timed out.'), { code: 'timeout' })); }, timeout) : 0;
    updateRequests.set(id, { action, resolve, reject, timer });
    try { UPDATES.postMessage(JSON.stringify(options ? { id, action, options } : { id, action })); }
    catch (error) { clearTimeout(timer); updateRequests.delete(id); reject(error); }
  });
}
export const updates = {
  available: Boolean(UPDATES),
  // App² hosts before compatibility level 12 expose window.AppUpdates without window.AppSettings
  // and do not answer action: 'status'; resolve null at once instead of waiting for a timeout.
  status: () => {
    if (!UPDATES || !window.AppSettings) return Promise.resolve(null);
    return updateCommand('status');
  },
  open: () => updateCommand('open'),
  // Level 14, when status().review is true: the app draws the review, progress and outcome itself.
  // drawUpdates() once per page load hides App²'s update banner over this app.
  drawUpdates: () => updateCommand('drawUpdates'),
  // -> {status:'up_to_date', version} | {status:'not_linked'} | {status:'available', token, version, installedVersion?,
  //    direction ('newer'|'same'|'older'|'new'|'unknown'), goesBack, source:{owner,repository,branch,channel?},
  //    releaseNotes:[{version, lines}], commits?:{status, subjects, total, behindBy}, otherRepository?,
  //    identityChange?:{publisherFrom?, publisherTo?, sourceFrom?, sourceTo?}, files:{added, changed, removed},
  //    editedFiles, permissions, autoCheck}. Errors: needs_host, offline, rate_limited, repository_not_found,
  //    branch_not_found, ai_active, not_linked, failed.
  review: () => updateCommand('review', null, { timeout: 0 }),
  // Installs the reviewed update; 'app2:update-progress' events report {phase:'download'|'install', fraction}.
  // The page reloads when the files are replaced, usually before this resolves: after loading, result()
  // reports the outcome once ({updated, version}, {error:{code, message}} or {none}).
  install: (token) => updateCommand('install', { token: String(token) }, { timeout: 0 }),
  result: () => updateCommand('result'),
  // App²'s own update: {available:false, installed} | {available:true, version, devBuild?, installed, size?, notes:[{heading, text}]}.
  hostReview: () => updateCommand('hostReview', null, { timeout: 0 }),
  // Downloads it (progress events as above) and opens Android's installer. Resolves {installing:true}.
  installHost: () => updateCommand('installHost', null, { timeout: 0 }),
  setAutoCheck: (enabled) => updateCommand('setAutoCheck', { enabled: Boolean(enabled) })
};

// Integrated host settings (theme sync, AI providers, notifications, data backup, and permissions).
const SETTINGS = window.AppSettings || null;
const settingsRequests = new Map();
if (SETTINGS) SETTINGS.onmessage = event => {
  const raw = event.data;
  let result;
  try { result = JSON.parse(raw); } catch { result = null; }
  if (result && typeof result === 'object' && result.id) {
    const pending = settingsRequests.get(result.id);
    if (!pending) return;
    clearTimeout(pending.timer);
    settingsRequests.delete(result.id);
    if (result.error) {
      const error = new Error(result.error.message || 'Settings request failed.');
      error.code = result.error.code || 'unavailable';
      pending.reject(error);
    } else {
      pending.resolve(result.value);
    }
    return;
  }
  const firstEntry = settingsRequests.entries().next();
  if (!firstEntry.done) {
    const [id, pending] = firstEntry.value;
    clearTimeout(pending.timer);
    settingsRequests.delete(id);
    if (raw === 'unavailable') pending.reject(Object.assign(new Error('Settings are unavailable.'), { code: 'unavailable' }));
    else pending.resolve(true);
  }
};
// Picker-paced commands (backup export and restore) have no timeout: the user decides when they finish.
function settingsCommand(action, options, { timeout = 10000 } = {}) {
  if (!SETTINGS) return Promise.reject(Object.assign(new Error('Host settings require a supported host.'), { code: 'unavailable' }));
  const id = `settings-${Date.now()}-${Math.random().toString(36).slice(2)}`;
  return new Promise((resolve, reject) => {
    const timer = timeout ? setTimeout(() => {
      settingsRequests.delete(id);
      reject(Object.assign(new Error('Settings request timed out.'), { code: 'timeout' }));
    }, timeout) : 0;
    settingsRequests.set(id, { resolve, reject, timer });
    try { SETTINGS.postMessage(JSON.stringify(options ? { id, action, options } : { id, action })); }
    catch (error) { clearTimeout(timer); settingsRequests.delete(id); reject(error); }
  });
}
export const hostSettings = {
  available: Boolean(SETTINGS),
  status: () => settingsCommand('status'),
  openProvider: (provider, theme) => settingsCommand('provider', theme ? { provider, ...theme } : { provider }),
  openNotifications: (theme) => settingsCommand('notifications', theme),
  openBackup: (theme) => settingsCommand('backup', theme),
  openPermissions: (theme) => settingsCommand('permissions', theme),
  // Data backup without any host interface (status().dataBackup === true): the app draws its own screen.
  // exportData() → {saved, name} | {cancelled}; chooseRestore() → {token, files} | {cancelled};
  // applyRestore(token) → {restored} and the page reloads. Errors carry code (busy, ai_active, too_large,
  // invalid_file, unsupported_format, wrong_app, empty, expired, write_failed, failed, unavailable).
  exportData: () => settingsCommand('exportData', null, { timeout: 0 }),
  chooseRestore: () => settingsCommand('chooseRestore', null, { timeout: 0 }),
  applyRestore: (token) => settingsCommand('applyRestore', { token: String(token) }, { timeout: 0 }),
  // The page reloads after applyRestore, usually before its reply arrives: after loading, restoreResult()
  // reports the last restore once ({restored} or an error code), or {none} when there is nothing to report.
  restoreResult: () => settingsCommand('restoreResult'),
  // Reads OS notification and exact-alarm state. Legacy setPermission does not change it.
  permissionState: () => settingsCommand('permissionState'),
  setPermission: (capability, allowed) => settingsCommand('setPermission', { capability: String(capability), allowed: Boolean(allowed) }),
  syncTheme: (theme, followSystem = false) => {
    if (!SETTINGS) return Promise.resolve(false);
    return settingsCommand('theme', { theme, followSystem: Boolean(followSystem) }).catch(() => false);
  }
};

// Native speech; the language always comes from the subapp.
const SPEECH = window.AppSpeech || null;
const speechRequests = new Map();
if (SPEECH) SPEECH.onmessage = event => {
  let message;
  try { message = JSON.parse(event.data); } catch { return; }
  const pending = speechRequests.get(message.id);
  if (!pending) return;
  speechRequests.delete(message.id);
  clearTimeout(pending.timer);
  if (message.error) {
    const error = new Error(message.error.message);
    error.code = message.error.code;
    pending.reject(error);
  } else pending.resolve(message.value);
};
function speechCommand(action, options) {
  if (!SPEECH) return Promise.reject(Object.assign(new Error('Speech requires a supported App² host.'), {code: 'unavailable'}));
  const id = `speech-${Date.now()}-${Math.random().toString(36).slice(2)}`;
  return new Promise((resolve, reject) => {
    // Playback finishes through the native utterance callback, not a command timeout.
    const timer = action === 'speak' ? null : setTimeout(() => {
      speechRequests.delete(id);
      reject(Object.assign(new Error('Speech command timed out.'), {code: 'timeout'}));
    }, 15000);
    speechRequests.set(id, {resolve, reject, timer});
    try { SPEECH.postMessage(JSON.stringify({id, action, options})); }
    catch (error) { clearTimeout(timer); speechRequests.delete(id); reject(error); }
  });
}
export const speech = {
  available: Boolean(SPEECH),
  voices: () => speechCommand('voices'),
  capabilities: () => speechCommand('capabilities'),
  speak: options => speechCommand('speak', options),
  stop: () => speechCommand('stop')
};

// On-device text recognition (system OCR). Optional: App² on Android does not provide it.
const TEXT_RECOGNITION = window.AppTextRecognition || null;
const textRecognitionRequests = new Map();
if (TEXT_RECOGNITION) TEXT_RECOGNITION.onmessage = event => {
  let message;
  try { message = JSON.parse(event.data); } catch { return; }
  const pending = textRecognitionRequests.get(message.id);
  if (!pending) return;
  textRecognitionRequests.delete(message.id);
  clearTimeout(pending.timer);
  if (message.error) {
    const error = new Error(message.error.message);
    error.code = message.error.code;
    pending.reject(error);
  } else pending.resolve(message.value);
};
function textRecognitionCommand(action, options) {
  if (!TEXT_RECOGNITION) return Promise.reject(Object.assign(new Error('Text recognition is not available on this device.'), {code: 'unavailable'}));
  const id = `text-recognition-${Date.now()}-${Math.random().toString(36).slice(2)}`;
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      textRecognitionRequests.delete(id);
      reject(Object.assign(new Error('Text recognition timed out.'), {code: 'timeout'}));
    }, 60000);
    textRecognitionRequests.set(id, {resolve, reject, timer});
    try { TEXT_RECOGNITION.postMessage(JSON.stringify({id, action, options})); }
    catch (error) { clearTimeout(timer); textRecognitionRequests.delete(id); reject(error); }
  });
}
export const textRecognition = {
  availability: () => TEXT_RECOGNITION ? textRecognitionCommand('availability') : Promise.resolve({available: false}),
  recognize: options => textRecognitionCommand('recognize', options)
};

// Opens the device translation handler; no translated result is returned.
const TRANSLATION = window.AppTranslation || null;
const translationRequests = new Map();
if (TRANSLATION) TRANSLATION.onmessage = event => {
  let message;
  try { message = JSON.parse(event.data); } catch { return; }
  const pending = translationRequests.get(message.id);
  if (!pending) return;
  translationRequests.delete(message.id);
  clearTimeout(pending.timer);
  if (message.error) {
    const error = new Error(message.error.message);
    error.code = message.error.code;
    pending.reject(error);
  } else pending.resolve(message.value);
};
function translationCommand(action, options) {
  if (!TRANSLATION) return Promise.reject(Object.assign(new Error('Translation requires a supported App² host.'), {code: 'unavailable'}));
  const id = `translation-${Date.now()}-${Math.random().toString(36).slice(2)}`;
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      translationRequests.delete(id);
      reject(Object.assign(new Error('Translation command timed out.'), {code: 'timeout'}));
    }, 15000);
    translationRequests.set(id, {resolve, reject, timer});
    try { TRANSLATION.postMessage(JSON.stringify({id, action, options})); }
    catch (error) { clearTimeout(timer); translationRequests.delete(id); reject(error); }
  });
}
export const translation = {
  availability: () => TRANSLATION ? translationCommand('availability') : Promise.resolve({available: false}),
  open: options => translationCommand('open', options)
};

// Resolution means Android launched the Sharesheet, not that sharing completed.
const SHARE = window.AppShare || null;
const shareRequests = new Map();
if (SHARE) SHARE.onmessage = event => {
  let message;
  try { message = JSON.parse(event.data); } catch { return; }
  const pending = shareRequests.get(message.id);
  if (!pending) return;
  shareRequests.delete(message.id);
  clearTimeout(pending.timer);
  if (message.error) {
    const error = new Error(message.error.message);
    error.code = message.error.code;
    pending.reject(error);
  } else pending.resolve(message.value);
};
function shareCommand(action, options) {
  if (!SHARE) return Promise.reject(Object.assign(new Error('Share requires a supported App² host.'), {code: 'unavailable'}));
  const id = `share-${Date.now()}-${Math.random().toString(36).slice(2)}`;
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      shareRequests.delete(id);
      reject(Object.assign(new Error('Share command timed out.'), {code: 'timeout'}));
    }, 15000);
    shareRequests.set(id, {resolve, reject, timer});
    try { SHARE.postMessage(JSON.stringify({id, action, options})); }
    catch (error) { clearTimeout(timer); shareRequests.delete(id); reject(error); }
  });
}
export const share = {
  available: Boolean(SHARE),
  availability: () => SHARE ? shareCommand('availability') : Promise.resolve({available: false, file: false}),
  text: options => shareCommand('text', options),
  file: options => shareCommand('file', options)
};

// Request/reply helper for the AppSave channel. There is deliberately no wrapper timeout: the host
// answers every well-formed request, a save waits on the user, and a timer here could report a
// failure for an operation that then succeeds.
function hostChannel(name, label) {
  const channel = window[name] || null;
  const pending = new Map();
  if (channel) channel.onmessage = event => {
    let message;
    try { message = JSON.parse(event.data); } catch { return; }
    const request = pending.get(message && message.id);
    if (!request) return;
    pending.delete(message.id);
    if (message.error) request.reject(Object.assign(new Error(message.error.message), {code: message.error.code}));
    else request.resolve(message.value);
  };
  return {
    available: Boolean(channel),
    command(action, options) {
      if (!channel) return Promise.reject(Object.assign(new Error(`${label} requires a supported App² host.`), {code: 'unavailable'}));
      const id = `${name}-${Date.now()}-${Math.random().toString(36).slice(2)}`;
      return new Promise((resolve, reject) => {
        pending.set(id, {resolve, reject});
        try { channel.postMessage(JSON.stringify({id, action, options})); }
        catch (error) { pending.delete(id); reject(error); }
      });
    }
  };
}

// Save as: resolves {saved: true, name} only after the destination was written, or
// {saved: false, cancelled: true}. After a page reload the outcome of an earlier call is unknown.
const saveChannel = hostChannel('AppSave', 'Save');
export const save = {
  available: saveChannel.available,
  availability: () => saveChannel.available ? saveChannel.command('availability') : Promise.resolve({available: false, file: false}),
  text: options => saveChannel.command('text', options),
  file: options => saveChannel.command('file', options)
};

// Hides Android's floating text-selection menu for this page load. Selection handles and
// selection events keep working, so the app must provide its own actions (Copy included).
export const selectionMenu = {
  available: Boolean(N && typeof N.setSelectionMenuSuppressed === 'function'),
  setSuppressed(suppressed) {
    try { return selectionMenu.available && N.setSelectionMenuSuppressed(Boolean(suppressed)) === true; }
    catch { return false; }
  }
};


// A running timer in the notification shade, with a Stop button (Android, level 16+).
export const timerNotification = {
  get available() { return typeof N?.showTimerNotification === 'function'; },
  show(id, sinceMillis, untilMillis, title, stopLabel) {
    if (!this.available) return false;
    return N.showTimerNotification(id, String(sinceMillis), untilMillis ? String(untilMillis) : '', title, stopLabel);
  },
  // The time Stop was tapped, returned once; null when it was not.
  takeStop(id) {
    return this.available ? Number(N.takeTimerStop(id)) || null : null;
  }
};

// The clipboard's plain text, for a paste button. App² WebViews refuse navigator.clipboard.readText(),
// so ask the host (level 15+) and use the browser API elsewhere. Call from a user action. Resolves
// the text ('' when there is none); rejects with code `unavailable` or `too_large`.
export const clipboard = {
  // False where a paste button could do nothing: an older App² for Android, or no clipboard API.
  get available() {
    if (typeof N?.readClipboardText === 'function') return true;
    return Boolean(navigator.clipboard?.readText) && !(N && /Android/.test(navigator.userAgent));
  },
  async readText() {
    const failure = code => Object.assign(new Error('Could not read the clipboard.'), {code});
    if (typeof N?.readClipboardText === 'function') {
      const reply = JSON.parse(N.readClipboardText());
      if (reply.error) throw failure(reply.error);
      return reply.text;
    }
    if (!navigator.clipboard?.readText) throw failure('unavailable');
    try { return await navigator.clipboard.readText(); }
    catch { throw failure('unavailable'); }
  }
};

// Features available in this document, independent of host version numbering.
export const host = {
  capabilities: () => ({
    storage: Boolean(window.AndroidStorage || window.AndroidMemory),
    notifications: typeof window.AndroidStorage?.requestNotificationPermission === 'function',
    exactAlarms: typeof window.AndroidStorage?.openExactAlarmSettings === 'function',
    inexactAlarms: typeof window.AndroidStorage?.canScheduleInexactNotifications === 'function',
    updates: Boolean(window.AppUpdates),
    speech: Boolean(window.AppSpeech),
    translation: Boolean(window.AppTranslation),
    share: Boolean(window.AppShare),
    saveAs: Boolean(window.AppSave),
  })
};
