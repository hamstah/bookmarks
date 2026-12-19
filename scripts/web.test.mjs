import test from 'node:test';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {pathToFileURL} from 'node:url';

// Run the actual page with only its phone transport replaced. Chromium's virtual
// clock drives debounce and reconnect timers without a LAN, certificates or sleeps.
function scenario() {
  const cards = Array.from({length: 95}, (_, i) => ({
    id: String(i).padStart(64, '0'), version: 'v1', note: true, title: `Notebook ${i + 1}`,
    savedAt: 1750000000000, notes: 'Original', tags: [], suggestions: [], dismissed: [], images: [],
    url: '', summary: '', author: '', unread: false,
  }));
  const tags = [{label: 'Maps', count: 1}, {label: 'Travel', count: 3}];
  const calls = [];
  let signedIn = true, socket, edit, failStatus = false, restart = false, throttled = false;
  let password = 'correct', authorization = 'original';
  window.WebSocket = class {
    constructor() {
      socket = this;
      queueMicrotask(() => signedIn ? this.onopen() : this.onclose({code: 1006}));
    }
    close() { this.onclose({code: 1000}); }
  };
  const reply = (data, status = 200) => ({status, ok: status === 200, json: () => structuredClone(data)});
  let picture;
  window.fetch = async (path, {body, headers}) => {
    if (path === '/api/noteImage') {
      if (headers['Content-Type'] === 'application/octet-stream') picture = body;
      return reply('e'.repeat(64));
    }
    const op = path.slice(5), data = JSON.parse(body);
    calls.push(op);
    if (op === 'login') {
      if (throttled && data.code !== '123456789012') return reply({error: 'Too many attempts.'}, 429);
      signedIn = data.password === password;
    }
    if (!signedIn) return reply({error: 'Sign in.'}, 401);
    if (op === 'logout') signedIn = false;
    if (op === 'status' && failStatus) {
      failStatus = false;
      return reply({error: 'Phone busy.'}, 503);
    }
    if (op === 'status') return reply({authorization, processing: {total: 0}, syncPending: 0,
      readerVersion: cards.find(item => item.id === data.id)?.version || ''});
    if (op === 'tags') return reply(tags);
    if (op === 'get') return reply(cards.find(item => item.id === data.id));
    if (op === 'list') {
      const reset = restart && !!data.cursor;
      if (reset) restart = false;
      const start = data.cursor === '' || reset ? 0 : Number(data.cursor.slice(1));
      const known = data.known || {};
      const page = cards.slice(start, start + (data.limit ?? Math.max(30, Object.keys(known).length)));
      const end = start + page.length;
      return reply({restart: reset, rows: page.filter(item => item.version !== known[item.id]),
        order: page.map(item => item.id), next: end < cards.length ? `p${end}` : ''});
    }
    if (op === 'edit') { edit = data.item; return reply(edit.id); }
    return reply(true);
  };
  const $ = selector => document.querySelector(selector);
  const wait = (ms = 0) => new Promise(resolve => setTimeout(resolve, ms));
  const check = (condition, message) => { if (!condition) throw new Error(message); };
  function type(selector, value) {
    $(selector).value = value;
    $(selector).dispatchEvent(new InputEvent('input', {bubbles: true}));
  }
  async function login(password) {
    type('#password', password);
    $('#login').requestSubmit();
    await wait();
  }
  async function change() {
    calls.length = 0;
    socket.onmessage({data: 'library'});
    await wait(800);
  }
  async function exercise() {
    await wait(800);
    $('#tail button').click();
    await wait();
    const unchanged = $('.card');
    const last = $('.card:last-child');
    check(last.dataset.id === cards[59].id, 'Show more did not advance the opaque cursor');
    last.querySelector('input').click();
    Object.assign(cards[59], {version: 'v2', title: 'Edited remotely'});
    await change();
    check(calls.filter(op => op === 'list').length === 1 && !calls.includes('get'), 'Replayed pages or fetched an unrelated reader');
    check(unchanged === $('.card') && !last.isConnected && $('.card:last-child input').checked &&
      $('.card:last-child').textContent.includes('Edited remotely'), 'Lost card identity, selection or remote edit');
    const moved = cards.splice(59, 1)[0];
    cards.unshift(moved);
    moved.version = 'v3';
    await change();
    check(calls.filter(op => op === 'list').length === 1 && $('.card input').checked &&
      $('.card').dataset.id === moved.id, 'Reordering an existing card fetched an extra page or lost selection');
    const open = cards[1];
    cards.unshift({...moved, id: 'a'.repeat(64), title: 'New arrival'});
    await change();
    check(document.querySelectorAll('.card').length === 61 && $('.card:last-child').dataset.id === cards[60].id &&
      $('.card:nth-child(2) input').checked, 'One insertion grew a selected window by a full page');
    $('#tail button').click();
    await wait();
    check($('.card:nth-child(62)').dataset.id === cards[61].id && $('.card:last-child').dataset.id === cards[90].id,
      'Continuation skipped the first unapplied row');
    $('[data-view=tags]').click();
    await wait();
    const maps = $('[data-tag=Maps]'), travel = $('[data-tag=Travel]');
    tags[0].count++;
    tags.unshift({label: 'Books', count: 1});
    const images = Array.from({length: 8}, (_, i) => String(i).repeat(64));
    const noteHash = 'b'.repeat(64);
    Object.assign(open, {version: 'v2', notes: 'On phone', noteImages: [noteHash], images, altText: 'Cover\n\nThird photo'});
    await change();
    check(travel === $('[data-tag=Travel]') && maps === $('[data-tag=Maps]') && maps.textContent === 'Maps2' &&
      $('.directory').dataset.tag === 'Books', 'Directory nodes not reconciled by tag');
    check($('#reader').textContent.includes('On phone'), 'Reader stale outside the card list');
    const [notePhoto, ...photos] = document.querySelectorAll('#reader a img');
    check(notePhoto.src.endsWith(`/media/${noteHash}`) && notePhoto.parentElement.href === `${notePhoto.src}/original`,
      'Note picture did not link its display copy to the original');
    check(photos.length === images.length && photos.every((photo, i) => photo.src.endsWith(`/media/${images[i]}`) &&
      photo.parentElement.href === `${photo.src}/original` && photo.parentElement.target === '_blank') &&
      photos[1].alt === 'Saved image 2' && photos[2].alt === 'Third photo', 'Reader lost snapshot pictures or descriptions');
    Object.assign(open, {version: 'v3', notes: 'Updated on phone'});
    failStatus = true;
    await change();
    check(calls.includes('status') && $('#reader').textContent.includes('Updated on phone'), 'Reader stale after failed version check');
    $('[data-view=recent]').click();
    await wait();
    calls.length = 0;
    type('#search', 'x');
    await wait(400);
    check(!calls.includes('list'), 'Ranked a single character without submit');
    type('#search', 'tag:Travel site:maps.example is:note tag:"City maps" 𐐀');
    await wait(400);
    check(!calls.includes('list'), 'Ranked a single free-text character after filters');
    $('#search-form').requestSubmit();
    await wait();
    check(calls.includes('list'), 'Explicit single-character search did not run');
    restart = true;
    const shifted = cards.shift();
    cards.push(shifted);
    $('#tail button').click();
    await wait();
    check(document.querySelectorAll('.card').length === 30 && $('.card').dataset.id === cards[0].id &&
      $('.card:last-child').dataset.id === cards[29].id, 'Stale ranking was appended to a new result generation');
    $('#reader .reader-tools .row button:last-child').click();
    await wait();
    type('#note-body', 'Unsaved text');
    type('[name=tag]', 'Routes');
    socket.onclose({code: 1006});
    await wait(400);
    check($('#modal').open, 'Temporary socket loss closed the editor');
    signedIn = false;
    calls.length = 0;
    await wait(900);
    check(calls.includes('status') && !$('#login').hidden && $('#app').hidden && !$('#note-body'), 'Failed handshake did not clear the signed-in page');
    await login('wrong');
    check(!$('#modal').open, 'Revealed a draft before authentication');
    Object.assign(open, {version: 'v4', notes: 'Concurrent edit'});
    await login('correct');
    $('#modal-actions .primary').click();
    await wait();
    check($('#note-body').value === 'Unsaved text' && $('[name=tag]').value === 'Routes', 'Lost edit through failed sign-in');
    $('#dialog-form').requestSubmit();
    await wait();
    check(edit.notes === 'Unsaved text' && edit.tags.includes('Routes') && edit.version === 'v3' &&
      edit.original.notes === 'Updated on phone', 'Restored draft lost its original merge base');
    $('#add-note').click();
    type('[name=title]', 'Field notes');
    type('#note-body', 'Remember the walking route.');
    const original = new File([new Uint8Array(2 * 1024 * 1024)], 'note.avif', {type: 'image/avif'});
    $('#note-body').onpaste({clipboardData: {files: [original]}, preventDefault() {}});
    await wait();
    check(picture === original && $('.note-previews img').src.endsWith('e'.repeat(64)), 'Original file not sent as binary');
    socket.onclose({code: 1008});
    await login('correct');
    $('#modal-actions .primary').click();
    check($('[name=title]').value === 'Field notes' && $('#note-body').value === 'Remember the walking route.', 'Lost new note on expiry');
    socket.onclose({code: 1008});
    password = 'replacement';
    authorization = 'rotated';
    await login(password);
    check(!$('#app').hidden && !$('#modal').open && !$('#note-body'), 'A replacement password could restore the previous draft');
    $('#add-note').click();
    type('#note-body', 'Discard on shared logout');
    const otherTab = new BroadcastChannel('bookmarks-logout');
    await new Promise(resolve => {
      const observer = new MutationObserver(() => { observer.disconnect(); resolve(); });
      observer.observe($('#app'), {attributes: true, attributeFilter: ['hidden']});
      otherTab.postMessage('logout');
    });
    otherTab.close();
    check($('#app').hidden && !$('#modal').open, 'Shared logout left the editor open');
    throttled = true;
    await login(password);
    check(!$('#reservation').hidden && $('#app').hidden, 'Rate-limited owner cannot enter a reservation code');
    type('#login-code', '123456789012');
    await login(password);
    check(!$('#app').hidden && !$('#modal').open && !$('#login-code').value, 'Reserved login failed or offered an explicitly discarded draft');
  }
  document.addEventListener('DOMContentLoaded', async () => {
    try { await exercise(); document.body.dataset.result = 'passed'; }
    catch (error) { document.body.dataset.result = error.stack; }
  });
}

