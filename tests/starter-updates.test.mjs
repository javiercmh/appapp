import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';

const source = await readFile(new URL('../app/src/main/assets/starter_template/js/updates.js', import.meta.url), 'utf8');
const { createUpdates } = await import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`);

function createEnv() {
  const appended = [];
  const makeNode = (tag) => {
    const listeners = new Map();
    const classes = new Set();
    return {
      tagName: tag.toUpperCase(),
      className: '',
      hidden: false,
      style: {},
      attributes: new Map(),
      classList: {
        add: (...c) => c.forEach((x) => classes.add(x)),
        remove: (...c) => c.forEach((x) => classes.delete(x)),
        contains: (c) => classes.has(c)
      },
      setAttribute(k, v) { this.attributes.set(k, v); },
      append(...nodes) { appended.push(...nodes); },
      remove() {
        const idx = appended.indexOf(this);
        if (idx >= 0) appended.splice(idx, 1);
      },
      addEventListener(type, fn) {
        if (!listeners.has(type)) listeners.set(type, new Set());
        listeners.get(type).add(fn);
      },
      removeEventListener(type, fn) { listeners.get(type)?.delete(fn); },
      dispatch(type, event = {}) {
        for (const fn of [...(listeners.get(type) || [])]) fn(event);
      },
      listenerCount(type) { return listeners.get(type)?.size || 0; }
    };
  };
  const body = makeNode('body');
  let openDialog = false;
  globalThis.document = {
    body,
    createElement: makeNode,
    querySelector: (sel) => (sel === 'dialog[open]' && openDialog ? {} : null)
  };
  globalThis.scrollY = 0;
  const target = makeNode('section');
  target.classList.add('active');
  return { appended, body, target, setOpenDialog: (v) => { openDialog = v; } };
}

function pull(target, distance, { end = 'touchend', touchTarget = { closest: () => null } } = {}) {
  let prevented = false;
  target.dispatch('touchstart', { target: touchTarget, touches: [{ clientX: 100, clientY: 100 }] });
  target.dispatch('touchmove', {
    target: touchTarget,
    cancelable: true,
    touches: [{ clientX: 100, clientY: 100 + distance }],
    preventDefault: () => { prevented = true; }
  });
  target.dispatch(end, { target: touchTarget, touches: [] });
  return prevented;
}

test('store releases (updates.available = false) attach no pull listeners or indicator', () => {
  const { appended, target } = createEnv();
  let opened = 0;
  const screens = createUpdates({
    updates: { available: false, open: async () => { opened++; } },
    name: 'Demo',
    toast: () => {}
  });
  screens.attachPull({ target });
  assert.equal(appended.length, 0);
  assert.equal(target.listenerCount('touchstart'), 0);
  pull(target, 90);
  assert.equal(opened, 0);
});

test('pulling past threshold opens updates; short, cancelled, scrolled, ignored or disabled pulls do not', async () => {
  const { appended, body, target, setOpenDialog } = createEnv();
  let opened = 0;
  let enabled = true;
  const screens = createUpdates({
    updates: { available: true, open: async () => { opened++; } },
    name: 'Demo',
    toast: () => {}
  });
  const detach = screens.attachPull({
    target,
    enabled: () => enabled,
    ignore: (node) => Boolean(node?.closest?.('.map-host'))
  });

  const indicator = appended[0];
  assert.ok(indicator, 'indicator created when updates are available');
  assert.equal(indicator.hidden, true);

  // Short pull and cancelled pull do not open updates.
  pull(target, 40);
  pull(target, 90, { end: 'touchcancel' });
  assert.equal(opened, 0);

  // Full pull shows indicator during drag, hides on release, and opens updates.
  target.dispatch('touchstart', { target: { closest: () => null }, touches: [{ clientX: 100, clientY: 100 }] });
  target.dispatch('touchmove', {
    target: { closest: () => null }, cancelable: true,
    touches: [{ clientX: 100, clientY: 190 }], preventDefault: () => {}
  });
  assert.equal(indicator.hidden, false);
  target.dispatch('touchend', { touches: [] });
  assert.equal(indicator.hidden, true);
  await Promise.resolve();
  assert.equal(opened, 1);

  // Scrolled page does not trigger.
  globalThis.scrollY = 50;
  pull(target, 90);
  globalThis.scrollY = 0;
  assert.equal(opened, 1);

  // Open dialog blocks pull.
  setOpenDialog(true);
  pull(target, 90);
  setOpenDialog(false);
  assert.equal(opened, 1);

  // Ignored surfaces (e.g. map) and inputs keep their own drag; non-scrolling textarea lets pull through.
  pull(target, 90, { touchTarget: { closest: (s) => (s === '.map-host' ? {} : null) } });
  assert.equal(opened, 1);
  pull(target, 90, { touchTarget: { closest: (s) => (s.includes('input') ? { tagName: 'INPUT' } : null) } });
  assert.equal(opened, 1);
  const textBox = { tagName: 'TEXTAREA', scrollHeight: 100, clientHeight: 100 };
  pull(target, 90, { touchTarget: { closest: (s) => (s.includes('textarea') ? textBox : null) } });
  await Promise.resolve();
  assert.equal(opened, 2);
  body.classList.add('kb');
  pull(target, 90, { touchTarget: { closest: (s) => (s.includes('textarea') ? textBox : null) } });
  body.classList.remove('kb');
  assert.equal(opened, 2);

  // Disabled preference blocks pull.
  enabled = false;
  pull(target, 90);
  assert.equal(opened, 2);

  detach();
  assert.equal(appended.length, 0);
  assert.equal(target.listenerCount('touchstart'), 0);
});
