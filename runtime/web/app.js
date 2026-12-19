'use strict';

/**
 * @typedef {{
 *   '#modal': HTMLDialogElement, '#dialog-form': HTMLFormElement, '#diagram': HTMLTemplateElement,
 *   '#search': HTMLInputElement, '#password': HTMLInputElement, '#all': HTMLInputElement,
 *   '#login-code': HTMLInputElement,
 *   '#login button': HTMLButtonElement, '#modal-actions [type=submit]': HTMLButtonElement,
 *   fieldset: HTMLFieldSetElement
 * }} PageControls
 */
const $ = /** @type {<S extends string>(selector: S) => S extends keyof PageControls ? PageControls[S] : HTMLElement} */
  (selector => document.querySelector(selector));
const app = $('#app'), modal = $('#modal'), form = $('#dialog-form');
const search = $('#search'), reader = $('#reader'), results = $('#results');
const all = $('#all'), tail = $('#tail'), phone = matchMedia('(max-width: 800px)');
const date = new Intl.DateTimeFormat(undefined, {day: 'numeric', month: 'short', year: 'numeric'});
const paths = {
  plus: 'M12 4v16M4 12h16', close: 'M5 5l14 14M5 19 19 5', check: 'M4 12l5 5L20 6',
  note: 'M5 3h14v12l-6 6H5zM13 21v-6h6M9 8h6M9 11h4',
  picture: 'M3 4h18v16H3zM3 17l5-5 4 4 4-5 5 5M10 9a1.5 1.5 0 1 1-3 0 1.5 1.5 0 0 1 3 0',
  import: 'M12 2v13m-5-5 5 5 5-5M4 15v6h16v-6',
  phone: 'M6 2h12v20H6zM11 18h2', logout: 'M10 3H4v18h6M9 12h12m-5-5 5 5-5 5',
  search: 'M18 10a8 8 0 1 1-16 0 8 8 0 1 1 16 0m-2 6 6 6',
  refresh: 'M20 4v6h-6M4 20v-6h6M4 9a8.4 8.4 0 0 1 16 1M4 14a8.4 8.4 0 0 0 16 1',
  edit: 'M4 16 17 3l4 4L8 20l-5 1zM14 6l4 4', open: 'M14 3h7v7M21 3 10 14M10 4H4v16h16v-6',
  back: 'M20 12H4m7-7-7 7 7 7', copy: 'M8 8h12v13H8zM15 5V3H4v13h1',
};
function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  const path = document.createElementNS(svg.namespaceURI, 'path');
  svg.setAttribute('class', 'icon');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  path.setAttribute('d', paths[name]);
  svg.append(path);
  return svg;
}
for (const node of /** @type {NodeListOf<HTMLElement>} */ (document.querySelectorAll('[data-icon]'))) node.prepend(icon(node.dataset.icon));
const diagram = () => $('#diagram').content.cloneNode(true);
$('#gate section').prepend(diagram());

/**
 * @template {keyof HTMLElementTagNameMap} T
 * @param {T} type
 * @param {string} [cls]
 */
function el(type, cls, ...children) {
  const node = document.createElement(type);
  if (cls) node.className = cls;
  for (const child of children) if (child != null && child !== false) node.append(child);
  return node;
}
const row = (...children) => el('div', 'row', ...children);
const group = (...children) => el('div', 'stack compact', ...children);
const hint = text => el('p', 'hint', text);
const label = text => el('span', 'caps', text);
const field = (name, input) => el('label', '', label(name), input);
const countOf = (n, name) => `${n} ${name}${n === 1 ? '' : 's'}`;
function button(text, click, cls = '', symbol) {
  const b = el('button', cls, symbol && icon(symbol), text);
  b.type = 'button';
  b.onclick = click;
  return b;
}
function tool(text, symbol, click, cls = 'quiet') {
  const b = button('', click, cls, symbol);
  b.setAttribute('aria-label', text);
  b.title = text;
  return b;
}
/**
 * @overload
 * @param {string} name
 * @param {number} [maxLength]
 * @param {0} [rows]
 * @param {string} [value]
 * @returns {HTMLInputElement}
 */
/**
 * @overload
 * @param {string} name
 * @param {number} maxLength
 * @param {number} rows
 * @param {string} [value]
 * @returns {HTMLTextAreaElement}
 */
function input(name, maxLength, rows = 0, value = '') {
  const node = el(rows ? 'textarea' : 'input');
  node.name = name;
  node.value = value;
  node.autocomplete = 'off';
  if (maxLength) node.maxLength = maxLength;
  if (rows) /** @type {HTMLTextAreaElement} */ (node).rows = rows;
  return node;
}
function checkbox(checked, change) {
  const box = el('input');
  box.type = 'checkbox';
  box.checked = checked;
  if (change) box.onchange = () => change(box.checked);
  return box;
}
function webURL(value) {
  try {
    const url = new URL(value);
    if (['http:', 'https:'].includes(url.protocol)) return url;
  } catch { /* Invalid imported links stay plain text. */ }
}
function link(url, title, cls = '') {
  if (!webURL(url)) return el('span', 'muted', url);
  const a = el('a', cls, title || url, title && icon('open'));
  a.href = url;
  a.rel = 'noopener noreferrer';
  a.target = '_blank';
  return a;
}
function image(hash, alt, cls = '') {
  if (!/^[\da-f]{64}$/i.test(hash)) return null;
  const img = el('img', cls);
  img.alt = alt;
  img.loading = 'lazy';
  img.decoding = 'async';
  img.src = `/media/${hash}`;
  return img;
}
function linkedImage(hash, alt) {
  const img = image(hash, alt);
  if (!img) return null;
  const a = el('a', '', img);
  a.href = `${img.src}/original`;
  a.target = '_blank';
  a.rel = 'noopener noreferrer';
  return a;
}

// A response from a previous session must never repopulate the library after sign-out.
let session = 0, busy = false, toastTimer, status, dialog, recovery;
function toast(message) {
  clearTimeout(toastTimer);
  $('#toast').textContent = message;
  toastTimer = setTimeout(() => { $('#toast').textContent = ''; }, 4500);
}
async function api(op, body = {}) {
  const started = session;
  const response = await fetch(`/api/${op}`, {
    method: 'POST', credentials: 'same-origin', cache: 'no-store', redirect: 'error',
    headers: {'Content-Type': body instanceof Blob ? 'application/octet-stream' : 'application/json', 'X-Bookmarks': '1'},
    body: body instanceof Blob ? body : JSON.stringify(body),
  }).catch(() => { throw new Error('Cannot reach your phone. Check Wi-Fi and try again.'); });
  const data = await response.json();
  if (session !== started) throw new Error('Session ended.');
  if (response.status === 401 && !app.hidden) signOut('Your session expired. Sign in again.');
  if (!response.ok) {
    /** @type {Error & {status?: number}} */
    const error = new Error(data.error || `Request failed (${response.status}).`);
    error.status = response.status;
    throw error;
  }
  return data;
}
// Serialize mutations, but let reads (including superseded searches) finish independently.
async function work(task) {
  if (busy) return;
  busy = true;
  const fieldset = $('fieldset');
  const previous = dialog, focused = document.activeElement;
  const surface = modal.open ? form : app;
  surface.setAttribute('aria-busy', 'true');
  if (modal.open) fieldset.disabled = true;
  else app.inert = true;
  $('#problem').textContent = '';
  try { await task(); }
  catch (error) {
    if (!app.hidden) {
      if (modal.open) $('#problem').textContent = error.message;
      else toast(error.message);
    }
  } finally {
    surface.removeAttribute('aria-busy');
    fieldset.disabled = false;
    app.inert = false;
    busy = false;
    if (modal.open && previous) {
      const target = previous === dialog && focused.isConnected ? focused : dialog.focus || $('#close');
      target.focus();
    }
    resumeUpdates();
  }
}
function popup(title, content, actions, submit, options = {}) {
  dialog = {submit, ...options};
  $('#modal-title').textContent = title;
  $('#modal-body').replaceChildren(...content);
  $('#modal-body').scrollTop = 0;
  $('#problem').textContent = '';
  $('#modal-actions').replaceChildren(...actions);
  if (!modal.open) modal.showModal();
  (options.focus || $('#close')).focus();
}
function submitButton(text) {
  const b = el('button', 'primary', text);
  b.type = 'submit';
  return b;
}
function closePopup() {
  clearTimeout(dialog.syncTimer);
  modal.close();
  dialog = null;
  $('#modal-body').replaceChildren();
  $('#modal-actions').replaceChildren();
  $('#problem').textContent = '';
}
function cancelPopup() {
  if (busy || (dialog.dirty && !confirm('Discard unsaved changes?'))) return;
  if (dialog.cancel) work(dialog.cancel);
  else closePopup();
}
$('#close').onclick = cancelPopup;
modal.oncancel = event => { event.preventDefault(); cancelPopup(); };
form.onsubmit = event => {
  event.preventDefault();
  if (dialog.submit && !$('#modal-actions [type=submit]')?.disabled) work(dialog.submit);
};
form.oninput = () => { if (dialog.snapshot) dialog.dirty = true; };
window.addEventListener('beforeunload', event => {
  if (dialog?.dirty || recovery || busy) { event.preventDefault(); event.returnValue = true; }
});

