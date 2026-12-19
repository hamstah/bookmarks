import test from 'node:test';
import assert from 'node:assert/strict';
import {providerLabel, settingsEdit, syncButton, syncLabel} from '../src/ui/settingsState.ts';

const initial = {
  ai: 'off', useGo: false, localName: 'Gemma', hasModel: false, xClientId: '',
  endpoint: 'https://example.org/chat', model: 'original',
};

test('pending Dropbox changes take precedence over a past success, even on retries', () => {
  const saved = {...initial, dropboxConnected: true, syncLast: 1234, syncPending: 2};
  assert.match(syncLabel(saved), /^2 pending/);
  assert.match(syncLabel({...saved, syncStatus: 'Uploading'}), /2 pending · Uploading/);
  assert.match(syncLabel({...saved, syncAfter: Date.now() + 60000}), /2 pending · Retry/);
  assert.match(syncLabel({...saved, syncError: 'Network'}), /2 pending · Sync failed/);
  assert.match(syncLabel({...saved, syncPending: 0}), /^Synced /);
  assert.equal(syncLabel({...saved, dropboxConnected: false}), 'Not connected');
  assert.equal(settingsEdit(saved, {}).dirty, false);
});

test('Dropbox retry stays available during automatic backoff but not during uploads or provider cooldown', () => {
  const failed = {syncRunning: false, syncAfter: 0, syncError: 'Network or file unavailable.', syncStatus: 'Retry scheduled'};
  assert.deepEqual(syncButton(failed), {label: 'Retry sync', disabled: false});
  assert.equal(syncButton({...failed, syncStatus: ''}).disabled, false);
  assert.equal(syncButton({...failed, syncRunning: true, syncStatus: 'Uploading'}).disabled, true);
  assert.equal(syncButton({...failed, syncAfter: Date.now() + 60000}).disabled, true);
  assert.equal(syncButton({...failed, syncAfter: Date.now() - 1}).disabled, false);
  assert.deepEqual(syncButton({...failed, syncStatus: '', syncError: ''}), {label: 'Sync now', disabled: false});
});

test('Dropbox, download progress and installation are not draft changes', () => {
  for (const change of [{dropboxConnected: true}, {modelStatus: 'Downloading'}, {hasModel: true}]) {
    assert.equal(settingsEdit({...initial, ...change}, {}).dirty, false);
  }
  const installed = {...initial, hasModel: true};
  assert.match(providerLabel(installed), /Excerpts only · Gemma installed, off/);
  const edit = settingsEdit(installed, {ai: 'local'});
  assert.equal(edit.dirty, true);
  assert.equal(edit.issue, '');
  assert.equal(edit.confirmCloud, false);
  const enabled = {...installed, ...edit.patch};
  assert.equal(providerLabel(enabled), 'Gemma active');
  assert.equal(settingsEdit(enabled, {ai: 'local'}).dirty, false);
  assert.match(providerLabel({...enabled, localName: 'Local model', useGo: true}), /Local model active · Go tags on/);
});

test('reverted, hidden and whitespace-only inputs do not prompt or send keys', () => {
  const draft = {ai: 'off', useGo: false, model: 'changed', apiKey: 'replacement', goKey: 'test', xClientId: '  '};
  const edit = settingsEdit(initial, draft);
  assert.equal(edit.dirty, false);
  assert.deepEqual(edit.patch, {});
  const saved = {...initial, ai: 'remote', hasApiKey: true};
  assert.equal(settingsEdit(saved, {model: ' original ', apiKey: ' '}).dirty, false);
  const x = settingsEdit(saved, {xClientId: ' new '});
  assert.deepEqual(x.patch, {xClientId: 'new'});
  assert.equal(x.confirmCloud, false);
  assert.equal(settingsEdit({...saved, xClientId: 'new'}, {xClientId: ' new '}).dirty, false);
});

test('real edits require the selected model or keys and retain cloud consent', () => {
  assert.match(settingsEdit(initial, {ai: 'local'}).issue, /Install/);
  assert.match(settingsEdit(initial, {useGo: true}).issue, /Go key/);
  const change = {ai: 'remote', endpoint: 'https://new.example.org/chat'};
  const saved = {...initial, hasApiKey: true};
  assert.match(settingsEdit(saved, change).issue, /API key/);
  const valid = settingsEdit(saved, {...change, apiKey: 'new-key'});
  assert.equal(valid.issue, '');
  assert.equal(valid.confirmCloud, true);
  assert.deepEqual(valid.patch, {...change, apiKey: 'new-key'});
});
