import { readFile } from 'node:fs/promises';
import vm from 'node:vm';
import test from 'node:test';
import assert from 'node:assert/strict';
const source = (await readFile(new URL('../app/src/main/assets/starter_template/js/bridge.js', import.meta.url), 'utf8'))
  .replace(/export /g, '') + '\n globalThis.bridge = {readFile, writeFile, writeFileAsync, appendFile, writeFileBase64, deleteFile, savePref, loadPref, removePref, listFiles, storageStats, ai, isNative};';
function setup(info, native = null) {
  let failure = false;
  const storage = new Map();
  const calls = [];
  class XHR {
    open(method, url) { this.url = url; this.method = method; }
    setRequestHeader() {}
    send(body) {
      calls.push([this.method, this.url, body]);
      this.status = failure ? 500 : 200;
      const action = this.url.split('?')[0].split('/').pop();
      this.responseText = action === 'info' ? JSON.stringify(info) : action === 'readFile' ? 'disk contents' : action === 'loadState' ? '' : action === 'listFiles' ? '[]' : action === 'storageStats' ? '{}' : 'true';
    }
  }
  const context = vm.createContext({window: {AndroidStorage: native}, XMLHttpRequest: XHR, URLSearchParams,
    localStorage: {getItem: k => storage.get(k) ?? null, setItem: (k,v) => storage.set(k,v), removeItem: k => storage.delete(k)}, console: {error() {}}, setTimeout});
  vm.runInContext(source, context);
  return {bridge: context.bridge, storage, calls, fail: () => {failure = true;}};
}
test('ordinary preview uses localStorage and AI remains unavailable', () => {
  const {bridge, storage} = setup({});
  assert.equal(bridge.writeFile('data/test.json', 'browser'), true);
  assert.equal(bridge.readFile('data/test.json'), 'browser');
  assert.equal(storage.size, 1);
  assert.equal(bridge.ai.available, false);
});
test('dev storage covers files and preferences without fallback on failure', () => {
  const {bridge, storage, calls, fail} = setup({server:'app2-demo-dev', mockAi:false});
  assert.equal(bridge.readFile('data/test.json'), 'disk contents');
  for (const method of ['writeFile', 'writeFileBase64', 'savePref']) assert.equal(bridge[method]('a','b'), true);
  assert.equal(bridge.loadPref('a', 'fallback'), '');
  assert.equal(bridge.removePref('a'), true);
  assert.equal(bridge.deleteFile('a'), true);
  assert.equal(bridge.listFiles().length, 0);
  bridge.storageStats();
  assert.ok(calls.some(c => c[1].includes('writeFileBase64')));
  fail();
  assert.equal(bridge.writeFile('a', 'b'), false);
  assert.throws(() => bridge.readFile('a'), /failed/);
  assert.equal(storage.size, 0);
});
test('native storage takes precedence and is not probed', () => {
  const {bridge, calls} = setup({}, {readFile: () => 'native', writeFile: () => true});
  assert.equal(bridge.isNative, true);
  assert.equal(bridge.readFile('a'), 'native');
  assert.equal(bridge.writeFile('a','b'), true);
  assert.equal(calls.length, 0);
});

test('objects are written as compact JSON', () => {
  const {bridge, storage} = setup({});
  assert.equal(bridge.writeFile('data/a.json', {a: [1, 2], b: 'c'}), true);
  assert.equal(storage.get('file:data/a.json'), '{"a":[1,2],"b":"c"}');
});
test('writeFileAsync uses the native call when present and falls back to a resolved write', async () => {
  const seen = [];
  const native = setup({}, {writeFile: () => true, writeFileAsync: (name, text) => { seen.push([name, text]); return Promise.resolve(true); }});
  assert.equal(await native.bridge.writeFileAsync('data/a.json', {x: 1}), true);
  assert.deepEqual(seen, [['data/a.json', '{"x":1}']]);
  const older = setup({}, {writeFile: (name, text) => { seen.push(['sync', text]); return true; }});
  assert.equal(await older.bridge.writeFileAsync('data/b.json', 'text'), true);
  assert.deepEqual(seen.at(-1), ['sync', 'text']);
  const browser = setup({});
  assert.equal(await browser.bridge.writeFileAsync('data/c.json', [1]), true);
  assert.equal(browser.storage.get('file:data/c.json'), '[1]');
});
test('appendFile passes lines to the host and emulates bounded appends elsewhere', () => {
  const calls = [];
  const native = setup({}, {appendFile: (...args) => { calls.push(args); return true; }});
  assert.equal(native.bridge.appendFile('data/e.jsonl', {t: 1}), true);
  assert.deepEqual(calls, [['data/e.jsonl', '{"t":1}', 1048576]]);
  const dev = setup({server: 'app2-demo-dev', mockAi: false});
  assert.equal(dev.bridge.appendFile('data/e.jsonl', 'x', 4096), true);
  assert.ok(dev.calls.some(c => c[1].includes('appendFile') && c[1].includes('maxBytes=4096') && c[2] === 'x'));
  const {bridge, storage} = setup({});
  assert.equal(bridge.appendFile('data/e.jsonl', '{"t":1}', 4096), true);
  assert.equal(bridge.appendFile('data/e.jsonl', {t: 2}, 4096), true);
  assert.equal(storage.get('file:data/e.jsonl'), '{"t":1}\n{"t":2}\n');
  for (let i = 0; i < 300; i++) bridge.appendFile('data/e.jsonl', JSON.stringify({i, pad: 'y'.repeat(30)}), 4096);
  const lines = storage.get('file:data/e.jsonl').trimEnd().split('\n');
  assert.ok(storage.get('file:data/e.jsonl').length <= 4096);
  assert.equal(JSON.parse(lines.at(-1)).i, 299);
  lines.forEach(line => JSON.parse(line));
});