// Only this tab retains the draft and its merge base. A new password, even
// on the same phone at the same address, has a different authorization.
function keepDraft(authorization, saved) {
  return current => current === authorization ? saved : null;
}
function offerRecovery() {
  if (!recovery) return;
  const saved = recovery(status.authorization);
  if (!saved) { recovery = null; return; }
  const restore = button('Restore draft', () => {
    if (busy) return;
    if (saved.draft) edit(saved, saved.draft);
    else create(saved.note, saved);
    recovery = null;
  }, 'primary');
  popup('Unsaved changes', [hint('Your session ended before you saved. Restore your draft?')],
    [button('Discard draft', cancelPopup), restore], null,
    {focus: restore, dirty: true, cancel: () => { recovery = null; closePopup(); }});
}
function signOut(text, discard = false) {
  ++session;
  stopUpdates();
  ++listRequest;
  clearTimeout(searchTimer);
  if (discard) recovery = null;
  else if (dialog?.dirty && dialog.snapshot && status?.authorization) {
    recovery = keepDraft(status.authorization, dialog.snapshot());
  }
  if (modal.open) closePopup();
  app.hidden = true;
  closeReader();
  rows.clear();
  directoryRows.clear();
  $('#rows').replaceChildren();
  tail.replaceChildren();
  tagCache = status = null;
  tagEntries = [];
  search.value = query = tagSearch = '';
  deferred = false;
  view = 'recent';
  filters.clear();
  toast('');
  $('#gate').hidden = false;
  $('#connection').textContent = text;
  $('#connection').className = '';
  $('#login').hidden = false;
  $('#password').value = $('#login-code').value = '';
  $('#password').focus();
}
async function connect(login) {
  const submit = $('#login button');
  submit.disabled = true;
  $('#reconnect').hidden = true;
  $('#connection').className = '';
  $('#connection').textContent = 'Connecting to your phone…';
  try {
    if (login) await api('login', {password: $('#password').value, code: $('#login-code').value.trim()});
    setStatus(await api('status'));
    $('#password').value = $('#login-code').value = '';
    $('#reservation').hidden = true;
    $('#gate').hidden = true;
    app.hidden = false;
    welcome();
    browse(0, true);
    startUpdates();
    offerRecovery();
  } catch (error) {
    signOut('Enter the password set in Bookmarks on your phone.');
    if (error.status === 429) $('#reservation').hidden = false;
    if (login || error.status !== 401) {
      $('#connection').textContent = error.message;
      $('#connection').className = 'error';
      $('#reconnect').hidden = login;
    }
  } finally { submit.disabled = false; }
}
$('#login').onsubmit = event => { event.preventDefault(); connect(true); };
$('#reconnect').onclick = () => connect(false);
// Logout revokes the cookie shared by all tabs, including tabs already at the gate.
const logouts = new BroadcastChannel('bookmarks-logout');
logouts.onmessage = () => signOut('You’re signed out.', true);
$('#logout').onclick = () => work(async () => {
  stopUpdates();
  try {
    await api('logout');
    logouts.postMessage('logout');
    signOut('You’re signed out.', true);
  }
  finally { if (!app.hidden) startUpdates(); }
});

// A burst needs one read, plus a trailing read if anything changed in flight.
// Keep status independent of potentially multi-page library reads.
/**
 * @typedef {{status: ReturnType<typeof updates>, content: ReturnType<typeof updates>,
 *   library?: boolean, reader?: {request: number, version?: string}, badges?: boolean,
 *   socket: WebSocket, reconnect?: number}} UpdateChannel
 * @type {UpdateChannel}
 */
let live;
function updates(delay, ready, read) {
  const owner = live;
  let pending = false, running = false;
  return function schedule(invalidated = false) {
    pending ||= invalidated;
    if (!pending || running || busy || !ready() || owner !== live) return;
    running = true;
    setTimeout(async () => {
      if (owner !== live) return;
      if (!busy && ready()) {
        pending = false;
        try { await read(); }
        catch (error) { if (owner === live && !modal.open) toast(error.message); }
      }
      running = false;
      schedule();
    }, delay);
  };
}
function resumeUpdates() {
  live?.status();
  live?.content();
}
function startUpdates() {
  const channel = live = /** @type {UpdateChannel} */ ({});
  channel.status = updates(180, () => true, readStatus);
  channel.content = updates(500, () => !listing && !opening, async () => {
    const {library, reader, badges} = channel;
    channel.library = channel.badges = false;
    channel.reader = null;
    const changed = reader && reader.request === readerRequest && reader.version !== (detail?.item.version || '');
    await Promise.all([library && load('', false, true), changed && openItem(currentId, true, false, true)]);
    if (badges && channel === live) await syncBadges();
  });
  function invalidate(library) {
    if (channel !== live) return;
    channel.status(true);
    if (library) {
      tagCache = null;
      if (dialog?.picker) loadPicker(dialog.picker);
      channel.library = true;
      channel.content(true);
    }
  }
  let delay = 1000;
  function listen() {
    const socket = channel.socket = new WebSocket(`wss://${location.host}/events`);
    socket.onopen = () => {
      delay = 1000;
      invalidate(true);
      if (channel === live && view !== 'tags') tags();
    };
    socket.onmessage = ({data}) => {
      if (data === 'status' || data === 'library') invalidate(data === 'library');
    };
    socket.onclose = ({code}) => {
      if (channel !== live) return;
      if (code === 1008) return signOut('Your session expired. Sign in again.');
      // Browsers hide HTTP handshake failures behind an abnormal close. A
      // restarted phone server can answer 401 here, before the next retry.
      channel.status(true);
      channel.reconnect = setTimeout(listen, delay);
      delay = Math.min(delay * 2, 30000);
    };
  }
  listen();
}
function stopUpdates() {
  if (!live) return;
  const previous = live;
  live = null;
  clearTimeout(previous.reconnect);
  previous.socket.close();
}
window.addEventListener('pagehide', stopUpdates);
window.addEventListener('pageshow', () => { if (!app.hidden && !live) startUpdates(); });

// Library views share the same search field, but maintain independent tag and item queries.
let query = '', tagSearch = '', view = 'recent', tagCache, listRequest = 0, searchTimer, listing = false;
const filters = new Set();
let rows = new Map(), directoryRows = new Map(), loaded = 0, tagEntries = [], deferred = false;
const cleanTag = text => text.trim().replace(/\s+/g, ' ').normalize('NFC');
const key = text => cleanTag(text).toLowerCase();
const matching = (tags, term) => term ? tags.filter(tag => tag.label.toLowerCase().includes(term)) : tags;
function tags() {
  if (!tagCache) {
    const request = tagCache = api('tags');
    request.then(entries => {
      if (request !== tagCache) return;
      tagEntries = entries;
      dialog?.picker?.setEntries(entries);
    }, () => { if (tagCache === request) tagCache = null; });
  }
  return tagCache;
}
function browse(delay = 0, initial = false) {
  clearTimeout(searchTimer);
  ++listRequest;
  listing = true;
  const directory = view === 'tags';
  search.value = directory ? tagSearch : query;
  search.placeholder = directory ? 'Search tags' : 'Search your library';
  search.setAttribute('aria-label', directory ? 'Search tags' : 'Search bookmarks');
  for (const b of /** @type {HTMLCollectionOf<HTMLButtonElement>} */ ($('#tabs').children)) b.setAttribute('aria-pressed', String(b.dataset.view === view));
  for (const b of /** @type {NodeListOf<HTMLButtonElement>} */ (document.querySelectorAll('[data-filter]'))) b.setAttribute('aria-pressed', String(filters.has(b.dataset.filter)));
  $('#filters').hidden = all.hidden = directory;
  $('#clear').hidden = !filters.size && !query;
  rows = new Map();
  directoryRows.clear();
  loaded = 0;
  $('#rows').replaceChildren();
  tail.replaceChildren();
  results.scrollTop = 0;
  selectionChanged();
  if (!directory && deferred) {
    listing = false;
    $('#count').textContent = 'Search';
    tail.append(hint('Type another character or press Enter to search.'));
    resumeUpdates();
    return;
  }
  $('#count').textContent = 'Loading…';
  if (delay) searchTimer = setTimeout(() => load(), delay);
  else load('', initial);
}
// Keep the first visible result at the same height when newer items arrive
// above it. At the top, show new arrivals. Never change the search field here.
function listPosition() {
  const container = results.scrollTop ? results : $('#library');
  const top = container.getBoundingClientRect().top;
  let anchor = container.scrollTop ? $('#rows').firstElementChild : null;
  while (anchor && anchor.getBoundingClientRect().bottom <= top) anchor = anchor.nextElementSibling;
  const y = anchor?.getBoundingClientRect().top;
  const focused = document.activeElement;
  const active = focused.closest('#rows > *');
  function replacement(node) {
    if (!node || node.isConnected) return node;
    if (node.dataset.id) return rows.get(node.dataset.id)?.node;
    for (const tag of /** @type {HTMLCollectionOf<HTMLElement>} */ ($('#rows').children)) if (tag.dataset.tag === node.dataset.tag) return tag;
  }
  return () => {
    const target = replacement(anchor);
    if (target) container.scrollTop += target.getBoundingClientRect().top - y;
    if (active && document.activeElement !== focused && !modal.open) {
      const row = replacement(active);
      const selector = focused.matches('input') ? 'input' : '.headline, .tag-link';
      (focused.isConnected ? focused : row?.querySelector(selector))?.focus({preventScroll: true});
    }
  };
}
// Both local previews and authoritative reads keep untouched cards mounted.
function placeRows(previous, next) {
  for (const [id, old] of previous) {
    const replacement = next.get(id);
    if (!replacement) old.node.remove();
    else if (old !== replacement) {
      if (old.mark) replacement.mark.checked = old.mark.checked;
      old.node.replaceWith(replacement.node);
    }
  }
  const container = $('#rows');
  let cursor = container.firstChild;
  for (const {node} of next.values()) {
    if (cursor !== node) container.insertBefore(node, cursor);
    cursor = node.nextSibling;
  }
}
function showRows(next) {
  const restore = listPosition();
  placeRows(rows, next);
  rows = next;
  selectionChanged();
  restore();
}
function showDirectory(entries, limit = Math.max(100, directoryRows.size)) {
  const restore = listPosition();
  const next = new Map();
  for (let i = 0; i < Math.min(entries.length, limit); i++) {
    const tag = entries[i];
    let row = directoryRows.get(tag.label);
    if (!row) row = tagRow(tag);
    else if (tag.count !== row.tag.count) {
      row.tag.count = tag.count;
      row.count.textContent = tag.count;
    }
    next.set(tag.label, row);
  }
  placeRows(directoryRows, next);
  directoryRows = next;
  tail.replaceChildren();
  if (limit < entries.length) tail.append(button('Show more', () => showDirectory(entries, limit + 100)));
  if (!entries.length) tail.append(hint(tagSearch ? 'No matching tags.' : 'Tags you add or approve will appear here.'));
  restore();
}