test('web: bounded refresh, reader fallback, filtered search, ranked restart, owner login and authorized draft recovery', async t => {
  const dir = await mkdtemp(join(tmpdir(), 'bookmarks-web-'));
  t.after(() => rm(dir, {recursive: true, force: true}));
  const base = new URL('../runtime/web/', import.meta.url);
  const template = await readFile(new URL('index.html', base), 'utf8');
  const page = join(dir, 'index.html');
  await writeFile(page, template.replace('<head>', `<head><script>(${scenario})();</script>`)
    .replace('src="/app.js"', `src="${base}app.js"`).replace('href="/app.css"', `href="${base}app.css"`));
  const browser = process.env.CHROMIUM || 'chromium';
  const screenshot = process.env.WEB_TEST_SCREENSHOT;
  let html;
  try {
    html = execFileSync(browser, ['--headless', '--disable-gpu', '--no-first-run', `--user-data-dir=${dir}/profile`,
      '--window-size=1280,900', '--virtual-time-budget=12000', '--dump-dom',
      ...screenshot ? [`--screenshot=${screenshot}`] : [], pathToFileURL(page).href],
    {encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 15000});
  } catch (error) {
    if (error.code === 'ENOENT' && !process.env.CHROMIUM) return t.skip('Set CHROMIUM to a Chromium executable');
    throw error;
  }
  assert.equal(html.match(/<body data-result="([^"]*)"/)?.[1], 'passed');
});
