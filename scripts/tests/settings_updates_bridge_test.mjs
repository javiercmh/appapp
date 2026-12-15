import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import test from 'node:test';

const source = fs.readFileSync('app/src/main/assets/starter_template/js/bridge.js', 'utf8').replace(/export /g, '')
  + '\nglobalThis.api = {hostSettings, updates, openNotificationSettings};';

function setup({ settings = false, updates = false, native = null } = {}) {
  const settingsReqs = [];
  const updateReqs = [];
  const timers = new Map();
  let timerId = 0;

  const settingsChannel = settings ? { postMessage: raw => settingsReqs.push(JSON.parse(raw)) } : null;
  const updatesChannel = updates ? { postMessage: raw => updateReqs.push(JSON.parse(raw)) } : null;

  const win = {
    AndroidStorage: native,
    ...(settingsChannel ? { AppSettings: settingsChannel } : {}),
    ...(updatesChannel ? { AppUpdates: updatesChannel } : {})
  };
  const context = vm.createContext({
    window: win,
    setTimeout: fn => { timers.set(++timerId, fn); return timerId; },
    clearTimeout: id => timers.delete(id)
  });
  vm.runInContext(source, context);
  return {
    api: context.api,
    settingsReqs,
    updateReqs,
    timers,
    replySettings: value => settingsChannel.onmessage({ data: typeof value === 'string' ? value : JSON.stringify(value) }),
    replyUpdates: value => updatesChannel.onmessage({ data: JSON.stringify(value) })
  };
}

test('hostSettings and updates expose availability and safe browser defaults', async () => {
  const { api, timers } = setup();
  assert.equal(api.hostSettings.available, false);
  assert.equal(api.updates.available, false);
  assert.equal(await api.hostSettings.syncTheme('light', false), false);
  assert.equal(await api.updates.status(), null);
  assert.equal(api.openNotificationSettings(), false);
  await assert.rejects(api.hostSettings.status(), { code: 'unavailable' });
  await assert.rejects(api.updates.open(), /require a supported App² host/);
  assert.equal(timers.size, 0);
});

test('updates.status resolves null without waiting when AppSettings is absent', async () => {
  const { api, updateReqs, timers } = setup({ settings: false, updates: true });
  assert.equal(api.updates.available, true);
  assert.equal(await api.updates.status(), null);
  assert.equal(updateReqs.length, 0);
  assert.equal(timers.size, 0);
});

test('hostSettings commands correlate replies and errors cleanly', async () => {
  const { api, settingsReqs, replySettings, timers } = setup({ settings: true, updates: true });
  const statusPromise = api.hostSettings.status();
  replySettings({
    id: settingsReqs[0].id,
    value: { providers: [{ id: 'gemini', name: 'Gemini', connected: true, enabled: true }], notifications: true, backup: true, permissions: true }
  });
  const status = await statusPromise;
  assert.equal(status.providers[0].id, 'gemini');
  assert.equal(status.permissions, true);

  const openPromise = api.hostSettings.openProvider('gemini', { theme: 'light', followSystem: false });
  assert.equal(settingsReqs[1].action, 'provider');
  assert.deepEqual(settingsReqs[1].options, { provider: 'gemini', theme: 'light', followSystem: false });
  replySettings({ id: settingsReqs[1].id, value: true });
  assert.equal(await openPromise, true);

  const deniedPromise = api.hostSettings.openBackup({ theme: 'dark', followSystem: true });
  replySettings({ id: settingsReqs[2].id, error: { code: 'not_visible', message: 'Not visible' } });
  await assert.rejects(deniedPromise, { code: 'not_visible', message: 'Not visible' });
  assert.equal(timers.size, 0);
});

test('updates.status and updates.open work with compatibility level 12 hosts', async () => {
  const { api, updateReqs, replyUpdates, timers } = setup({ settings: true, updates: true });
  const statusPromise = api.updates.status();
  assert.equal(updateReqs[0].action, 'status');
  replyUpdates({
    id: updateReqs[0].id,
    value: { supported: true, version: '3.1.0', availableVersion: '3.2.0', hostAvailableVersion: null, autoCheck: true, linked: true, source: 'owner/repo@main' }
  });
  const status = await statusPromise;
  assert.equal(status.availableVersion, '3.2.0');
  assert.equal(status.autoCheck, true);

  const openPromise = api.updates.open();
  assert.equal(updateReqs[1].action, 'open');
  replyUpdates({ id: updateReqs[1].id, opened: true });
  assert.equal(await openPromise, true);
  assert.equal(timers.size, 0);
});
