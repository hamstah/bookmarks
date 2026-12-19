import test from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {mkdtemp, readFile, rm} from 'node:fs/promises';
import {createServer} from 'node:http';
import {tmpdir} from 'node:os';
import {join} from 'node:path';

// Exercise the real popup and capture expression against a local, already loaded timeline.
async function scenario(capture, popup) {
  const check = (condition, message) => { if (!condition) throw new Error(message); };
  const post = 'https://x.com/author/status/18446744073709551615?s=20';
  let tab;
  Object.assign(chrome, {
    tabs: {onUpdated: {addListener() {}}, query: async () => [tab], get: async () => tab},
    storage: {local: {setAccessLevel: async () => {}, get: async () => ({origin: 'https://phone.local:8443', token: 'a'.repeat(43)})}},
    permissions: {contains: async () => true},
  });
  for (const [url, allowed] of [[post, true], ['https://twitter.com/i/web/status/42', true],
    ['https://mobile.twitter.com/other/status/42/photo/1', true], ['https://x.com/home', false],
    ['https://twitter.com/user/status/not-a-number', false], ['https://pbs.twimg.com/user/status/42', false],
    ['http://x.com/user/status/42', false], ['https://example.org/', true]]) {
    tab = {url, id: 1, title: 'Post'};
    await import(`${popup}?${encodeURIComponent(url)}`);
    await new Promise(resolve => setTimeout(resolve, 0));
    check(!document.querySelector('#send').disabled && document.querySelector('#capture').disabled !== allowed, `Popup: ${url}`);
  }
  const photo = n => `<div data-testid="tweetPhoto"><img alt="Landscape ${n}" src="https://pbs.twimg.com/media/${n}"></div>`;
  const tweet = (id, name, text, media = '') => `<article data-testid="tweet">
    <div data-testid="User-Name"><span>Display ${name}</span><span>@${name}</span> · 2h</div>
    <img src="https://pbs.twimg.com/profile_images/avatar">
    <a role="link" href="/${name}/status/${id}"><time datetime="2026-03-04T05:06:07Z"></time></a>
    <div data-testid="tweetText">${text}</div>${media}</article>`;
  const quote = `<div role="link"><div data-testid="User-Name">Other writer @quoted</div>
    <div data-testid="tweetText">Quoted words</div>${photo(4)}</div>`;
  const poster = '<video poster="https://pbs.twimg.com/ext_tw_video_thumb/6"></video>';
  const timeline = document.createElement('main');
  document.body.append(timeline);
  timeline.innerHTML = tweet(41, 'before', 'Ancestor') +
    tweet('18446744073709551615', 'author', 'First line<br>Next <a href="https://example.org/">link</a>',
      photo(1) + photo(2) + photo(3) + quote) +
    tweet(43, 'Author', 'Continuation', photo(5) + poster + photo(5) + photo('failed')) +
    tweet(44, 'someone', 'Interruption', photo(7)) + tweet(45, 'author', 'Too late', photo(8));
  const calls = [];
  for (const href of ['https://x.com/home', 'https://pbs.twimg.com/a/status/42', 'https://twitter.com/author/status/999']) {
    check(!await capture({href}), `Captured wrong page: ${href}`);
  }
  const result = JSON.parse(await capture({href: post}));
  check(result.url === post && result.author === 'Display author @author', 'Main post');
  check(result.text.includes('2026-03-04T05:06:07Z') && result.text.includes('First line\nNext link') &&
    result.text.includes('Quoted post: Other writer @quoted\nQuoted words') && result.text.includes('Continuation') &&
    !/Ancestor|Interruption|Too late/.test(result.text), `Thread: ${result.text}`);
  check(result.links.join() === 'https://example.org/', 'Links');
  check(result.images[3].alt === 'Landscape 4' && result.images.every(image => !image.jpeg), 'Metadata only');
  const canvas = document.createElement('canvas');
  canvas.width = 1600;
  canvas.height = 800;
  const context = canvas.getContext('2d'), pixels = context.createImageData(1600, 800);
  let seed = 12;
  for (let i = 0; i < pixels.data.length; i++) {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    pixels.data[i] = i % 4 === 3 ? 255 : seed >>> 24;
  }
  context.putImageData(pixels, 0, 0);
  const large = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'));
  const small = large.slice(0, 32);
  const hash = async blob => Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', await blob.arrayBuffer())),
    byte => byte.toString(16).padStart(2, '0')).join('');
  const batch = 'c'.repeat(64), uploads = [];
  let receive, rendered;
  chrome.runtime = {
    onMessage: {addListener: listener => { receive = listener; }, removeListener: () => { receive = null; }},
    sendMessage: message => new Promise(resolve => receive(message, {tab}, resolve)),
  };
  chrome.scripting = {executeScript: async ({func, args}) => {
    const location = new URL(tab.url);
    const result = func ? await Function('location', `return (${func})`)(location)(...args) : capture(location);
    return [{result}];
  }};
  window.close = () => {};
  window.fetch = async (url, options) => {
    if (!url.startsWith('https://phone.local:8443/')) {
      calls.push({url, ...options});
      if (url.includes('failed')) throw new TypeError('CORS');
      return new Response(url.includes('/1?') ? large : small);
    }
    const op = url.split('/').pop();
    const reply = value => new Response(JSON.stringify(value), {headers: {'Content-Type': 'application/json'}});
    if (op === 'begin') return reply(batch);
    check(options.headers['X-Capture'] === batch, 'Upload session');
    if (op === 'image') {
      check(options.headers['Content-Type'] === 'application/octet-stream' && options.body instanceof Blob, 'Binary upload');
      uploads.push(options.body);
      return reply(await hash(options.body));
    }
    rendered = JSON.parse(options.body);
    return reply('a'.repeat(64));
  };
  async function send(url) {
    tab = {url, id: 1, title: 'Post', active: true};
    await import(`${popup}?send=${encodeURIComponent(url)}`);
    await new Promise(resolve => setTimeout(resolve, 0));
    rendered = null;
    await document.querySelector('#capture').onclick();
    check(rendered, `Save: ${document.querySelector('#status').textContent}`);
  }
  await send(post);
  check(calls.length === 7 && calls.every(({url, mode, credentials}) => mode === 'cors' && credentials === 'omit' &&
    new URL(url).searchParams.get('name') === 'orig'), 'Original media fetch');
  check(rendered.images.map(image => new URL(image.url).pathname.split('/').pop()).join() === '1,2,3,4,5,6', 'Media order');
  check(uploads.length === 6 && rendered.images[0].hash === await hash(large) && uploads[0].size > 1024 * 1024, 'Streamed PNG changed');
  timeline.innerHTML = tweet(42, 'author', 'Gallery', Array.from({length: 28}, (_, i) => photo(i)).join(''));
  const gallery = JSON.parse(await capture({href: 'https://twitter.com/i/web/status/42'}));
  check(gallery.images.length === 24 && gallery.images.at(-1).alt === 'Landscape 23', 'Picture limit');
  const article = (author, id, text, media = '') => `<article>
    <div data-post-avatar="true"><a href="/${author}"><img src="https://pbs.twimg.com/profile_images/avatar"></a></div>
    <a href="/${author}"><div>Display ${author}</div></a><a href="/${author}">@${author}</a>
    <div dir="auto" lang="en"><span>${text}</span></div>${media}
    <a href="/${author}/status/${id}">8:30 PM · Jun 1, 2024</a>
    <a href="/${author}/status/${id}">100 Views</a></article>`;
  const target = '9999999999999999999';
  const permalink = `/test_author/status/${target}`;
  const address = `https://x.com${permalink}`;
  const photos = Array.from({length: 8}, (_, i) =>
    `<img loading="lazy" src="https://pbs.twimg.com/media/${i}?format=jpg&name=large" alt="Slide ${i}">
     <a href="${permalink}/photo/${i + 1}">View media</a>`).join('');
  timeline.innerHTML = article('test_author', '12', `<a href="${permalink}">Ancestor</a>`,
    `<div role="link"><a href="${permalink}">Quote</a></div>`);
  check(!capture({href: address}), 'Mistook a linked or quoted post for the open post');
  timeline.insertAdjacentHTML('beforeend', article('test_author', target, 'A night under the stars', photos) +
    article('test_author', '13', 'Continuation') + article('other', '14', 'Other reply'));
  await send(address);
  check(rendered.author === 'Display test_author @test_author' && rendered.text.includes('8:30 PM · Jun 1, 2024') &&
    rendered.text.includes('A night under the stars') && rendered.text.includes('Continuation') &&
    !/Ancestor|Quote|Other reply|Views|View media/.test(rendered.text), 'Wrong detail post or extra controls');
  check(rendered.images.length === 8 && rendered.images.every((img, i) =>
    img.url === `https://pbs.twimg.com/media/${i}?format=jpg&name=orig` && img.hash), 'Missing original gallery photos');
  timeline.innerHTML = '<article>Story<img width="80" height="80" src="https://example.org/1?photo">' +
    '<img width="80" height="80" src="https://assets.example.org/failed"></article>';
  await send('https://example.org/story');
  check(rendered.images.length === 2 && rendered.images[0].hash === await hash(large) &&
    rendered.images[1].url === 'https://assets.example.org/failed' && !rendered.images[1].hash, 'Original or URL fallback');
}