// Predict only structured filters. Full-text ranking and vocabulary merges
// belong to the phone; the next read reconciles the entire loaded window.
const queryFilter = /(?:^|\s)(tag|site|is|sort):("(?:\\.|[^"\\])*"|[^\s"]+)/gi;
function rowFilter() {
  const states = new Set(filters), requiredTags = [];
  for (const [, type, value] of query.matchAll(queryFilter)) {
    const term = value.replace(/^"|"$/g, '').replace(/\\(["\\])/g, '$1');
    if (type.toLowerCase() === 'is') states.add(term.toLowerCase());
    if (type.toLowerCase() === 'tag') requiredTags.push(key(term));
  }
  return item => item && (!states.has('pending') || item.suggestions.length) &&
    (!states.has('unread') || item.unread) && (!states.has('untagged') || !item.tags.length) &&
    requiredTags.every(name => item.tags.some(tag => key(tag) === name));
}

// work() serializes writes. A read already in flight must not put an excluded
// row back while the write is pending. Keep the actual nodes for rollback.
async function updateRows(items, project, write) {
  const before = rows;
  const matches = rowFilter();
  let next;
  for (const item of items) {
    const old = before.get(item.id);
    if (!old || old.item.version !== item.version) continue;
    const projected = project(old.item);
    next ??= new Map(before);
    if (matches(projected)) next.set(item.id, {...card(projected), preview: true});
    else next.delete(item.id);
  }
  if (!next) return write();
  ++listRequest;
  listing = false;
  showRows(next);
  try { return await write(); }
  catch (error) {
    if (!app.hidden && rows === next) {
      showRows(before);
      if (live) {
        live.library = true;
        live.content(true);
      }
    }
    throw error;
  }
}
// The phone supplies SQL order (including FTS ranking), but only sends cards
// that changed. A window only splits at the API's ID or changed-card limits.
async function reconcile(term, request) {
  const next = new Map();
  let pending = rows.values(), known = Object.create(null);
  let count = 0, cursor = '', limit = Math.max(30, loaded);
  do {
    const remaining = Math.min(5000, limit - next.size);
    while (count < remaining) {
      const row = pending.next().value;
      if (!row) break;
      if (next.has(row.item.id)) continue;
      known[row.item.id] = row.preview ? '' : row.item.version;
      count++;
    }
    const page = await api('list', {query: term, cursor, known, limit: remaining});
    if (request !== listRequest) return;
    if (page.restart) {
      // The ranked corpus changed between chunks. This page starts a new window.
      next.clear();
      pending = rows.values();
      known = Object.create(null);
      count = 0;
      cursor = '';
      limit = Math.max(30, loaded);
    }
    if (!cursor && (results.scrollTop || !$('#actions').hidden)) {
      // New arrivals can displace the selection; reordering existing cards cannot.
      const shift = page.order.indexOf(rows.keys().next().value);
      for (let i = 0; i < shift; i++) if (!rows.has(page.order[i])) limit++;
    }
    const changed = new Map();
    for (const item of page.rows) changed.set(item.id, card(item));
    for (const id of page.order) {
      next.set(id, changed.get(id) || rows.get(id));
      if (id in known) { delete known[id]; count--; }
    }
    cursor = page.next;
  } while (cursor && next.size < limit);
  showRows(next);
  return cursor;
}
async function load(cursor = '', initial = false, background = false) {
  if (deferred && view !== 'tags') return;
  const request = ++listRequest;
  listing = true;
  const directory = view === 'tags';
  const term = [view === 'alpha' && 'sort:alpha', ...Array.from(filters, f => `is:${f}`), query.trim()].filter(Boolean).join(' ');
  if (cursor) tail.replaceChildren(hint('Loading…'));
  else if (background && tail.firstElementChild?.matches('button')) /** @type {HTMLButtonElement} */ (tail.firstElementChild).disabled = true;
  try {
    if (directory) {
      const entries = matching(await tags(), key(tagSearch));
      if (request !== listRequest) return;
      $('#count').textContent = countOf(entries.length, 'confirmed tag');
      showDirectory(entries);
      return;
    }
    let next;
    if (background) {
      next = await reconcile(term, request);
      if (request !== listRequest) return;
    } else {
      const page = await api('list', {query: term, cursor});
      if (request !== listRequest) return;
      next = page.next;
      if (page.restart) showRows(new Map(page.rows.map(item => [item.id, card(item)])));
      else {
        const fragment = document.createDocumentFragment();
        for (const item of page.rows) {
          if (rows.has(item.id)) continue;
          const result = card(item);
          rows.set(item.id, result);
          fragment.append(result.node);
        }
        $('#rows').append(fragment);
        selectionChanged();
      }
    }
    loaded = rows.size;
    tail.replaceChildren();
    if (next) tail.append(button('Show more', () => load(next)));
    if (!rows.size) {
      if (query.trim() || filters.size) tail.append(el('h3', '', 'No matches'), hint('Try fewer words, tag:design or site:example.com.'), button('Clear search and filters', reset));
      else tail.append(el('h3', '', 'Your library is empty'), hint('Save a link, write a note or import bookmarks to get started.'), button('Add a link', () => create(false), 'primary', 'plus'));
    }
    if (initial && rows.size && !phone.matches && !currentId) openItem(rows.keys().next().value);
  } catch (error) {
    if (request !== listRequest) return;
    if (background) throw error;
    if (!cursor) $('#count').textContent = 'Could not load';
    tail.replaceChildren(hint(error.message), button('Try again', () => load(cursor, initial)));
  } finally {
    if (request === listRequest) {
      if (tail.firstElementChild?.matches('button')) /** @type {HTMLButtonElement} */ (tail.firstElementChild).disabled = false;
      listing = false;
      resumeUpdates();
    }
  }
}
function reset() {
  filters.clear();
  deferred = false;
  query = '';
  browse();
}
function filterBy(type, value) {
  filters.clear();
  deferred = false;
  if (view === 'tags') view = 'recent';
  query = `${type}:${JSON.stringify(value)}`;
  closeReader();
  browse();
  search.focus();
}
function refresh(id = currentId) {
  tagCache = null;
  clearTimeout(searchTimer);
  if (live) live.library = false;
  load('', false, true).catch(error => { if (!app.hidden) toast(error.message); });
  if (id) openItem(id, id === currentId, false, id === currentId).catch(error => toast(error.message));
  else if (currentId) closeReader();
}
$('#refresh').onclick = () => refresh();
$('#clear').onclick = reset;
for (const b of /** @type {HTMLCollectionOf<HTMLButtonElement>} */ ($('#tabs').children)) b.onclick = () => { view = b.dataset.view; browse(); };
for (const b of /** @type {NodeListOf<HTMLButtonElement>} */ (document.querySelectorAll('[data-filter]'))) b.onclick = () => {
  const name = b.dataset.filter;
  if (!filters.delete(name)) filters.add(name);
  browse();
};
function updateSearch(delay) {
  if (view === 'tags') tagSearch = search.value;
  else {
    query = search.value;
    deferred = !!delay && /^.$/u.test(query.replace(queryFilter, (match, type, raw) => {
      const term = raw.replace(/^"|"$/g, '').toLowerCase();
      if (type.toLowerCase() === 'is' && !['pending', 'unread', 'untagged', 'note', 'offline'].includes(term)) return match;
      if (type.toLowerCase() === 'sort' && term !== 'alpha') return match;
      return ' ';
    }).trim());
  }
  browse(delay);
}
search.oninput = event => { if (!/** @type {InputEvent} */ (event).isComposing) updateSearch(200); };
$('#search-form').onsubmit = event => { event.preventDefault(); updateSearch(0); };
function titleOf(item) {
  if (item.note) return item.title || 'Untitled note';
  return item.title && item.title !== webURL(item.url)?.hostname ? item.title : item.url;
}
function card(item) {
  const title = titleOf(item);
  const host = item.note ? 'Note' : webURL(item.url)?.hostname || 'Link';
  const mark = checkbox(false, selectionChanged);
  mark.setAttribute('aria-label', `Select ${title}`);
  const headline = button(el('span', 'clamp', title), () => openItem(item.id, false, true), 'headline');
  const meta = el('div', 'meta caps', el('span', 'grow accent', host), item.unread && el('span', 'accent', 'Unread'), item.archived && el('span', '', 'Offline'), date.format(item.savedAt));
  const excerpt = item.snippet && ![title, host, item.author, item.tags.join(' ')].includes(item.snippet) ? item.snippet : item.summary;
  const text = el('div', 'grow', headline, item.author && el('p', 'excerpt clamp', item.author),
    excerpt && excerpt !== title && el('p', 'excerpt clamp', excerpt));
  const copy = el('div', 'card-copy', text, image(item.images[0], '', 'thumbnail'));
  const chips = row(...item.tags.slice(0, 3).map(tagChip), item.tags.length > 3 && label(`+${item.tags.length - 3}`),
    tool('Add tag', 'plus', () => quickTag(item), 'tag add'));
  let pending;
  function sync(synced) {
    item.synced = synced;
    if (synced === false && !pending) chips.append(pending = el('span', 'caps accent', 'Sync pending'));
    else if (synced !== false && pending) { pending.remove(); pending = null; }
  }
  sync(item.synced);
  const info = el('div', 'stack grow', meta, copy, chips);
  if (item.suggestions.length) info.append(el('div', 'hint clamp', el('span', 'caps accent', `Suggested · ${item.suggestions.length} `), item.suggestions.slice(0, 3).join(' · ')));
  const node = el('article', 'card', mark, info);
  node.dataset.id = item.id;
  if (currentId === item.id) node.classList.add('current');
  return {node, item, mark, headline, sync};
}
function tagChip(tag) {
  const b = button(tag, () => filterBy('tag', tag), 'tag');
  b.title = `Filter by tag ${tag}`;
  return b;
}
function tagRow(tag) {
  const choose = button(tag.label, () => filterBy('tag', tag.label), 'tag-link grow');
  const count = label(tag.count);
  choose.append(count);
  const node = el('div', 'directory', choose, tool(`Manage tag ${tag.label}`, 'edit', () => manage(tag)));
  node.dataset.tag = tag.label;
  return {node, tag, count};
}
function selectionChanged() {
  let count = 0;
  for (const {mark} of rows.values()) if (mark.checked) count++;
  all.disabled = !rows.size;
  all.checked = !!count && count === rows.size;
  all.indeterminate = !!count && !all.checked;
  $('#actions').hidden = !count;
  $('#count').textContent = count ? `${count} selected` : `${rows.size} loaded`;
}
all.onchange = () => {
  for (const {mark} of rows.values()) mark.checked = all.checked;
  selectionChanged();
};
$('#actions').onclick = () => bulkActions(Array.from(rows.values()).filter(r => r.mark.checked).map(r => r.item));

// Keep large imports and pickers cheap to open.
function pages(container, entries, render) {
  let start = 0;
  const more = button('Show more', append);
  function append() {
    more.remove();
    const chunk = document.createDocumentFragment();
    const end = Math.min(start + 100, entries.length);
    while (start < end) chunk.append(render(entries[start++]));
    container.append(chunk);
    if (start < entries.length) container.append(more);
  }
  container.replaceChildren();
  append();
}

// Reader. Only the editable fields cross the wire on save; the original is
// the merge base if capture or sync changed the record while it was open.
let currentId, detail, readerRequest = 0, opening = false;
function welcome() {
  const section = el('section', 'stack', diagram(), el('h2', '', 'Choose something to read'),
    hint('Select a bookmark or note from your phone’s library, or add something new.'),
    row(button('Add link', () => create(false), 'primary', 'plus'), button('New note', () => create(true), '', 'note')),
    row(el('kbd', '', '/'), hint('Search'), el('kbd', '', '↑ ↓'), hint('Browse results'), el('kbd', '', 'Esc'), hint('Close')));
  reader.replaceChildren(el('div', 'welcome', section));
}
function closeReader() {
  ++readerRequest;
  const previous = rows.get(currentId);
  previous?.node.classList.remove('current');
  currentId = detail = null;
  opening = false;
  resumeUpdates();
  $('#workspace').classList.remove('reading');
  if (reader.contains(document.activeElement)) (previous?.headline || search).focus();
  welcome();
}
async function openItem(id, preserve = false, focus = false, background = false) {
  const request = ++readerRequest;
  opening = true;
  if (!preserve) detail = null;
  rows.get(currentId)?.node.classList.remove('current');
  currentId = id;
  rows.get(id)?.node.classList.add('current');
  $('#workspace').classList.add('reading');
  if (!preserve) reader.replaceChildren(el('div', 'article', hint('Loading…')));
  if (focus) reader.focus();
  try {
    const item = await api('get', {id});
    if (request !== readerRequest) return;
    if (item && detail?.item.id === item.id && detail.item.version === item.version) {
      detail.sync(item.synced);
      return;
    }
    if (!item) {
      detail = null;
      throw new Error('This item is no longer available.');
    }
    const scroll = preserve ? reader.scrollTop : 0;
    const focused = reader.contains(document.activeElement);
    display(item);
    reader.scrollTop = scroll;
    if (focused && !modal.open && !reader.contains(document.activeElement)) reader.focus({preventScroll: true});
  } catch (error) {
    if (request !== readerRequest) return;
    if (background && detail) throw error;
    detail = null;
    reader.replaceChildren(el('div', 'article stack', hint(error.message),
      row(button('Library', closeReader, '', 'back'), button('Try again', () => openItem(id)))));
  } finally {
    if (request === readerRequest) {
      opening = false;
      resumeUpdates();
    }
  }
}
function draftOf({id, version, url, title, summary, notes, noteImages = [], tags, suggestions, dismissed, unread}) {
  const original = {url, title, summary, notes, noteImages, tags, suggestions, dismissed, unread: !!unread};
  return {id, version, ...original, original};
}
async function saveDraft(item) {
  const {url, title, summary, tags, suggestions, unread} = item;
  const id = await updateRows([item], row => ({
    ...row, url, title, summary: row.note ? item.notes : summary, tags, suggestions, unread,
  }), () => api('edit', {item}));
  if (modal.open) closePopup();
  refresh(id);
}
async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text);
    toast('Copied to clipboard.');
  } catch { prompt('Copy this text:', text); }
}
async function shareItem(note, text) {
  if (navigator.share) {
    try { await navigator.share(note ? {text} : {url: text}); }
    catch (error) { if (error.name !== 'AbortError') toast(error.message); }
    return;
  }
  const content = input('share', null, note ? 6 : 2, text);
  content.readOnly = true;
  const email = el('a', 'button', 'Email');
  email.href = `mailto:?body=${encodeURIComponent(text)}`;
  popup(note ? 'Share note' : 'Share link', [field('Text to share', content)],
    [email, button('Copy', () => { closePopup(); copyText(text); }, 'primary', 'copy')], null, {focus: content});
  content.select();
}
function display(item) {
  const {id, note, url, author, summary, text, notes, images, altText, links, unread} = item;
  const draft = draftOf(item);
  const controls = el('div', 'row reader-tools', button('Library', closeReader, 'quiet', 'back'),
    row(tool('Refresh item', 'refresh', () => openItem(id, true)), button('Edit', () => edit(item), '', 'edit')));
  const host = webURL(url)?.hostname;
  const source = note || !host ? label(note ? 'Note' : 'Link') : button(host, () => filterBy('site', host), 'site');
  const metadata = hint('');
  const byline = [author, date.format(item.savedAt)].filter(Boolean).join(' · ');
  function sync(synced) {
    if (metadata.textContent && synced === item.synced) return;
    item.synced = synced;
    metadata.textContent = byline + (synced === true ? ' · Synced' : synced === false ? ' · Sync pending' : '');
  }
  detail = {item, sync};
  sync(item.synced);
  const heading = group(source, el('h2', '', titleOf(item)), metadata);
  if (!note) heading.append(link(url, '', 'url'));
  const shareText = note ? `${item.title}\n\n${notes}` : url;
  const actions = row(!note && webURL(url) && link(url, 'Open', 'button primary'),
    button('Copy', () => copyText(shareText), '', 'copy'),
    button('Share', () => shareItem(note, shareText)),
    button(unread ? 'Mark read' : 'Read later', () => work(() => saveDraft({...draft, unread: !unread}))));
  const chips = row(...item.tags.map(tagChip), button('Add tag', () => quickTag(item), 'tag add', 'plus'));
  const article = el('article', 'article stack', heading, actions, group(label('Confirmed tags'), chips));
  if (draft.suggestions.length) article.append(review(draft, changes => work(() => saveDraft({...draft, ...changes}))));
  if (summary) article.append(group(label('Summary'), el('p', 'prose', summary)));
  if (notes || draft.noteImages.length) article.append(el('section', 'notes stack', label(note ? 'Note' : 'Notes'),
    notes && el('p', 'prose', notes), ...draft.noteImages.map((hash, i) => linkedImage(hash, `Note picture ${i + 1}`))));
  const offline = group();
  if (item.canCapture) offline.append(row(button(text || images.length ? 'Refresh offline copy' : 'Save offline copy', () => work(async () => {
    await api('capture', {id});
    toast('Offline copy queued on your phone.');
  }), '', 'import')));
  if (images.length || altText || (text && text !== summary)) {
    offline.append(label('Offline copy'));
    const descriptions = altText?.split('\n');
    for (const [i, hash] of images.entries()) {
      const picture = linkedImage(hash, descriptions?.[i] || `Saved image ${i + 1}`);
      if (picture) offline.append(picture);
    }
    if (altText) offline.append(el('p', 'hint prose', altText));
    if (text && text !== summary) offline.append(el('p', 'prose', text));
  }
  if (offline.childElementCount) article.append(offline);
  if (links?.length) {
    const related = group(label('Related links'));
    for (const address of links) {
      const save = button('Save article', () => work(async () => {
        const saved = await api('save', {url: address, description: '', unread: false});
        refresh(saved);
      }), '', 'plus');
      related.append(row(link(address, '', 'grow url'), webURL(address) && save));
    }
    article.append(related);
  }
  article.append(row(button(note ? 'Delete note' : 'Delete bookmark', () => remove([item]), 'danger')));
  const playing = /** @type {HTMLIFrameElement} */ (reader.querySelector('.article > iframe'));
  if (playing && playing.src === item.embed?.src) {
    // Removing or reparenting a frame restarts playback. Refresh only its siblings.
    reader.firstElementChild.replaceWith(controls);
    const previous = playing.parentElement;
    for (const child of [...previous.children]) if (child !== playing) child.remove();
    playing.before(heading);
    previous.append(...article.childNodes);
    return;
  }
  if (item.embed) {
    const frame = el('iframe');
    frame.title = item.embed.title;
    frame.allow = 'fullscreen; encrypted-media; picture-in-picture';
    frame.allowFullscreen = true;
    frame.referrerPolicy = 'strict-origin-when-cross-origin';
    frame.src = item.embed.src;
    heading.after(frame);
  }
  reader.replaceChildren(controls, article);
}

