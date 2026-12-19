import assert from 'node:assert/strict';
import {mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {basename, join} from 'node:path';
import test from 'node:test';
import {lint} from './lint.mjs';

test('lint catches JS and TS control flow mistakes without conflating runtime globals', t => {
  const root = mkdtempSync(join(tmpdir(), 'bookmarks-lint-'));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  const sources = {
    'popup.js': `const url = location.href; chrome.tabs.create({url, url});`,
    'policy.mts': `export function read(url: string) { return url; throw new Error('unreachable'); }`,
    'entry.tsx': `export const view = <Text>Ready</Text>;`,
    'script.cjs': `switch (process.argv[2]) { case 'a': run(); case 'b': stop(); }`,
    'invalid.mjs': `export const broken = ;`,
  };
  const files = Object.entries(sources).map(([name, text]) => {
    const file = join(root, name);
    writeFileSync(file, text);
    return file;
  });
  const issues = lint(files).map(issue => `${basename(issue.file.fileName)}:${issue.code}`).sort();
  assert.deepEqual(issues, ['invalid.mjs:1109', 'policy.mts:7027', 'popup.js:1117', 'script.cjs:7029']);
});
