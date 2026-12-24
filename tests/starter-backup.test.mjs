import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
const source = await readFile(new URL('../app/src/main/assets/starter_template/js/backup.js', import.meta.url), 'utf8');
const { createBackupDialog } = await import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`);

function setup(outcome) {
  const toasts = [];
  const dialog = createBackupDialog({
    hostSettings: { restoreResult: outcome }, toast: (text) => toasts.push(text), classes: {}
  });
  return { dialog, toasts };
}
const rejects = (code, message) => async () => { throw Object.assign(new Error(message), { code }); };

test('a restore that failed before the reload is reported', async () => {
  for (const code of ['failed', 'too_large', 'busy']) {
    const { dialog, toasts } = setup(rejects(code, 'Could not restore.'));
    await dialog.report();
    assert.deepEqual(toasts, ['Could not restore.']);
  }
});

test('a completed restore is reported', async () => {
  const { dialog, toasts } = setup(async () => ({ restored: true }));
  await dialog.report();
  assert.deepEqual(toasts, ['Data restored.']);
});

test('nothing is shown when there is no restore outcome', async () => {
  const outcomes = [async () => ({ none: true }),
    ...['invalid_request', 'unavailable', 'not_visible', 'timeout'].map((code) => rejects(code, 'No.'))];
  for (const outcome of outcomes) {
    const { dialog, toasts } = setup(outcome);
    await dialog.report();
    assert.deepEqual(toasts, []);
  }
});