function noteField(note, body, hashes, save, pending) {
  const required = body.required;
  body.id = 'note-body';
  const caption = el('label', 'caps grow', note ? 'Note' : 'Notes');
  caption.htmlFor = body.id;
  const picker = input('pictures');
  picker.type = 'file';
  picker.accept = 'image/*';
  picker.multiple = picker.hidden = true;
  const action = el('span');
  const choose = button(action, () => picker.click(), 'tag add', 'picture');
  choose.title = 'Choose pictures or paste into the note';
  const previews = el('div', 'row note-previews');
  const limit = 12;
  function update() {
    body.required = required && !hashes.length;
    save.disabled = !!pending.length;
    choose.disabled = save.disabled || hashes.length >= limit;
    action.textContent = save.disabled ? 'Adding…' : 'Add picture';
  }
  function preview(hash, index) {
    const remove = tool(`Remove picture ${index + 1}`, 'close', () => {
      const start = hashes.indexOf(hash);
      hashes.splice(start, 1);
      tile.remove();
      for (let i = start; i < hashes.length; i++) {
        const next = previews.children[i];
        next.querySelector('img').alt = `Note picture ${i + 1}`;
        const button = next.querySelector('button');
        button.title = `Remove picture ${i + 1}`;
        button.setAttribute('aria-label', button.title);
      }
      dialog.dirty = true;
      update();
    });
    const tile = el('div', 'note-picture', linkedImage(hash, `Note picture ${index + 1}`), remove);
    previews.append(tile);
  }

  // Keep the editor usable during uploads. Drain rapid pastes in order, and
  // never stage or attach another picture once this field has been replaced.
  function add(files) {
    if (!files.length || !body.isConnected || busy) return;
    const problem = $('#problem');
    if (hashes.length + pending.length + files.length > limit) {
      problem.textContent = `Use up to ${limit} pictures per note.`;
      return;
    }
    pending.push(...files);
    dialog.dirty = true;
    if (save.disabled) return;
    problem.textContent = '';
    update();
    upload();
  }
  async function upload() {
    const problem = $('#problem');
    while (pending.length && body.isConnected) {
      try {
        const file = pending[0];
        if (file.size > 260 * 1024 * 1024) throw new Error('Choose a picture no larger than 260 MiB.');
        const hash = await api('noteImage', file);
        if (!body.isConnected) return;
        if (!hashes.includes(hash)) {
          hashes.push(hash);
          preview(hash, hashes.length - 1);
        }
      } catch (error) {
        if (!body.isConnected) return;
        problem.textContent = error.message;
      }
      pending.shift();
      update();
    }
  }
  picker.oninput = event => event.stopPropagation();
  picker.onchange = () => { add(picker.files); picker.value = ''; };
  body.onpaste = event => {
    const pictures = Array.from(event.clipboardData.files).filter(file => file.type.startsWith('image/'));
    if (!pictures.length) return;
    event.preventDefault();
    add(pictures);
  };
  hashes.forEach(preview);
  update();
  if (pending.length) queueMicrotask(upload);
  return el('div', 'note-field', row(caption, choose, picker), body, previews);
}

