import {access, pairPhone, phoneOrigin, savedPhone} from './phone.js';

const input = /** @type {HTMLInputElement} */ (document.querySelector('#address'));
const code = /** @type {HTMLInputElement} */ (document.querySelector('#code'));
const verify = /** @type {HTMLButtonElement} */ (document.querySelector('#verify'));
const pair = /** @type {HTMLButtonElement} */ (document.querySelector('#pair'));
const status = document.querySelector('#status');
const back = /** @type {HTMLButtonElement} */ (document.querySelector('#back'));

function busy(value) {
  back.disabled = verify.disabled = pair.disabled = input.disabled = code.disabled = value;
}

async function showPairing() {
  const phone = await savedPhone();
  const label = /** @type {HTMLElement} */ (document.querySelector('#pairing'));
  label.textContent = phone.token ? `Paired with ${phone.origin}` : 'Not paired';
  label.title = label.textContent;
  return phone.setupOrigin;
}

back.onclick = () => location.replace('popup.html');
input.value = new URL(await showPairing()).hostname;
chrome.storage.local.onChanged.addListener(changes => {
  if (changes.token && !changes.token.newValue) status.textContent = '';
  showPairing();
});
busy(false);
input.oninput = () => { code.value = status.textContent = ''; };
verify.onclick = () => connect(false);
document.querySelector('form').onsubmit = event => {
  event.preventDefault();
  connect(true);
};

async function connect(pairing) {
  status.textContent = '';
  const value = input.value.trim();
  // Only expand shorthand in Settings. Stored origins stay strict.
  const host = value.includes('.') ? value : `${value}.local`;
  const origin = phoneOrigin(value) || phoneOrigin(`https://${host}:8443`);
  status.className = 'error';
  if (!origin) {
    status.textContent = 'Use a hostname like pixel or pixel.local, a private IPv4 address, or the full HTTPS address.';
    input.focus();
    return;
  }
  busy(true);
  try {
    status.className = '';
    status.textContent = pairing ? 'Pairing…' : 'Opening phone…';
    if (pairing) {
      if (!await chrome.permissions.contains(access(origin))) throw new Error('Choose Verify phone before pairing this address.');
      await pairPhone(origin, code.value);
    } else {
      const result = await chrome.runtime.sendMessage(origin);
      if (result.error) throw new Error(result.error);
    }
    window.close();
  } catch (error) {
    status.className = 'error';
    status.textContent = error.message;
  } finally {
    busy(false);
    if (pairing) code.value = '';
  }
}
