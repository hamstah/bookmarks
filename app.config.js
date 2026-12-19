const {existsSync} = require('node:fs');
const {homedir} = require('node:os');
const {join, relative, resolve} = require('node:path');
const {nativeRuntime, parseOrigin} = require('./scripts/ota-config.cjs');

module.exports = () => {
  const origin = parseOrigin(process.env.BOOKMARKS_UPDATE_ORIGIN || undefined);
  if (!/^[a-z0-9.-]+$/.test(origin.hostname)) throw new Error('Use a LAN IPv4 or DNS hostname');
  const certificate = resolve(process.env.BOOKMARKS_UPDATE_CERT || join(homedir(), 'bookmarks-keys/cert/certificate.pem'));
  if (process.env.BOOKMARKS_UPDATE_CERT && !existsSync(certificate)) throw new Error('Missing OTA signing certificate');
  return {
    name: 'Bookmarks', slug: 'bookmarks', version: require('./package.json').version,
    platforms: ['android'],
    runtimeVersion: process.env.BOOKMARKS_RUNTIME_VERSION || nativeRuntime(),
    android: {package: 'dev.hamstah.bookmarks', versionCode: Number(process.env.BOOKMARKS_VERSION_CODE || 29)},
    updates: {
      enabled: existsSync(certificate),
      url: new URL('/manifest', origin).href,
      checkAutomatically: 'NEVER',
      ...(existsSync(certificate) && {
        codeSigningCertificate: relative(__dirname, certificate),
        codeSigningMetadata: {keyid: 'main', alg: 'rsa-v1_5-sha256'},
      }),
      enableBsdiffPatchSupport: false,
    },
  };
};