function create(note, saved) {
  const title = input(note ? 'title' : 'url', note ? 1024 : 8192, 0, saved?.title);
  title.required = true;
  if (!note) {
    title.type = 'url';
    title.placeholder = 'https://…';
    title.spellcheck = false;
  }
  /** @type {HTMLElement[]} */
  const fields = [field(note ? 'Title' : 'Page or post URL', title)];
  const description = !note && input('description', 4096, 4, saved?.description);
  if (description) fields.push(field('Page or post text (optional)', description));
  const body = input(note ? 'body' : 'notes', 65536, note ? 8 : 4, saved?.body);
  body.required = note;
  const unread = checkbox(!!saved?.unread), noteImages = saved?.noteImages || [], uploads = saved?.uploads || [];
  const save = submitButton(note ? 'Save note' : 'Save bookmark');
  fields.push(noteField(note, body, noteImages, save, uploads), el('label', 'row', unread, 'Read later'));
  function snapshot() {
    return {note, title: title.value, description: description && description.value, body: body.value,
      unread: unread.checked, noteImages, uploads};
  }
  popup(note ? 'New note' : 'New bookmark', fields, [save], async () => {
    const read = unread.checked;
    const id = note ? await api('note', {title: title.value, body: body.value, noteImages, unread: read})
      : await api('save', {url: title.value.trim(), description: description.value.trim(), notes: body.value, noteImages, unread: read});
    closePopup();
    refresh(id);
    toast(note ? 'Note saved.' : 'Bookmark saved.');
  }, {focus: title, snapshot, dirty: !!saved});
}

