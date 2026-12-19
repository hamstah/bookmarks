// Chrome returns the result of this expression to the extension popup.
(() => {
  'use strict';
  const page = new URL(location.href);
  const isX = url => /(^|\.)(x|twitter|twimg)\.com\.*$/.test(url.hostname);
  if (page.protocol !== 'https:' || page.username || page.password ||
      page.href.length > 8192 || !document.body || window !== window.top ||
      (document.querySelector('#login[action="/api/login"]') && document.querySelector('#app'))) return null;

  function clean(value, limit) {
    return value.slice(0, limit).replace(/\0/g, '').replace(/\bhttps?:\/\/[^\s/?#]*@\S*/gi, '')
      .replace(/[\uD800-\uDBFF]$/, '').toWellFormed().trim();
  }
  function compact(value, limit) {
    return clean(value, limit).replace(/\s+/g, ' ');
  }
  function resolve(value) {
    if (!value || value.length > 8192 || !value.trim() || value.trimStart().startsWith('#')) return;
    let url;
    try { url = new URL(value, document.baseURI); } catch { return; }
    if (/^https?:$/.test(url.protocol) && !url.username && !url.password && !isX(url) && url.href.length <= 8192) return url;
  }
  function meta(name) {
    return /** @type {HTMLMetaElement} */ (document.head?.querySelector(`meta[name="${name}" i],meta[property="${name}" i]`))?.content || '';
  }
  const links = new Set(), images = [];

  const status = /^\/(?:i\/web|\w+)\/status(?:es)?\/(\d+)(?:\/|$)/;
  if (isX(page)) {
    const id = status.exec(page.pathname)?.[1];
    if (!id || !/^(?:(?:www|mobile)\.)?(?:x|twitter)\.com$|^m\.twitter\.com$/.test(page.hostname)) return null;
    return thread(id);
  }

  function thread(id) {
    const media = new Map(), chunks = [];
    let author = '', owner = '', remaining = 65536;
    function byline(node) {
      const text = compact(/** @type {HTMLElement} */ (node)?.innerText || '', 512);
      const handle = [...text.matchAll(/@\w+/g)].at(-1);
      return handle ? `${text.slice(0, handle.index).trim()} ${handle[0]}`.trim() : text;
    }
    // X's newer layout uses profile links and a plain permalink instead of
    // User-Name and <time>. Never identify a post by a link in its text or quote.
    function profileName(link) {
      const handle = link.textContent.trim();
      if (!/^@\w+$/.test(handle) || link.getAttribute('href')?.toLowerCase() !== `/${handle.slice(1).toLowerCase()}`) return '';
      return handle;
    }
    function postInfo(article) {
      const name = article.querySelector('[data-testid="User-Name"]');
      if (name) {
        const time = [...article.querySelectorAll('time[datetime]')].find(node =>
          node.closest('article') === article && !node.closest('div[role="link"]'));
        const href = time?.closest('a[href]')?.getAttribute('href');
        return {id: href && status.exec(new URL(href, page).pathname)?.[1], user: byline(name),
          date: time?.getAttribute('datetime'), name, textSelector: '[data-testid="tweetText"]'};
      }
      const anchors = [...article.querySelectorAll('a[href]')].filter(a =>
        a.closest('article') === article && !a.closest('div[lang],div[role="link"]'));
      const profile = anchors.find(profileName);
      if (!profile) return;
      const path = profile.getAttribute('href');
      const display = anchors.find(a => a !== profile && a.getAttribute('href') === path && a.textContent.trim());
      const user = compact(`${display?.textContent || ''} ${profileName(profile)}`, 512);
      for (const a of anchors) {
        const url = new URL(a.getAttribute('href'), page);
        const match = /^\/(\w+)\/status(?:es)?\/(\d+)\/?$/.exec(url.pathname);
        if (url.origin === page.origin && match && `/${match[1]}`.toLowerCase() === path.toLowerCase()) {
          return {id: match[2], user, date: compact(a.textContent, 128), name: profile, textSelector: 'div[lang]'};
        }
      }
    }
    for (const article of document.querySelectorAll('article')) {
      if (article.parentElement.closest('article')) continue;
      const post = postInfo(article);
      if (!owner && post?.id !== id) continue;
      if (!post) break;
      const {user, date, name, textSelector} = post;
      const handle = user.match(/@\w+$/)?.[0].toLowerCase();
      if (!handle || (owner && owner !== handle)) break;
      owner = handle;
      author ||= user;
      const lines = [date ? `${user} · ${date}` : user];
      for (const node of article.querySelectorAll(`[data-testid="User-Name"],${textSelector}`)) {
        if (node === name) continue;
        if (node.matches('[data-testid="User-Name"]')) {
          lines.push(`Quoted post: ${byline(node)}`);
          continue;
        }
        if (node.parentElement.closest(textSelector)) continue;
        if (textSelector === 'div[lang]') {
          const quote = node.closest('div[role="link"],article');
          if (quote && quote !== article) {
            const profile = [...quote.querySelectorAll('a[href]')].find(profileName);
            if (profile) lines.push(`Quoted post: ${profileName(profile)}`);
          }
        }
        const copy = /** @type {Element} */ (node.cloneNode(true));
        for (const img of copy.querySelectorAll('img[alt]')) img.replaceWith(img.getAttribute('alt'));
        for (const br of copy.querySelectorAll('br')) br.replaceWith('\n');
        lines.push(clean(copy.textContent, remaining));
        for (const a of node.querySelectorAll('a[href]')) {
          if (links.size === 16) break;
          const link = resolve(a.getAttribute('href'));
          if (link) links.add(link.href);
        }
      }
      const chunk = lines.join('\n');
      chunks.push(chunk);
      for (const img of article.querySelectorAll('[data-testid="tweetPhoto"] img,img[src^="https://pbs.twimg.com/media/"],video[poster]')) {
        if (media.size === 24) break;
        const src = img instanceof HTMLImageElement ? img.currentSrc || img.src : img.getAttribute('poster');
        if (!src || src.length > 8192 || !/^https:\/\/(?:[\w-]+\.)+twimg\.com\//i.test(src)) continue;
        const original = new URL(src);
        original.searchParams.set('name', 'orig');
        if (!media.has(original.href)) media.set(original.href, compact(img.getAttribute('alt') || img.getAttribute('aria-label') || '', 1024));
      }
      remaining -= chunk.length + 2;
      if (remaining <= 0) break;
    }
    if (!owner) return null;
    for (const [url, alt] of media) images.push({url, alt});
    return JSON.stringify({url: page.href, title: `${author} on X`, author, description: '',
      text: clean(chunks.join('\n\n'), 65536), links: [...links], images});
  }

  const canonical = resolve(document.head?.querySelector('link[rel~="canonical" i]')?.getAttribute('href') || meta('og:url'));
  const excluded = 'script,style,noscript,svg,iframe,object,embed,canvas,template,audio,video,nav,aside,footer,' +
    'body > header,.site-header,.site-footer,.navigation,[role=toolbar],form,fieldset,label,input,textarea,' +
    'select,option,button,dialog,[contenteditable],[inert],[hidden],' +
    '[aria-hidden="true" i],[role=navigation],[role=banner],[role=contentinfo],[role=dialog],[role=button],' +
    '[role=menu],[role=search],[role=textbox],[role=combobox],[role=searchbox],.sr-only,.visually-hidden,' +
    '.screen-reader-text,.ad,.ads,.advertisement,.comments,#comments,.comment,.social-share,.related-posts,' +
    '.cookie-banner,.twitter-tweet,.twitter-timeline,[data-tweet-id],details:not([open])';
  function skip(element) {
    if (element.isContentEditable || element.matches(excluded)) return true;
    const style = /** @type {CSSStyleDeclaration & {webkitTextSecurity?: string}} */ (getComputedStyle(element));
    return style.display === 'none' || style.visibility !== 'visible' || style.opacity === '0' ||
      style.contentVisibility === 'hidden' || (style.webkitTextSecurity && style.webkitTextSecurity !== 'none');
  }
  function visible(selector) {
    const root = document.querySelector(selector);
    for (let node = root; node; node = node.parentElement) if (skip(node)) return null;
    return root;
  }
  const repo = page.hostname === 'github.com' && page.pathname.match(/^\/([^/]+)\/([^/]+)\/?$/);
  const readme = repo && visible('#readme article,article.markdown-body,#readme .markdown-body');
  const root = readme || visible('main article,[role=main] article') || visible('article') ||
    visible('main,[role=main]') || visible('[itemprop=articleBody],.entry-content,.post-content,#content') || visible('body');
  if (!root) return null;

  function image(img) {
    if (images.length >= 4 || (img.width && img.width < 32) || (img.height && img.height < 32)) return;
    const url = resolve(img.currentSrc || img.getAttribute('src') || img.getAttribute('data-src'));
    if (url?.protocol !== 'https:' || images.some(item => item.url === url.href)) return;
    const w = img.naturalWidth, h = img.naturalHeight;
    if ((w && w < 32) || (h && h < 32)) return;
    images.push({url: url.href, alt: compact(img.alt, 1024)});
  }

  // Walk visible subtrees only. Bound both sparse pages and very large individual text nodes.
  const chunks = [];
  let remaining = 65536, heading = '', author = '', titleNode, authorNode;
  const block = /^(ADDRESS|ARTICLE|BLOCKQUOTE|BR|DIV|FIGCAPTION|FIGURE|H[1-6]|HR|LI|MAIN|P|PRE|SECTION|TD|TH|TR)$/;
  function newline() {
    if (remaining && chunks.length && chunks.at(-1) !== '\n') {
      chunks.push('\n');
      remaining--;
    }
  }
  let node = root;
  for (let count = 0; count < 25000 && remaining; count++) {
    let descend = false;
    if (node.nodeType === Node.TEXT_NODE) {
      const text = node.substringData(0, remaining).replace(/\s+/g, ' ');
      chunks.push(text);
      remaining -= text.length;
      if (titleNode && heading.length < 1024) heading += text;
      if (authorNode && author.length < 512) author += text;
    } else if (node.nodeType === Node.ELEMENT_NODE && !skip(node)) {
      descend = true;
      if (block.test(node.tagName)) newline();
      if (!heading && node.tagName === 'H1') titleNode = node;
      if (!author && node.matches('[rel~=author],.byline,[itemprop=author]')) authorNode = node;
      if (node.tagName === 'IMG') image(node);
      if (node.tagName === 'A' && links.size < 16) {
        const link = resolve(node.getAttribute('href'));
        if (link && link.href !== page.href && link.href !== canonical?.href) links.add(link.href);
      }
    }
    if (descend && node.firstChild) {
      node = node.firstChild;
      continue;
    }
    while (node !== root) {
      if (node === titleNode) titleNode = null;
      if (node === authorNode) authorNode = null;
      if (block.test(node.nodeName)) newline();
      if (node.nextSibling) break;
      node = node.parentNode;
    }
    if (node === root) break;
    node = node.nextSibling;
  }
  const text = clean(chunks.join(''), 65536).replace(/ +/g, ' ').replace(/ ?\n[ \n]*/g, '\n');
  if (!text && !images.length) return null;
  return JSON.stringify({
    url: page.href,
    title: compact(readme ? `${repo[1]}/${repo[2]}` : meta('og:title') || document.title || heading, 1024),
    author: compact(readme ? repo[1] : meta('author') || meta('article:author') || author, 512),
    description: compact(meta('og:description') || meta('description'), 4096),
    canonical: canonical?.origin === page.origin ? canonical.href : undefined,
    text, links: [...links], images,
  });
})()
