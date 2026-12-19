import {access, currentPhone, openPhone, phoneOrigin, phoneRequest, savedPhone} from './phone.js';

/** @param {string} selector */
const $ = selector => /** @type {HTMLElement} */ (document.querySelector(selector));
const send = /** @type {HTMLButtonElement} */ ($('#send')), capture = /** @type {HTMLButtonElement} */ ($('#capture'));
const connect = /** @type {HTMLButtonElement} */ ($('#connect')), edit = /** @type {HTMLButtonElement} */ ($('#edit'));
const changed = 'The page changed. Reopen Bookmarks on the page you want to save.';
/** @type {ChromeTab} */
let source;
/** @type {Awaited<ReturnType<typeof savedPhone>>} */
let phone;
let paired, canCapture, stale = false, busy = false;

function message(text, error = false) {
  $('#status').classList.toggle('error', error);
  $('#status').textContent = text;
}
function controls() {
  edit.disabled = busy;
  edit.classList.toggle('primary', !paired);
  connect.disabled = busy || !paired;
  send.disabled = busy || !paired || !source || stale;
  capture.disabled = send.disabled || !canCapture;
}
/** @param {ChromeTab} tab */
function selectPage(tab) {
  if (!tab?.url || tab.pendingUrl || tab.discarded || !/^https?:\/\//.test(tab.url)) return 'Open an HTTP or HTTPS page first.';
  const url = new URL(tab.url);
  if (url.username || url.password) return 'Remove credentials from the page address first.';
  if (tab.url.length > 8192) return 'This address is too long to save.';
  if (phoneOrigin(url.origin)) return 'Switch from your phone tab to a page you want to save.';
  source = tab;
  const post = /^(?:(?:www|mobile)\.)?(?:x|twitter)\.com$|^m\.twitter\.com$/.test(url.hostname) &&
    /^\/(?:i\/web|\w+)\/status(?:es)?\/\d+(?:\/|$)/.test(url.pathname);
  canCapture = url.protocol === 'https:' && (post || !/(^|\.)(x|twitter|twimg)\.com\.*$/.test(url.hostname));
  $('#host').textContent = url.host;
  $('#host').title = tab.url;
  if (canCapture) $('#title').textContent = tab.title;
  else $('#notice').textContent = 'Only the link can be sent for HTTP pages and X pages other than posts.';
  $('#page').hidden = false;
}
chrome.tabs.onUpdated.addListener((id, change) => {
  if (id === source?.id && (change.status === 'loading' || change.url && change.url !== source.url)) {
    stale = true;
    controls();
    message(changed, true);
  }
});
async function currentPage() {
  const tab = await chrome.tabs.get(source.id).catch(() => null);
  return !stale && tab?.active && !tab.pendingUrl && !tab.discarded && tab.url === source.url;
}

// Runs in the tab's isolated world. Chrome extension messages are JSON, so
// bridge bounded pieces; the phone receives the original as one binary body.
async function readOriginal(page, url, ticket) {
  if (location.href !== page) return 0;
  let response;
  try {
    response = await fetch(url, {mode: 'cors', credentials: /(^|\.)(x|twitter)\.com$/.test(location.hostname) ? 'omit' : 'same-origin',
      signal: AbortSignal.timeout(300000)});
  } catch { return 0; }
  const limit = 260 * 1024 * 1024;
  if (!response.ok || !response.body || Number(response.headers.get('Content-Length')) > limit) return 0;
  const reader = response.body.getReader();
  let total = 0, pending = [], length = 0;
  try {
    while (true) {
      const {value, done} = await reader.read();
      if (!done) {
        total += value.length;
        if (total > limit) return 0;
        pending.push(value);
        length += value.length;
      }
      if (length && (done || length >= 1024 * 1024)) {
        const part = await new Promise((resolve, reject) => {
          const file = new FileReader();
          file.onerror = () => reject(file.error);
          file.onload = () => resolve(String(file.result).split(',')[1]);
          file.readAsDataURL(new Blob(pending));
        });
        await chrome.runtime.sendMessage({ticket, part});
        pending = [];
        length = 0;
      }
      if (done) return total;
    }
  } finally { await reader.cancel(); }
}

async function original(url) {
  const ticket = crypto.randomUUID(), parts = [];
  function receive(message, sender, reply) {
    if (sender.tab?.id !== source.id || message?.ticket !== ticket) return;
    const raw = atob(message.part), bytes = new Uint8Array(raw.length);
    for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
    parts.push(new Blob([bytes]));
    reply({});
  }
  chrome.runtime.onMessage.addListener(receive);
  try {
    const [result] = await chrome.scripting.executeScript({
      target: {tabId: source.id}, world: 'ISOLATED', func: readOriginal, args: [source.url, url, ticket],
    });
    if (!result?.result) return null;
    const image = new Blob(parts);
    return image.size === result.result ? image : null;
  } finally { chrome.runtime.onMessage.removeListener(receive); }
}

async function upload(body) {
  if (!await currentPhone(phone)) throw new Error('Phone settings changed. Reopen Bookmarks.');
  const id = await phoneRequest(phone, 'begin', {url: body.url});
  const post = /(^|\.)(x|twitter)\.com$/.test(new URL(body.url).hostname);
  const pictures = [];
  for (const [index, item] of body.images.entries()) {
    if (!await currentPage()) throw new Error(changed);
    message(`Sending picture ${index + 1} of ${body.images.length}…`);
    const file = await original(item.url);
    if (file) {
      if (!await currentPage()) throw new Error(changed);
      item.hash = await phoneRequest(phone, 'image', file, id);
      if (!item.hash) continue;
    } else if (post) continue;
    pictures.push(item);
  }
  body.images = pictures;
  return id;
}

async function save(content) {
  if (busy || !paired || !source || stale || (content && !canCapture)) return;
  busy = true;
  controls();
  message(content ? 'Reading article…' : 'Sending link…');
  try {
    let body, captureId;
    if (content) {
      if (!await currentPage()) return message(changed, true);
      const [snapshot] = await chrome.scripting.executeScript({
        target: {tabId: source.id}, world: 'ISOLATED', files: ['capture.js'],
      });
      if (!snapshot?.result) {
        const post = /(^|\.)(x|twitter)\.com$/.test(new URL(source.url).hostname);
        return message(post ? 'Could not find this post. Scroll to the original post and try again.' :
          'No readable article. Wait for the page to load or send just the link.', true);
      }
      body = JSON.parse(snapshot.result);
      if (body.url !== source.url) return message(changed, true);
      if (body.images.length) captureId = await upload(body);
      message('Sending content…');
    } else {
      body = {url: source.url, description: '', unread: false};
    }
    // Both write endpoints authenticate the token before reading the body.
    const [samePhone, samePage] = await Promise.all([currentPhone(phone), currentPage()]);
    if (!samePhone) throw new Error('Phone settings changed. Reopen Bookmarks.');
    if (!samePage || stale) return message(changed, true);
    await phoneRequest(phone, content ? 'rendered' : 'save', body, captureId);
    window.close();
  } catch (error) {
    message(error.message, true);
    paired = await currentPhone(phone);
  } finally {
    busy = false;
    controls();
  }
}

send.onclick = () => save(false);
capture.onclick = () => save(true);
edit.onclick = () => location.replace('setup.html');
connect.onclick = async () => {
  try { await openPhone(phone.origin); }
  catch { message('Could not open your phone. Check the address and site access.', true); }
};

async function init() {
  const [[tab], selected] = await Promise.all([chrome.tabs.query({active: true, currentWindow: true}), savedPhone()]);
  phone = selected;
  const problem = selectPage(tab);
  $('#address').textContent = phone.origin;
  paired = !!phone.token && await chrome.permissions.contains(access(phone.origin));
  if (!phone.token) message('Pair your phone in Settings to send bookmarks.');
  else if (!paired) message('Use Verify phone in Settings to restore site access.');
  else if (problem) message(problem);
  controls();
}
init().catch(() => message('Could not read the page or phone address. Reopen Bookmarks.', true));