// Keep accepted labels verbatim. The phone resolves vocabulary variants at save time.
function accept(item, labels) {
  const accepted = new Map(item.tags.map(t => [key(t), t]));
  for (const name of labels) if (!accepted.has(key(name))) accepted.set(key(name), name);
  const keep = t => !accepted.has(key(t));
  return {tags: [...accepted.values()], suggestions: item.suggestions.filter(keep), dismissed: item.dismissed?.filter(keep)};
}
function dismiss(item, labels) {
  const rejected = new Set(labels.map(key));
  return {suggestions: item.suggestions.filter(t => !rejected.has(key(t))), dismissed: [...item.dismissed, ...labels]};
}
function reviewRow(title, approve, reject, all = false) {
  const target = all ? 'all suggestions' : title;
  return el('div', 'row review-row', el('span', all ? 'caps grow accent' : 'grow', title),
    tool(`Approve ${target}`, 'check', approve, ''), tool(`Dismiss ${target}`, 'close', reject, ''));
}
function review(item, update) {
  const pending = item.suggestions;
  const panel = el('section', 'panel compact stack', reviewRow(`Suggested · ${pending.length}`,
    () => update(accept(item, pending)), () => update(dismiss(item, pending)), true));
  for (const name of pending) panel.append(reviewRow(name,
    () => update(accept(item, [name])), () => update(dismiss(item, [name]))));
  return panel;
}
function tagPicker(entries, item, choose) {
  const text = input('tag', 255);
  text.placeholder = 'Search or create tag';
  text.spellcheck = false;
  const choices = el('div', 'choices autocomplete');
  let candidate;
  function show(reset = true) {
    const scroll = reset ? 0 : choices.scrollTop;
    const name = cleanTag(text.value);
    const term = key(name);
    const assigned = new Set(item.tags.map(key));
    const matches = matching(entries, term);
    const exact = matches.find(tag => key(tag.label) === term);
    candidate = name && !assigned.has(term) ? exact?.label || name : '';
    pages(choices, matches, tag => {
      const option = button(tag.label, () => choose(tag.label), 'choice');
      option.disabled = assigned.has(key(tag.label));
      option.append(option.disabled ? icon('check') : label(tag.count));
      return option;
    });
    if (candidate && !exact) choices.prepend(button(`Create “${name}”`, () => choose(name), 'choice accent', 'plus'));
    choices.scrollTop = scroll;
  }
  text.oninput = () => show();
  text.onkeydown = event => {
    if (event.key === 'Enter' && !event.isComposing && !event.ctrlKey && !event.metaKey) {
      event.preventDefault();
      if (candidate) choose(candidate);
    }
  };
  show();
  function setEntries(next) {
    if (entries === next) return;
    entries = next;
    show(false);
  }
  return {text, choices, show, setEntries, value: () => candidate};
}
function loadPicker(picker) {
  tags().catch(error => {
    if (dialog?.picker !== picker) return;
    $('#problem').replaceChildren(error.message, button('Retry', () => {
      $('#problem').replaceChildren();
      loadPicker(picker);
    }));
  });
}
function quickTag(item) {
  function add(name) {
    work(async () => {
      const latest = await api('get', {id: item.id});
      if (!latest) throw new Error('This item is no longer available.');
      await saveDraft({...draftOf(latest), ...accept(latest, [name])});
    });
  }
  const picker = tagPicker(tagEntries, item, add);
  popup('Add tag', [hint(titleOf(item)), field('Search or create tag', picker.text), picker.choices,
    hint('Select a tag or type a new one and press Enter.')], [], null, {focus: picker.text, picker});
  loadPicker(picker);
}
function edit(item, restored) {
  work(async () => {
    const draft = restored || draftOf(item);
    const uploads = restored ? item.uploads : [];
    const url = input('url', 8192, 0, draft.url);
    url.type = 'url';
    url.spellcheck = false;
    const title = input('title', 1024, 2, draft.title);
    const summary = input('summary', 4096, 4, draft.summary);
    const notes = input('notes', 65536, item.note ? 8 : 4, draft.notes);
    const unread = checkbox(draft.unread);
    const chips = row(), pending = el('div', 'review'), feedback = hint('');
    const picker = tagPicker(tagEntries, draft, name => {
      picker.text.value = '';
      update(accept(draft, [name]));
      picker.text.focus();
    });
    function update(changes) {
      Object.assign(draft, changes);
      dialog.dirty = true;
      show();
    }
    function show() {
      chips.replaceChildren(...draft.tags.map(name => {
        const remove = button(name, () => update({...dismiss(draft, [name]), tags: draft.tags.filter(t => t !== name)}), 'tag', 'close');
        remove.setAttribute('aria-label', `Remove tag ${name}`);
        return remove;
      }));
      pending.replaceChildren();
      if (draft.suggestions.length) pending.append(review(draft, update));
      picker.show();
    }
    function readFields() {
      if (!item.note) draft.url = url.value;
      draft.title = title.value;
      draft.summary = summary.value;
      draft.notes = notes.value;
      draft.unread = unread.checked;
    }
    function snapshot() {
      readFields();
      return {note: item.note, draft, tag: picker.text.value, uploads};
    }
    function collect() {
      if (picker.value()) {
        Object.assign(draft, accept(draft, [picker.value()]));
        picker.text.value = '';
        show();
      }
      readFields();
      if (!item.note) draft.url = draft.url.trim();
    }
    /** @type {HTMLElement[]} */
    const fields = [field('Title', title)], save = submitButton('Save');
    if (!item.note) fields.push(field('URL', url), field('Summary', summary));
    draft.noteImages = [...draft.noteImages];
    fields.push(noteField(item.note, notes, draft.noteImages, save, uploads), el('label', 'row', unread, 'Read later'),
      group(label('Confirmed tags'), chips, field('Search or create tag', picker.text), picker.choices));
    if (!item.note && status.canSuggest) fields.push(row(button('Suggest tags', () => work(async () => {
      collect();
      feedback.textContent = 'Suggesting tags…';
      const {id, version, title, summary, tags, dismissed, original} = draft;
      const base = {title: original.title, summary: original.summary, tags: original.tags, dismissed: original.dismissed};
      let proposals;
      try { proposals = await api('suggest', {item: {id, version, title, summary, tags, dismissed, original: base}}); }
      finally { feedback.textContent = ''; }
      const seen = new Set([...draft.tags, ...draft.suggestions, ...draft.dismissed].map(key));
      const added = proposals.filter(t => !seen.has(key(t)));
      if (added.length) update({suggestions: [...draft.suggestions, ...added]});
      else feedback.textContent = 'No new suggestions.';
    })), feedback));
    fields.push(pending);
    if (restored) picker.text.value = item.tag;
    show();
    popup(item.note ? 'Edit note' : 'Edit bookmark', fields,
      [hint('Save to apply edits and approvals.'), save], async () => {
        collect();
        await saveDraft(draft);
      }, {focus: title, snapshot, dirty: !!restored, picker});
    loadPicker(picker);
  });
}

async function apply(action, items, tag = '', replacement = '') {
  const selection = items.map(({id, version}) => ({id, version}));
  function project(item) {
    switch (action) {
      case 'delete': return null;
      case 'read': case 'unread': return {...item, unread: action === 'unread'};
      case 'dismiss': return {...item, suggestions: []};
      case 'approve': return {...item, ...accept(item, item.suggestions)};
      case 'addTag': return {...item, ...accept(item, [tag])};
      case 'removeTag': return {...item, tags: item.tags.filter(name => key(name) !== key(tag))};
    }
  }
  const count = await updateRows(items, project, () => api('bulk', {action, selection, tag, replacement}));
  if (modal.open) closePopup();
  const removed = action === 'delete' && items.some(item => item.id === currentId);
  refresh(removed ? null : currentId);
  toast(`${countOf(count, 'item')} ${action === 'delete' ? 'deleted' : 'updated'}.`);
}
function remove(items) {
  if (confirm(`Delete ${countOf(items.length, 'item')} from your library and synced devices? This also deletes any notes.`)) {
    work(() => apply('delete', items));
  }
}
function manage({label: name, count}) {
  const text = input('replacement', 255, 0, name);
  text.required = true;
  const submit = submitButton('Rename');
  submit.disabled = true;
  text.oninput = () => { submit.disabled = !text.value.trim() || text.value.trim() === name; };
  const removeTag = button('Delete tag', () => {
    if (confirm(`Remove “${name}” throughout your library? The items themselves won’t be deleted.`)) {
      work(() => apply('deleteTag', [], name));
    }
  }, 'danger');
  const search = input('target', 255);
  search.placeholder = 'Search existing tags';
  search.spellcheck = false;
  const choices = el('div', 'choices autocomplete');
  function merge(target) {
    if (confirm(`Merge “${name}” into “${target}” across your library?`)) {
      work(() => apply('mergeTag', [], name, target));
    }
  }
  async function loadTargets() {
    try {
      const entries = await api('mergeTargets', {tag: name});
      if (!choices.isConnected) return;
      search.oninput = () => {
        const matches = matching(entries, key(search.value));
        pages(choices, matches, tag => {
          const option = button(el('span', 'grow', tag.label), () => merge(tag.label), 'choice');
          if (tag.reason) option.append(el('span', 'caps accent', tag.reason));
          option.append(label(tag.count));
          return option;
        });
        if (!matches.length) choices.append(hint('No matching tags.'));
        choices.scrollTop = 0;
      };
      /** @type {() => void} */ (search.oninput)();
    } catch (error) {
      if (choices.isConnected) choices.replaceChildren(hint(error.message), button('Retry', loadTargets));
    }
  }
  search.onkeydown = event => { if (event.key === 'Enter') event.preventDefault(); };
  popup('Manage tag', [hint(`“${name}” · ${countOf(count, 'item')}`), field('New tag name', text),
    group(field('Merge into', search), choices)],
  [removeTag, submit], () => {
    const next = cleanTag(text.value);
    if (confirm(`Replace “${name}” with “${next}” throughout your library?`)) return apply('renameTag', [], name, next);
  }, {focus: search});
  loadTargets();
}
function bulkActions(items) {
  const pending = items.filter(item => item.suggestions.length);
  const run = (action, selection = items) => work(() => apply(action, selection));
  const tag = input('tag', 255);
  const add = button('Add tag', () => work(() => apply('addTag', items, cleanTag(tag.value))));
  const removeTag = button('Remove tag', () => work(() => apply('removeTag', items, cleanTag(tag.value))));
  tag.oninput = () => { add.disabled = removeTag.disabled = !tag.value.trim(); };
  /** @type {() => void} */ (tag.oninput)();
  const fields = [
    group(label('Reading list'), row(button('Mark read', () => run('read')), button('Mark unread', () => run('unread')))),
    group(field('Tag name', tag), row(add, removeTag)),
  ];
  if (pending.length) {
    const list = el('div', 'choices');
    pages(list, pending, item => group(el('strong', '', titleOf(item)), hint(item.suggestions.join(' · '))));
    fields.push(group(reviewRow(`Suggested tags · ${countOf(pending.length, 'item')}`,
      () => run('approve', pending), () => run('dismiss', pending), true), list));
  }
  popup(`${items.length} selected`, fields, [button('Delete selected', () => remove(items), 'danger')]);
}