test('Chrome captures status pages, self replies, quotes, photos and posters only', async t => {
  const dir = await mkdtemp(join(tmpdir(), 'bookmarks-capture-'));
  t.after(() => rm(dir, {recursive: true, force: true, maxRetries: 3}));
  const base = new URL('../chrome-extension/', import.meta.url);
  const template = await readFile(new URL('popup.html', base), 'utf8');
  const script = await readFile(new URL('capture.js', base), 'utf8');
  const page = template.replace('<script type="module" src="popup.js"></script>', () => `<script type="module">
    const report = fetch.bind(window);
    (${scenario})(location => (${script}), '/popup.js').then(() => report('/result/passed'),
      error => report('/result/' + encodeURIComponent(error.message)));
  </script>`);
  const result = Promise.withResolvers();
  const server = createServer((request, response) => {
    const path = request.url.split('?')[0];
    if (path === '/') {
      response.setHeader('Content-Security-Policy', "img-src data:; media-src 'none'; connect-src 'self'");
      response.end(page);
    } else if (path === '/popup.js' || path === '/phone.js') {
      response.setHeader('Content-Type', 'text/javascript');
      readFile(new URL(path.slice(1), base)).then(data => response.end(data), result.reject);
    } else {
      if (path.startsWith('/result/')) result.resolve(decodeURIComponent(path.slice(8)));
      response.writeHead(404).end();
    }
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(() => server.close());
  const browser = spawn(process.env.CHROMIUM || 'chromium', ['--headless', '--disable-gpu', '--no-first-run',
    `--user-data-dir=${dir}/profile`, `http://127.0.0.1:${server.address().port}/`], {stdio: 'ignore'});
  browser.on('error', result.reject);
  browser.on('exit', () => result.reject(new Error('Chromium exited before reporting a result')));
  const timer = setTimeout(() => result.reject(new Error('Chromium timed out')), 15000);
  try {
    assert.equal(await result.promise, 'passed');
  } catch (error) {
    if (error.code === 'ENOENT' && !process.env.CHROMIUM) return t.skip('Set CHROMIUM to a Chromium executable');
    throw error;
  } finally {
    clearTimeout(timer);
    if (browser.kill()) await once(browser, 'exit');
  }
});
