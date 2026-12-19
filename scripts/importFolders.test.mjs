import test from 'node:test';
import assert from 'node:assert/strict';
import {folderRows, toggleFolder} from '../src/ui/importFolders.ts';

const paths = ['', 'Work', 'Work / Clients / A', 'Work / Clients / B', 'Workshop'];

test('select sibling folders and toggle a parent without changing similarly named folders', () => {
  const work = toggleFolder(paths, new Set(), 'Work', true);
  assert.deepEqual([...work], paths.slice(1, 4));
  const more = toggleFolder(paths, work, 'Workshop', true);
  const withoutClients = toggleFolder(paths, more, 'Work / Clients', false);
  assert.deepEqual([...withoutClients], ['Work', 'Workshop']);
  assert.deepEqual([...toggleFolder(paths, withoutClients, '', true)], ['Work', 'Workshop', '']);
});

test('a partly selected subtree shows mixed ancestors even when the parent has no links', () => {
  const selected = toggleFolder(paths, new Set(paths), 'Work / Clients / A', false);
  const state = Object.fromEntries(folderRows(paths, selected).map(row => [row.path, row.checked]));
  assert.equal(state['Work / Clients / A'], false);
  assert.equal(state['Work / Clients / B'], true);
  assert.equal(state['Work / Clients'], 'mixed');
  assert.equal(state.Work, 'mixed');
  assert.equal(state.Workshop, true);
  assert.equal(state[''], true);
});