function setStatus(value) {
  status = value;
  const {syncPending, processing} = status;
  const pending = processing.total + syncPending;
  const text = pending ? `Phone · ${pending} pending` : 'Phone status';
  $('#status span').textContent = text;
  $('#status').title = pending ? text : 'Phone status and sync';
  $('#status').setAttribute('aria-label', $('#status').title);
}
let statusRequest = 0;
async function readStatus(feedback) {
  const request = ++statusRequest;
  const reader = readerRequest;
  let next;
  try { next = await api('status', currentId ? {id: currentId} : {}); }
  catch (error) {
    // A missed version check must not lose the event, even outside the list.
    if (request === statusRequest && live && currentId && reader === readerRequest) {
      live.reader = {request: reader};
      live.content(true);
    }
    throw error;
  }
  if (request !== statusRequest) return;
  if (next.authorization !== status.authorization) {
    signOut('Web access changed. Sign in again.', true);
    throw new Error('Session ended.');
  }
  if (live && currentId && reader === readerRequest && (opening || next.readerVersion !== (detail?.item.version || ''))) {
    live.reader = {request: reader, version: next.readerVersion};
    live.content(true);
  }
  const previous = status;
  setStatus(next);
  dialog?.updateStatus?.(feedback);
  if (previous.dropboxConnected !== next.dropboxConnected || next.dropboxConnected &&
      (next.syncRunning || previous.syncRunning || next.syncPending !== previous.syncPending || next.syncLast !== previous.syncLast)) {
    refreshBadges();
  }
}
function refreshBadges() {
  if (!live) return;
  live.badges = true;
  live.content(true);
}

// Transfer progress doesn't invalidate search results or article contents.
async function syncBadges() {
  const list = listRequest, reader = readerRequest;
  const ids = Array.from(rows.keys());
  if (detail && !rows.has(detail.item.id)) ids.unshift(detail.item.id);
  for (let i = 0; i < ids.length; i += 200) {
    const batch = ids.slice(i, i + 200);
    const connected = status.dropboxConnected;
    const {synced} = connected ? await api('syncSnapshot', {ids: batch}) : {};
    if (connected !== status.dropboxConnected || list !== listRequest || reader !== readerRequest) {
      refreshBadges();
      return;
    }
    const restore = listPosition();
    for (const id of batch) {
      rows.get(id)?.sync(synced?.[id]);
      if (detail?.item.id === id) detail.sync(synced?.[id]);
    }
    restore();
  }
}
function failedJob(job, browser) {
  const {queue, id, title, url, kind, message, attempts, retryAt} = job;
  const stage = kind === 'extract' ? 'Offline copy' : 'Summary & tags';
  const retry = retryAt ? `Retry at ${new Date(retryAt).toLocaleString()}` : 'Retry queued';
  function resolve(action) {
    work(async () => {
      let feedback;
      try {
        await api('resolveJob', {queue, attempts, action});
        feedback = action === 'skip' ? 'Job skipped. Bookmark kept.' : 'Retry requested.';
      } finally {
        // A worker may have finished the job while the dialog was open.
        if (!app.hidden) await readStatus(feedback);
      }
    });
  }
  return el('article', 'stack compact panel failure',
    !browser && label(stage), title && title !== url && el('strong', '', title), link(url, '', 'url'),
    !browser && el('p', 'error', message), !browser && hint(`${countOf(attempts, 'attempt')} · ${retry}`),
    row(browser ? link(url, 'Open page') : button('Retry', () => resolve('retry')), button('Skip job', () => resolve('skip')),
      button('Open bookmark', () => { closePopup(); openItem(id, false, true); }, 'quiet')));
}
function phoneStatus() {
  const feedback = el('p', 'accent');
  feedback.setAttribute('role', 'status');
  async function run(op) {
    const result = await api(op);
    const messages = {
      sync: 'Sync requested.', retry: 'Retry requested.', importX: 'Import requested.',
      captureMissing: `${result} offline ${result === 1 ? 'copy' : 'copies'} queued.`,
    };
    await readStatus(messages[op]);
  }
  const last = hint(''), progress = hint(''), error = el('p', 'error');
  const sync = button('', () => work(() => run('sync')), 'primary', 'refresh');
  const syncText = el('span');
  sync.append(syncText);
  const dropbox = group(label('Dropbox'), last, progress, error, row(sync));
  const remaining = el('h3'), counts = hint(''), kinds = hint('');
  const retryAll = button('Retry all', () => work(() => run('retry')));
  const processing = group(label('Processing on phone'), remaining, counts, kinds, row(retryAll));
  function problemList(browser) {
    const heading = label(''), more = hint(''), jobs = group();
    const node = group(heading, more, jobs);
    let shown = [];
    function update(count, entries) {
      node.hidden = !count;
      if (!count) { shown = []; jobs.replaceChildren(); return; }
      heading.textContent = `${browser ? 'Browser capture required · HTTP 403' : 'Needs attention'} · ${countOf(count, 'job')}`;
      more.hidden = !browser && count <= entries.length;
      more.textContent = browser ? 'Open the page in Chrome and choose Capture content in the Bookmarks extension.'
        : `Showing the oldest ${entries.length}. Retry or skip jobs to see more.`;
      if (entries.length !== shown.length || entries.some((job, i) => Object.keys(job).some(key => job[key] !== shown[i][key]))) {
        jobs.replaceChildren(...entries.map(job => failedJob(job, browser)));
        shown = entries;
      }
    }
    return {node, update};
  }
  const attention = problemList(false), browser = problemList(true);
  const capture = button('Save missing offline copies', () => work(() => run('captureMissing')), '', 'import');
  const importX = button('Import recent from X', () => {
    if (confirm('Import up to 100 results from X? X may bill for returned posts, including ones you’ve already saved. This is not a full history.')) {
      work(() => run('importX'));
    }
  });
  function updateStatus(message) {
    if (message) feedback.textContent = message;
    feedback.hidden = !feedback.textContent;
    const {dropboxConnected, syncLast, syncPending, syncAfter, syncStatus, syncError, syncRunning} = status;
    clearTimeout(dialog.syncTimer);
    dropbox.hidden = !dropboxConnected;
    if (dropboxConnected) {
      const delay = syncAfter - Date.now();
      syncText.textContent = syncRunning ? 'Syncing…' : syncError ? 'Retry sync' : 'Sync now';
      sync.disabled = syncRunning || delay > 0;
      if (delay > 0) dialog.syncTimer = setTimeout(updateStatus, Math.min(delay, 2147483647));
      const when = syncLast ? `Last synced ${new Date(syncLast).toLocaleString()}` : 'No completed sync yet';
      last.textContent = `${when} · ${syncPending} pending`;
      progress.textContent = delay > 0 ? `Retry at ${new Date(syncAfter).toLocaleTimeString()}` : syncStatus;
      progress.hidden = !progress.textContent;
      error.textContent = syncError;
      error.hidden = !syncError;
    }
    const {total, queued, active, retry, extract, enrich, failed, failures: jobs} = status.processing;
    remaining.textContent = total ? `${total} remaining` : 'Up to date';
    counts.textContent = `${queued} queued · ${active} active · ${retry} delayed`;
    kinds.textContent = `Offline copies: ${extract} · Summaries & tags: ${enrich}`;
    retryAll.parentElement.hidden = failed < 2;
    browser.update(status.processing.browser, status.processing.browserJobs);
    attention.update(failed, jobs);
    importX.hidden = !status.xConnected;
  }
  popup('Phone status', [feedback, dropbox, processing, browser.node, attention.node, row(capture, importX)],
    [button('Refresh status', () => work(() => readStatus()), '', 'refresh'), button('Done', closePopup, 'primary')],
    null, {updateStatus});
  updateStatus();
}
$('#status').onclick = () => work(async () => { await readStatus(); phoneStatus(); });

