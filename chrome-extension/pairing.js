import {access, openPhone, phoneOrigin} from './phone.js';

// Chrome dismisses the toolbar popup when it prompts for site access. Only
// handle that prompt and opening the certificate page here: service-worker
// fetches don't inherit the browser's self-signed certificate exception.
chrome.runtime.onMessage.addListener((origin, sender, reply) => {
  if (sender.url !== chrome.runtime.getURL('setup.html')) return;
  verify(origin).then(() => reply({}), error => reply({error: error.message}));
  return true;
});

async function verify(origin) {
  if (typeof origin !== 'string' || phoneOrigin(origin) !== origin) throw new Error('Invalid phone address.');
  if (!await chrome.permissions.request(access(origin))) throw new Error('Allow access to this phone address to send bookmarks.');

  // Verification may be for a different phone. Never move an existing token.
  await chrome.storage.local.set({setupOrigin: origin});
  await openPhone(origin);
}
