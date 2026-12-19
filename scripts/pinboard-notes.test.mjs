import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdtemp, readFile, readdir, rm, stat, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
import {writeNoteBatches} from './pinboard-notes.mjs';

const token = 'user:secret';

async function fixture(t) {
  const dir = await mkdtemp(join(tmpdir(), 'bookmarks-pinboard-'));
  t.after(() => rm(dir, {recursive: true, force: true}));
  return {dir, first: join(dir, 'notes.json'), second: join(dir, 'notes-2.json')};
}

function* manyNotes() {
  for (let i = 0; i <= 20_000; i++) yield {id: String(i), text: `Note ${i}`};
}

test('20,001 notes export in order to two private, independently readable files', async t => {
  const {first, second} = await fixture(t);
  assert.deepEqual(await writeNoteBatches(first, manyNotes(), token), [first, second]);
  const a = JSON.parse(await readFile(first, 'utf8'));
  assert.equal(a.notes.length, 20_000);
  assert.deepEqual(a.notes.at(-1), {id: '19999', text: 'Note 19999'});
  assert.deepEqual(JSON.parse(await readFile(second, 'utf8')), {notes: [{id: '20000', text: 'Note 20000'}]});
  for (const path of [first, second]) assert.equal((await stat(path)).mode & 0o077, 0);
});

test('UTF-8, escapes, wrapper and separators trigger a split even one byte over 16 MiB', async t => {
  const {first, second} = await fixture(t);
  const text = '界'.repeat(65_532) + '\n"\\';
  const notes = Array.from({length: 85}, (_, i) => ({id: String(i), text}));
  const last = {id: 'last', text: ''};
  const size = Buffer.byteLength(JSON.stringify({notes: [last]})) +
    notes.reduce((sum, note) => sum + Buffer.byteLength(JSON.stringify(note)) + 1, 0);
  last.text = 'x'.repeat(16 * 1024 * 1024 + 1 - size);
  notes.push(last);
  await writeNoteBatches(first, notes, token);
  assert.ok((await stat(first)).size <= 16 * 1024 * 1024);
  assert.deepEqual(JSON.parse(await readFile(second, 'utf8')), {notes: [last]});
  const batch = JSON.parse(await readFile(first, 'utf8'));
  assert.equal(batch.notes.length, 85);
  assert.equal(batch.notes.at(-1).text, text);
});

test('interruption between batches leaves no final names and permits retry', async t => {
  const {dir, first, second} = await fixture(t);
  const child = spawnSync(process.execPath, ['--input-type=module', '--eval', `
    import {writeNoteBatches} from './scripts/pinboard-notes.mjs';
    ${manyNotes}
    function* interrupted() {
      yield* manyNotes();
      process.kill(process.pid, 'SIGKILL');
    }
    await writeNoteBatches(process.argv[1], interrupted(), 'user:secret');
  `, first]);
  assert.equal(child.signal, 'SIGKILL', child.stderr.toString());
  for (const name of await readdir(dir)) {
    const info = await stat(join(dir, name));
    assert.ok(info.isDirectory());
    assert.equal(info.mode & 0o077, 0);
  }
  assert.deepEqual(await writeNoteBatches(first, manyNotes(), token), [first, second]);
});

test('a later filename collision preserves the existing file and rolls back earlier batches', async t => {
  const {dir, first, second} = await fixture(t);
  await writeFile(second, 'keep this');
  await assert.rejects(writeNoteBatches(first, manyNotes(), token), {code: 'EEXIST'});
  assert.deepEqual(await readdir(dir), ['notes-2.json']);
  assert.equal(await readFile(second, 'utf8'), 'keep this');
});

test('a credential in a later response leaves no export, not even earlier batches', async t => {
  const {dir, first} = await fixture(t);
  async function* responses() {
    yield* manyNotes();
    yield {id: 'bad', text: token};
  }
  await assert.rejects(writeNoteBatches(first, responses(), token), /Unexpected credentials/);
  assert.deepEqual(await readdir(dir), []);
});

test('an oversize note is rejected rather than truncated or written as an unusable batch', async t => {
  const {dir, first} = await fixture(t);
  const notes = [{id: 'huge', text: 'x'.repeat(16 * 1024 * 1024)}];
  await assert.rejects(writeNoteBatches(first, notes, token), /single note exceeds/);
  assert.deepEqual(await readdir(dir), []);
});
