import {link, mkdtemp, rm, unlink, writeFile} from 'node:fs/promises';
import {join, parse} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {pathToFileURL} from 'node:url';

// Pinboard's notes/list only includes metadata. Fetch each body, preserving the
// original creation date and tags even if they aren't repeated in notes/ID.
export function combineNote(entry, detail) {
  const note = detail?.note ?? detail;
  if (!note || (note.id != null && note.id !== entry.id) || typeof note.text !== 'string') {
    throw new Error('Missing or mismatched Pinboard note body. No export written.');
  }
  return {...entry, ...note, id: entry.id, title: note.title ?? entry.title};
}

const maxEntries = 20_000;
const maxBytes = 16 * 1024 * 1024;
const prefix = '{"notes":[';
const suffix = ']}';
const wrapperBytes = Buffer.byteLength(prefix + suffix);

// Keep only one batch of bodies in memory. Count the exact JSON going to disk,
// including UTF-8, escapes, the wrapper and commas between notes.
export async function writeNoteBatches(output, notes, token) {
  const {dir, name, ext} = parse(output);
  const staging = await mkdtemp(join(dir, '.pinboard-'));
  const files = [];
  const rows = [];
  let promoted = 0;
  let bytes = wrapperBytes;

  async function flush() {
    const path = files.length ? join(dir, `${name}-${files.length + 1}${ext}`) : output;
    await writeFile(join(staging, String(files.length)), prefix + rows.join(',') + suffix, {mode: 0o600});
    files.push(path);
    rows.length = 0;
    bytes = wrapperBytes;
  }

  try {
    for await (const note of notes) {
      const row = JSON.stringify(note);
      if (row.includes(token)) throw new Error('Unexpected credentials in response. No export written.');
      const size = Buffer.byteLength(row);
      if (size + wrapperBytes > maxBytes) throw new Error('A single note exceeds 16 MiB. No export written.');
      if (rows.length === maxEntries || bytes + size + (rows.length ? 1 : 0) > maxBytes) await flush();
      bytes += size + (rows.length ? 1 : 0);
      rows.push(row);
    }
    if (!rows.length) throw new Error('No Pinboard notes found. No export written.');
    await flush();
    // Link then unlink the private names: unlike rename, this never replaces
    // an existing export, even if another run finishes at the same time.
    for (; promoted < files.length; promoted++) {
      await link(join(staging, String(promoted)), files[promoted]);
    }
    return files;
  } catch (error) {
    for (let i = 0; i < promoted; i++) await unlink(files[i]);
    throw error;
  } finally {
    await rm(staging, {recursive: true, force: true});
  }
}

async function exportNotes(output) {
  const token = process.env.PINBOARD_TOKEN;
  if (!output || !token || !/^[^\s:]+:[^\s:]+$/.test(token)) {
    throw new Error('Set PINBOARD_TOKEN to your username:token and run node scripts/pinboard-notes.mjs notes.json');
  }
  let nextCall = 0;
  async function get(path) {
    const url = new URL(`https://api.pinboard.in/v1/notes/${path}`);
    url.searchParams.set('format', 'json');
    url.searchParams.set('auth_token', token);
    for (let attempt = 0; attempt < 5; attempt++) {
      if (nextCall > Date.now()) await delay(nextCall - Date.now());
      const response = await fetch(url, {redirect: 'error', signal: AbortSignal.timeout(30000)});
      nextCall = Date.now() + 3100;
      if (response.status === 429) {
        await response.body?.cancel();
        const wait = Number(response.headers.get('retry-after')) || 0;
        nextCall = Date.now() + Math.max(wait, 6 * 2 ** attempt) * 1000;
        continue;
      }
      if (!response.ok) throw new Error(`Pinboard returned HTTP ${response.status}. No export written.`);
      return response.json();
    }
    throw new Error('Pinboard rate limit exceeded. Try again later.');
  }
  const index = await get('list');
  const entries = Array.isArray(index) ? index : index?.notes;
  if (!Array.isArray(entries)) throw new Error('Unexpected Pinboard index. Check your API token.');
  async function* notes() {
    for (const [i, entry] of entries.entries()) {
      if (!/^[\w-]+$/.test(entry?.id ?? '')) throw new Error('Invalid note ID. No export written.');
      yield combineNote(entry, await get(entry.id));
      console.log(`${i + 1}/${entries.length} notes`);
    }
  }
  const files = await writeNoteBatches(output, notes(), token);
  console.log(`Exported ${entries.length} notes.`);
  if (files.length > 1) console.log(`Import each file separately:\n${files.join('\n')}`);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  exportNotes(process.argv[2]).catch(error => {
    // Never print a request URL, response body or stack trace containing credentials.
    console.error(error.constructor === Error && !error.code ? error.message :
      error.code === 'EEXIST' ? 'Choose a new output file.' : 'Could not read Pinboard or write the export.');
    process.exitCode = 1;
  });
}