// Import preview indices are source row numbers, not offsets in the current folder view.
function importSource() {
  const file = input('file');
  file.type = 'file';
  file.accept = '.html,.htm,.xml,.json,.txt';
  const paste = input('text', null, 6);
  paste.placeholder = 'https://…';
  paste.spellcheck = false;
  const preview = submitButton('Preview');
  function source() {
    paste.disabled = !!file.files.length;
    preview.disabled = !file.files.length && !paste.value.trim();
  }
  file.onchange = paste.oninput = source;
  source();
  popup('Import bookmarks', [
    group(field('Choose a UTF-8 file', file), hint('Brave HTML, Pinboard JSON or XML, or plain text · 16 MiB max')),
    field('Or paste links', paste),
  ], [preview], async () => {
    let text = paste.value;
    const selected = file.files[0];
    if (selected) {
      if (selected.size > 16 * 1024 * 1024) throw new Error('Choose a file of at most 16 MiB.');
      const bytes = await selected.arrayBuffer();
      try { text = new TextDecoder('utf-8', {fatal: true}).decode(bytes); }
      catch { throw new Error('Choose a UTF-8 bookmark export, not a ZIP or binary file.'); }
    }
    if (text.length > 16 * 1024 * 1024) throw new Error('Split the import into smaller batches (16 Mi characters max).');
    const plan = await api('preview', {text});
    importPreview(plan, plan.folders, new Set(), input('tags'));
  }, {focus: paste});
}
function importDetails(title, lines) {
  return lines.length ? el('details', '', el('summary', '', title), ...lines.map(hint)) : null;
}
function importRow(item, box) {
  const title = item.title || item.url || 'Untitled note';
  const detail = item.url ? item.url !== title && item.url : 'Note';
  return el(box ? 'label' : 'div', 'choice', box, el('span', 'grow', title, detail && el('small', '', detail)));
}
function importPreview(plan, folders, excluded, tags) {
  const {token, items, duplicates, warnings, failures, conflicts, failed} = plan;
  const fields = [];
  const submit = submitButton('Import');
  const select = button('', () => {
    const clear = count === items.length;
    for (const {index} of items) {
      if (clear) excluded.add(index);
      else excluded.delete(index);
    }
    count = clear ? 0 : items.length;
    update();
    populate();
  });
  const selected = el('span', 'caps grow accent');
  let count = items.reduce((n, item) => n + Number(!excluded.has(item.index)), 0);
  function update() {
    selected.textContent = `${count} / ${items.length} selected`;
    select.textContent = count === items.length ? 'Clear all' : 'Select all';
    submit.disabled = !count;
    submit.textContent = `Import ${count}`;
  }
  const choices = el('div', 'choices');
  function populate() {
    pages(choices, items, item => importRow(item, checkbox(!excluded.has(item.index), checked => {
      if (checked) excluded.delete(item.index);
      else excluded.add(item.index);
      count += checked ? 1 : -1;
      update();
    })));
  }
  const foldersButton = plan.folders.some(Boolean) && button(`Folders · ${folders.length}`, () => {
    folderPicker(plan, folders, excluded, tags);
  });
  update();
  fields.push(row(selected, foldersButton, items.length > 0 && select));
  if (items.length) {
    tags.placeholder = 'work, reading';
    populate();
    fields.push(field('Common tags (comma-separated)', tags), choices);
  } else fields.push(hint('No new items in this preview.'));
  if (duplicates.length) {
    const list = el('div', 'choices');
    const details = el('details', '', el('summary', '', `${countOf(duplicates.length, 'duplicate')} · skipped`), list);
    details.ontoggle = () => {
      if (details.open && !list.childElementCount) pages(list, duplicates, item => importRow(item));
    };
    fields.push(details);
  }
  if (conflicts || failed) fields.push(hint(`${countOf(conflicts, 'conflict')} skipped · ${failed} failed`));
  if (plan.notes || plan.unread) fields.push(hint(`${countOf(plan.notes, 'note')} · ${plan.unread} read later`));
  fields.push(importDetails('Warnings', warnings), importDetails('Failures', failures));
  async function cancel() {
    closePopup();
    await api('cancel', {token});
  }
  popup('Import preview', fields.filter(Boolean), [button('Change source', () => work(async () => {
    await api('cancel', {token});
    importSource();
  })), submit], async () => {
    const selection = [];
    for (const {index} of items) if (!excluded.has(index)) selection.push(index);
    const common = tags.value.split(',').map(t => t.trim()).filter(Boolean);
    const outcome = await api('commit', {token, folders, selection, tags: common});
    refresh();
    popup('Import complete', [
      el('h3', '', `${outcome.saved} saved`), hint(`${outcome.skipped} skipped · ${outcome.failed} failed`),
      importDetails('Failures', outcome.failures),
    ].filter(Boolean), [button('Done', closePopup, 'primary')]);
  }, {cancel});
}
function folderPicker(plan, folders, excluded, tags) {
  const paths = plan.folders, selected = new Set(folders);
  const list = el('div', 'choices'), submit = submitButton('Apply folders');
  const select = button('', () => {
    if (selected.size === paths.length) selected.clear();
    else for (const path of paths) selected.add(path);
    paint();
  });
  // An empty path represents loose bookmarks, not the parent of the whole tree.
  const groups = new Map();
  for (const path of paths) {
    let prefix = path;
    while (true) {
      if (!groups.has(prefix)) groups.set(prefix, []);
      groups.get(prefix).push(path);
      const end = prefix.lastIndexOf(' / ');
      if (end < 0) break;
      prefix = prefix.slice(0, end);
    }
  }
  function paint() {
    select.textContent = selected.size === paths.length ? 'Clear all' : 'Select all';
    submit.disabled = !selected.size;
    for (const box of list.querySelectorAll('input')) {
      const members = groups.get(box.value);
      let count = 0;
      for (const path of members) if (selected.has(path)) count++;
      box.checked = count === members.length;
      box.indeterminate = count > 0 && !box.checked;
    }
  }
  pages(list, [...groups.keys()].sort((a, b) => a.localeCompare(b)), path => {
    const members = groups.get(path);
    const box = checkbox(members.every(member => selected.has(member)), checked => {
      for (const member of members) {
        if (checked) selected.add(member);
        else selected.delete(member);
      }
      paint();
    });
    box.value = path;
    box.indeterminate = !box.checked && members.some(member => selected.has(member));
    return el('label', 'choice', box, el('span', 'grow', path || 'Outside folders'));
  });
  paint();
  function back() { importPreview(plan, folders, excluded, tags); }
  popup('Choose folders', [row(select), list], [button('Back', back), submit], async () => {
    const folders = paths.filter(path => selected.has(path));
    const next = await api('folders', {token: plan.token, folders});
    importPreview(next, folders, excluded, tags);
  }, {cancel: back});
}

$('#add-link').onclick = () => create(false);
$('#add-note').onclick = () => create(true);
$('#import').onclick = importSource;
document.addEventListener('keydown', event => {
  if (app.hidden || busy || event.isComposing || event.defaultPrevented) return;
  if (modal.open) {
    if ((event.ctrlKey || event.metaKey) && event.key === 'Enter' && dialog.submit) {
      event.preventDefault();
      form.requestSubmit();
    }
    return;
  }
  if (event.ctrlKey || event.altKey || event.metaKey) return;
  if (event.key === 'Escape') {
    if (event.target === search && search.value) return;
    if (!$('#actions').hidden) {
      all.checked = false;
      /** @type {() => void} */ (all.onchange)();
    } else closeReader();
  } else if (event.key === '/' && event.target !== search) {
    event.preventDefault();
    if (phone.matches) closeReader();
    search.focus();
    search.select();
  } else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
    if (reader.contains(/** @type {Node} */ (event.target)) || (phone.matches && currentId)) return;
    const active = /** @type {Element} */ (event.target).closest('.card, .directory');
    const next = event.key === 'ArrowDown' ? active?.nextElementSibling : active?.previousElementSibling;
    const target = active ? /** @type {HTMLElement} */ (next?.querySelector('.headline, .tag-link')) : $('#rows .headline, #rows .tag-link');
    if (target) {
      event.preventDefault();
      target.focus();
    }
  }
});
connect(false);
