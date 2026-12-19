// Restrict storage before reading credentials or injecting capture.js.
const storageReady = chrome.storage.local.setAccessLevel({accessLevel: 'TRUSTED_CONTEXTS'});

const defaultOrigin = 'https://bookmarks-phone.local:8443';
const validToken = token => typeof token === 'string' && /^[A-Za-z0-9_-]{43}$/.test(token);

// Match WebAccess.webHostname or a literal RFC 1918 address. Reject URL parser
// shortcuts (userinfo, non-decimal IPs, encoded dots, extra slashes, etc.).
/** @param {string} input */
export function phoneOrigin(input) {
  const match = /^https:\/\/([a-z0-9.-]+):8443\/?$/i.exec(input.trim());
  if (!match) return;
  const host = match[1].toLowerCase();
  const local = /^(?=[^.]*[a-z])[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.local$/.test(host);
  const ip = host.split('.');
  const privateIP = ip.length === 4 && ip.every(n => /^(0|[1-9]\d?\d?)$/.test(n) && Number(n) <= 255) &&
    (ip[0] === '10' || (ip[0] === '192' && ip[1] === '168') || (ip[0] === '172' && Number(ip[1]) >= 16 && Number(ip[1]) <= 31));
  if (local || privateIP) return `https://${host}:8443`;
}

// Chrome host permissions don't constrain ports. Only use the validated origin
// (including :8443) from the same storage snapshot as the token for requests.
/** @param {string} origin */
export const access = origin => ({origins: [`https://${new URL(origin).hostname}/*`]});

export async function savedPhone() {
  await storageReady;
  const {origin, token, setupOrigin} = await chrome.storage.local.get(['origin', 'token', 'setupOrigin']);
  const address = typeof origin === 'string' && phoneOrigin(origin);
  const selected = (typeof setupOrigin === 'string' && phoneOrigin(setupOrigin)) || address || defaultOrigin;
  if (!address || !validToken(token)) return {origin: selected, setupOrigin: selected};
  return {origin: address, token, setupOrigin: selected};
}

/** @param {{origin: string, token?: string}} phone */
export async function currentPhone(phone) {
  if (!phone.token) return false;
  const [selected, granted] = await Promise.all([savedPhone(), chrome.permissions.contains(access(phone.origin))]);
  return granted && selected.origin === phone.origin && selected.token === phone.token;
}

/** @param {string} origin */
export function openPhone(origin) {
  return chrome.tabs.create({url: `${origin}/`});
}

/**
 * @param {string} origin
 * @param {string} code
 */
export async function pairPhone(origin, code) {
  // Serialize with 401 handling in other extension windows. Never overwrite a
  // working pairing with an unverified address or a failed code exchange.
  return navigator.locks.request('pairing', async () => {
    const {token} = await phoneRequest({origin}, 'pair', {code});
    await storageReady;
    await chrome.storage.local.set({origin, token, setupOrigin: origin});

    // Also drop grants for addresses tried with Verify phone but never paired.
    const {origins} = await chrome.permissions.getAll();
    const [keep] = access(origin).origins;
    const unused = origins.filter(pattern => pattern !== keep && pattern.startsWith('https://'));
    if (unused.length) await chrome.permissions.remove({origins: unused});
  });
}

/**
 * @param {{origin: string, token?: string}} phone
 * @param {'pair' | 'save' | 'begin' | 'image' | 'rendered'} operation
 * @param {object} body
 * @param {string} [capture]
 */
export async function phoneRequest({origin, token}, operation, body, capture) {
  const pairing = operation === 'pair';
  const headers = {'Content-Type': body instanceof Blob ? 'application/octet-stream' : 'application/json', 'X-Bookmarks': '1'};
  if (capture) headers['X-Capture'] = capture;
  if (!pairing) headers.Authorization = `Bearer ${token}`;
  let response;
  try {
    response = await fetch(`${origin}/clip/${operation}`, {
      method: 'POST', credentials: 'omit', cache: 'no-store', redirect: 'error',
      headers, body: body instanceof Blob ? body : JSON.stringify(body),
      signal: AbortSignal.timeout(operation === 'image' || operation === 'rendered' ? 600000 : operation === 'save' ? 60000 : 10000),
    });
  } catch {
    throw new Error('No reply. Check Wi-Fi and Web access. Use Settings → Verify phone to check the address and certificate.');
  }

  if (response.status === 401 && !pairing) {
    await navigator.locks.request('pairing', async () => {
      const current = await savedPhone();
      if (current.origin === origin && current.token === token) await chrome.storage.local.remove('token');
    });
    throw new Error('Pairing expired or revoked. Pair again in Settings.');
  }
  if (response.status === 404 || response.status === 405) throw new Error('Pairing requires Bookmarks 0.11.0 or later. Update the phone app in Settings.');
  if (response.status === 403) throw new Error('Access denied. Check the phone address and update Bookmarks on your phone.');
  if (operation === 'image' && (response.status === 400 || response.status === 413)) return null;
  if (response.status === 413) throw new Error('Content is too large. Send just the link instead.');
  const result = response.headers.get('content-type')?.startsWith('application/json')
    ? await response.json().catch(() => null) : null;
  if (!response.ok && typeof result?.error === 'string' && result.error) throw new Error(result.error);
  if (response.ok && (pairing ? validToken(result?.token) :
      typeof result === 'string' && /^[a-f0-9]{64}$/.test(result))) return result;
  throw new Error('Unexpected reply. Check the phone address and update Bookmarks on your phone.');
}

