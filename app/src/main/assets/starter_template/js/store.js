// store.js — everything that persists: notes, photos, preferences.
// Talks to bridge.js; never touches the DOM. See AGENTS.md for the platform rules.

import * as bridge from './bridge.js';

const FILE = 'data/entries.json';
const ACCENT_KEY = 'demo.accent';
const THEME_KEY = 'demo.theme';
const TIP_KEY = 'demo.tip.v3';
const PULL_UPDATE_KEY = 'demo.pullToCheckUpdates';

// Long edge in pixels. A raw camera photo is several megabytes; bridge calls are synchronous
// and block the JS thread, so always downscale before saving. See AGENTS.md §4.
const MAX_PHOTO_EDGE = 1280;

export let entries = [];

export function load() {
  const raw = bridge.readFile(FILE);
  if (!raw || !raw.trim()) {
    entries = [];
    return entries;
  }
  try {
    const parsed = JSON.parse(raw);
    entries = Array.isArray(parsed) ? parsed : [];
  } catch (err) {
    console.error(`[store] ${FILE} is not valid JSON, starting empty:`, err);
    entries = [];
  }
  return entries;
}

export function save() {
  if (!bridge.writeFile(FILE, entries)) throw new Error('Could not save notes to the workspace.');
}

export function add({ text, photo = null }) {
  entries.unshift({
    id: Date.now(),
    text,
    photo,
    createdAt: Date.now()
  });
  try { save(); } catch (error) { entries.shift(); throw error; }
}

/** Removes an entry but leaves its photo on disk, so an undo can restore it intact. */
export function remove(id) {
  const index = entries.findIndex((e) => e.id === id);
  if (index === -1) return null;
  const [removed] = entries.splice(index, 1);
  try { save(); } catch (error) { entries.splice(index, 0, removed); throw error; }
  return { entry: removed, index };
}

export function restore(entry, index) {
  entries.splice(index, 0, entry);
  try { save(); } catch (error) { entries.splice(index, 1); throw error; }
}

/** Called once the undo window closes — only then is the photo really gone. */
export function discardPhoto(entry) {
  if (entry && entry.photo) bridge.deleteFile(entry.photo);
}

/**
 * Reads a picked File, downscales it, and writes it into the workspace as a real JPEG.
 * Resolves with the filename, which can be used directly as an <img src>.
 */
export function savePhoto(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onerror = () => reject(new Error('Could not read that file'));
    reader.onload = () => {
      const img = new Image();
      img.onerror = () => reject(new Error('That file is not an image'));
      img.onload = () => {
        const scale = Math.min(1, MAX_PHOTO_EDGE / Math.max(img.width, img.height));
        const canvas = document.createElement('canvas');
        canvas.width = Math.round(img.width * scale);
        canvas.height = Math.round(img.height * scale);
        canvas.getContext('2d').drawImage(img, 0, 0, canvas.width, canvas.height);

        const name = `photo_${Date.now()}.jpg`;
        const dataUrl = canvas.toDataURL('image/jpeg', 0.82);
        if (bridge.writeFileBase64(name, dataUrl)) {
          resolve(name);
        } else {
          reject(new Error('That photo was too large to save'));
        }
      };
      img.src = reader.result;
    };
    reader.readAsDataURL(file);
  });
}

// --- Preferences ---

export function accent() {
  return bridge.loadPref(ACCENT_KEY, '#3b82f6');
}

export function setAccent(hex) {
  bridge.savePref(ACCENT_KEY, hex);
}

export function theme() {
  const value = bridge.loadPref(THEME_KEY, 'dark');
  return value === 'light' || value === 'system' ? value : 'dark';
}

export function setTheme(mode) {
  const next = mode === 'light' || mode === 'system' ? mode : 'dark';
  bridge.savePref(THEME_KEY, next);
  return next;
}

export function aiNoticeSeen() {
  return bridge.loadPref('demo.aiNoticeSeen', '') === '1';
}

export function setAiNoticeSeen() {
  bridge.savePref('demo.aiNoticeSeen', '1');
}

export function tipDismissed() {
  return bridge.loadPref(TIP_KEY, '') === '1';
}

export function dismissTip() {
  bridge.savePref(TIP_KEY, '1');
}

export function resetTip() {
  bridge.removePref(TIP_KEY);
}

export function pullToCheckUpdates() {
  return bridge.loadPref(PULL_UPDATE_KEY, '1') !== '0';
}

export function setPullToCheckUpdates(enabled) {
  bridge.savePref(PULL_UPDATE_KEY, enabled ? '1' : '0');
}

// AI request handles and results are inspectable, exportable JSON, never credentials.
export function loadAiDemo() {
  const raw = bridge.readFile('data/ai-demo.json');
  if (!raw.trim()) return { pending: null, latest: null };
  const value = JSON.parse(raw);
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('Invalid AI demo data');
  if (value.pending && typeof value.pending.id !== 'string') throw new Error('Invalid request ID');
  if (value.latest && (typeof value.latest.id !== 'string' || typeof value.latest.text !== 'string')) {
    throw new Error('Invalid saved AI response');
  }
  return value;
}

export function saveAiDemo(value) {
  if (!bridge.writeFile('data/ai-demo.json', value)) throw new Error('Could not save AI demo data');
}
