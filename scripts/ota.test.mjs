import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash, generateKeyPairSync, verify, X509Certificate } from 'node:crypto';
import { once } from 'node:events';
import { mkdir, mkdtemp, readFile, readdir, rm, symlink, truncate, writeFile } from 'node:fs/promises';
import { request } from 'node:http';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { createUpdateServer, publishUpdate } from './ota.mjs';
import { buildRuntime } from './runtime.mjs';
import otaConfig from './ota-config.cjs';
import { checkUpdates } from '../src/ui/updateCheck.ts';

const runtimeVersion = 'android-1';
const accept = 'multipart/mixed,application/expo+json,application/json';
const expoHeaders = {
  accept,
  'expo-platform': 'android',
  'expo-protocol-version': '1',
  'expo-runtime-version': runtimeVersion,
  'expo-expect-signature': 'sig, keyid="main", alg="rsa-v1_5-sha256"',
};
const signingKey = generateKeyPairSync('rsa', { modulusLength: 2048 });
const pem = signingKey.privateKey.export({ type: 'pkcs8', format: 'pem' });
const bundlePath = '_expo/static/js/android/index-ad14b73d2a4c9143184d3bb52d20d718.hbc';
const tile = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
const tileKey = createHash('md5').update(tile).digest('hex');
const tilePath = `assets/${tileKey}`;
function hermesBundle(text, version = 96) {
  const header = Buffer.from('c61fbc03c103191f00000000', 'hex');
  header.writeUInt32LE(version, 8);
  return Buffer.concat([header, Buffer.from(text)]);
}

const initialBundle = hermesBundle('initial Hermes bundle');

async function writeTarget(root, apk, bundle) {
  const asset = 'assets/index.android.bundle';
  await mkdir(join(root, 'assets'), { recursive: true });
  await writeFile(join(root, asset), bundle);
  execFileSync('zip', ['-q', apk, asset], { cwd: root });
}

async function writeExport(exportDirectory, bundle, assets = [{ path: tilePath, ext: 'png' }]) {
  await mkdir(join(exportDirectory, dirname(bundlePath)), { recursive: true });
  await mkdir(join(exportDirectory, 'assets'), { recursive: true });
  await writeFile(join(exportDirectory, bundlePath), bundle);
  await writeFile(join(exportDirectory, tilePath), tile);
  await writeFile(join(exportDirectory, 'metadata.json'), JSON.stringify({
    version: 0,
    bundler: 'metro',
    fileMetadata: { android: { bundle: bundlePath, assets } },
  }));
}

async function fixture(t, nativeRuntime = runtimeVersion) {
  const root = await mkdtemp(join(tmpdir(), 'bookmarks-ota-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const exportDirectory = join(root, 'export');
  const publicationDirectory = join(root, 'publication');
  await writeExport(exportDirectory, initialBundle);
  const apkFile = join(root, 'target.apk');
  await writeTarget(root, apkFile, initialBundle);
  const aapt = join(root, 'aapt');
  await writeFile(aapt, `#!/bin/sh
[ "$1 $2 $3" = "dump --values resources" ] && [ -f "$4" ] || exit 1
echo ':string/expo_runtime_version: t=0x03'
echo "  (string8) \\"$TEST_RUNTIME\\""
`, { mode: 0o700 });
  const env = { ...process.env, AAPT: aapt, APK: apkFile, TEST_RUNTIME: nativeRuntime };
  // The actual listening port is ephemeral; the advertised URL is independent
  // of the request Host and never taken from it.
  const origin = 'http://bookmarks.test:8097';
  const config = { publicationDirectory, origin, runtimeVersion: nativeRuntime };
  const server = createUpdateServer(config);
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(() => new Promise((resolve, reject) => {
    server.close((error) => error ? reject(error) : resolve());
  }));
  const base = `http://127.0.0.1:${server.address().port}`;
  return {
    root, exportDirectory, publicationDirectory, origin, config, base, env,
    rawRequest: (path) => new Promise((resolve, reject) => {
      const outgoing = request(base, { path }, (response) => {
        response.once('end', () => resolve(response.statusCode));
        response.resume();
      });
      outgoing.once('error', reject).end();
    }),
    publish: (options) => publishUpdate({ ...config, exportDirectory, privateKey: pem, apkFile,
      env: { ...env, TEST_RUNTIME: options?.runtimeVersion ?? nativeRuntime }, ...options }),
    manifest: (headers) => fetch(`${base}/manifest`, {
      headers: { ...expoHeaders, 'expo-runtime-version': nativeRuntime, ...headers },
    }),
    asset: (url) => fetch(`${base}${new URL(url).pathname}`),
  };
}

function assertAsset(asset, origin, bytes, key, extension, contentType) {
  const hash = createHash('sha256').update(bytes).digest('base64url');
  assert.deepEqual(asset, {
    hash,
    key,
    contentType,
    ...(extension === 'bundle' ? {} : { fileExtension: `.${extension}` }),
    url: `${origin}/assets/${hash}.${extension}`,
  });
}

async function assertDownload(site, asset, expected) {
  const response = await site.asset(asset.url);
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('content-type'), asset.contentType);
  assert.match(response.headers.get('cache-control'), /\bimmutable\b/);
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), expected);
}

test('serves an Expo manifest signed over its exact bytes and assets by SHA-256', async (t) => {
  const site = await fixture(t);
  await site.publish();
  const response = await site.manifest({ 'x-forwarded-host': 'not-the-update-origin.test' });
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('expo-protocol-version'), '1');
  assert.equal(response.headers.get('expo-sfv-version'), '0');
  assert.equal(response.headers.get('content-type'), 'application/expo+json');
  assert.match(response.headers.get('cache-control'), /\bno-store\b/);
  const body = Buffer.from(await response.arrayBuffer());
  const signatureHeader = response.headers.get('expo-signature');
  const match = /^sig="([A-Za-z0-9+/=]+)", keyid="main", alg="rsa-v1_5-sha256"$/.exec(signatureHeader);
  assert.ok(match, 'Expo must receive a structured field string containing a base64 signature');
  const signature = Buffer.from(match[1], 'base64');
  assert.equal(verify('sha256', body, signingKey.publicKey, signature), true);
  const otherKey = generateKeyPairSync('rsa', { modulusLength: 2048 }).publicKey;
  assert.equal(verify('sha256', body, otherKey, signature), false);
  assert.equal(verify('sha256', Buffer.concat([body, Buffer.from('\n')]), signingKey.publicKey, signature), false);

  const manifest = JSON.parse(body);
  assert.match(manifest.id, /^[\da-f]{8}-[\da-f]{4}-4[\da-f]{3}-[89ab][\da-f]{3}-[\da-f]{12}$/);
  assert.equal(new Date(manifest.createdAt).toISOString(), manifest.createdAt);
  assert.equal(manifest.runtimeVersion, runtimeVersion);
  assertAsset(manifest.launchAsset, site.origin, initialBundle,
    createHash('md5').update(initialBundle).digest('hex'), 'bundle', 'application/javascript');
  assert.equal(manifest.assets.length, 1);
  assertAsset(manifest.assets[0], site.origin, tile, tileKey, 'png', 'image/png');
  await Promise.all([
    assertDownload(site, manifest.launchAsset, initialBundle),
    assertDownload(site, manifest.assets[0], tile),
  ]);
});

test('web assets and worker policy update independently, isolated by runtime on a live server', async t => {
  const site = await fixture(t, null);
  const files = await buildRuntime(site.exportDirectory);
  const path = join(site.exportDirectory, 'metadata.json');
  const metadata = JSON.parse(await readFile(path));
  const publish = async runtimeVersion => {
    await writeFile(path, JSON.stringify({...metadata, bookmarks: {runtimeVersion, files}}));
    return site.publish({runtimeVersion});
  };
  const manifest = async runtime => (await site.manifest({'expo-runtime-version': runtime})).json();
  const first = await publish('a');
  const page = Buffer.from('new reader stylesheet');
  await writeFile(join(site.exportDirectory, 'bookmarks/web/app.css'), page);
  const fresh = await publish('a');
  const keys = fresh.extra.bookmarks;
  assert.notEqual(first.extra.bookmarks['web/app.css'], keys['web/app.css']);
  for (const name of ['prompts.json', 'links.json', 'extraction.json', 'web/app.js', 'web/mono.ttf']) {
    const bytes = await readFile(join(site.exportDirectory, 'bookmarks', name));
    const key = createHash('sha256').update(bytes).digest('base64url');
    assert.equal(first.extra.bookmarks[name], key);
    assert.equal(keys[name], key);
    await assertDownload(site, fresh.assets.find(a => a.key === key), bytes);
  }
  await assertDownload(site, fresh.assets.find(a => a.key === keys['web/app.css']), page);
  await assert.rejects(site.publish({runtimeVersion: 'b'}), /different native runtime/);
  const next = await publish('b');
  assert.equal((await manifest('b')).id, next.id);
  assert.equal((await manifest('a')).id, fresh.id);
  assert.equal((await site.manifest({'expo-runtime-version': 'unknown'})).status, 204);

  // Publishing can happen much later than export. Validate the exact staged
  // policy and keep serving the previous signed manifest if it has changed.
  const linkPath = join(site.exportDirectory, 'bookmarks/links.json');
  const policy = JSON.parse(await readFile(linkPath));
  policy.renderers[0].origin = 'https://player.example:443';
  await writeFile(linkPath, JSON.stringify(policy));
  await assert.rejects(publish('a'), /origin/);
  assert.equal((await manifest('a')).id, fresh.id);
  assert.equal((await manifest('b')).id, next.id);
});

test('native compatibility excludes UI, web, policy and test changes but includes native code and bridge specs', async t => {
  const {root} = await fixture(t);
  const put = async (name, value) => {
    await mkdir(dirname(join(root, name)), {recursive: true});
    await writeFile(join(root, name), value);
  };
  for (const name of ['android/app/build.gradle', 'android/build.gradle', 'android/gradle.properties', 'android/settings.gradle']) await put(name, '');
  await put('package.json', '{"codegenConfig":{}}');
  await put('package-lock.json', '{"packages":{}}');
  const first = otaConfig.nativeRuntime(root);
  for (const name of ['src/ui/Reader.tsx', 'runtime/web/app.js', 'runtime/prompts.mts', 'android/app/src/test/Test.kt']) await put(name, 'edit');
  assert.equal(otaConfig.nativeRuntime(root), first);
  await put('android/app/src/main/java/Host.kt', 'class Host');
  const native = otaConfig.nativeRuntime(root);
  assert.notEqual(native, first);
  await put('src/specs/NativeBookmarks.ts', 'new function');
  assert.notEqual(otaConfig.nativeRuntime(root), native);
});

test('native runtime tracks resolved React Native, hermes-compiler and nested codegen versions', async t => {
  const { root } = await fixture(t);
  await mkdir(join(root, 'android/app'), { recursive: true });
  for (const name of ['app/build.gradle', 'build.gradle', 'gradle.properties', 'settings.gradle']) {
    await writeFile(join(root, 'android', name), '');
  }
  await writeFile(join(root, 'package.json'), '{"codegenConfig":{}}');
  const packages = Object.fromEntries([
    'react-native', 'hermes-compiler', '@react-native/codegen', '@react-native/gradle-plugin',
    'babel-preset-expo/node_modules/@react-native/codegen', 'babel-preset-expo/node_modules/@react-native/babel-plugin-codegen',
  ].map(name => [`node_modules/${name}`, {version: '1'}]));
  const lock = join(root, 'package-lock.json');
  await writeFile(lock, JSON.stringify({packages}));
  const first = otaConfig.nativeRuntime(root);
  for (const [path, dep] of Object.entries(packages)) {
    dep.version = '2';
    await writeFile(lock, JSON.stringify({packages}));
    assert.notEqual(otaConfig.nativeRuntime(root), first, path);
    dep.version = '1';
  }
  packages['node_modules/ui-only'] = {version: '2'};
  await writeFile(lock, JSON.stringify({packages}));
  assert.equal(otaConfig.nativeRuntime(root), first);
});

test('release export and publish reject compiler overrides even with a pinned runtime ID', async t => {
  const site = await fixture(t);
  for (const name of ['REACT_NATIVE_OVERRIDE_HERMES_DIR', 'HERMESC_PATH']) {
    const env = { ...site.env, [name]: site.root, BOOKMARKS_RUNTIME_VERSION: runtimeVersion,
      BOOKMARKS_UPDATE_PRIVATE_KEY: pem };
    for (const args of [['scripts/runtime.mjs', site.exportDirectory, '--expo'],
      ['scripts/ota.mjs', 'publish', site.exportDirectory, site.publicationDirectory]]) {
      assert.throws(() => execFileSync(process.execPath, args, { env, stdio: 'pipe' }), new RegExp(`Unset ${name}`));
    }
  }
  assert.equal((await site.manifest()).status, 204);
});

test('refuses incompatible or invalid Hermes bytecode before signing for USB and published APKs', async t => {
  const site = await fixture(t);
  const publish = () => site.publish({ apkFile: undefined });
  const first = await publish();
  await writeExport(site.exportDirectory, hermesBundle('other compiler', 97));
  await assert.rejects(publish(), /Hermes bytecode version differs/);
  await writeExport(site.exportDirectory, Buffer.from('not bytecode'));
  await assert.rejects(publish(), /Hermes bytecode header in export/);
  assert.equal((await (await site.manifest()).json()).id, first.id);

  // The actual published APK takes precedence over a compatible local build.
  const apk = join(site.root, 'published.apk');
  await writeTarget(site.root, apk, hermesBundle('embedded', 97));
  const sha256 = createHash('sha256').update(await readFile(apk)).digest('hex');
  await mkdir(join(site.publicationDirectory, 'apk'));
  await symlink(apk, join(site.publicationDirectory, 'apk', `${sha256}.apk`));
  await writeFile(join(site.publicationDirectory, 'apk.json'), JSON.stringify({ sha256 }));
  await writeExport(site.exportDirectory, initialBundle);
  await assert.rejects(publish(), /Hermes bytecode version differs/);
  assert.equal((await (await site.manifest()).json()).id, first.id);
  await writeExport(site.exportDirectory, hermesBundle('compatible', 97));
  assert.notEqual((await publish()).id, first.id);
});

test('APK offers survive Expo check and fetch failures without hiding a failed update check', async () => {
  const failure = new Error('untrusted Expo certificate');
  const release = { versionCode: 25, versionName: '1.0', sha256: 'a'.repeat(64), size: 1024 };
  for (const stage of ['check', 'fetch']) {
    const expo = {
      async checkForUpdateAsync() {
        if (stage === 'check') throw failure;
        return {isAvailable: true};
      },
      async fetchUpdateAsync() { throw failure; },
    };
    let downloading = false;
    assert.equal(await checkUpdates(expo, async () => release, () => { downloading = true; }), release);
    assert.equal(downloading, stage === 'fetch');
    for (const checkApk of [async () => null, async () => { throw new Error('offline'); }]) {
      await assert.rejects(checkUpdates(expo, checkApk, () => {}), error => error === failure);
    }
  }
  const expo = {
    async checkForUpdateAsync() { return {isAvailable: true}; },
    async fetchUpdateAsync() { return {isNew: true}; },
  };
  assert.equal(await checkUpdates(expo, async () => assert.fail('already updated'), () => {}), 'ready');
  expo.fetchUpdateAsync = async () => ({isNew: false});
  assert.equal(await checkUpdates(expo, async () => null, () => {}), null);
  await assert.rejects(checkUpdates(expo, async () => { throw new Error('invalid APK signature'); }, () => {}),
    /invalid APK signature/);
});

function wav(samples) {
  // Mono 8-bit PCM at 8 kHz, with an even number of samples (no RIFF padding).
  const header = Buffer.from('524946460000000057415645666d74201000000001000100401f0000401f0000010008006461746100000000', 'hex');
  header.writeUInt32LE(36 + samples.length, 4);
  header.writeUInt32LE(samples.length, 40);
  return Buffer.concat([header, Buffer.from(samples)]);
}

test('signed OTA releases can replace and add WAV assets without changing the Android runtime', async (t) => {
  const nativeRuntime = 'custom-release';
  const site = await fixture(t, nativeRuntime);
  const oldCue = { key: 'a'.repeat(32), bytes: wav([128, 160, 96, 128]) };
  const newCue = { key: 'b'.repeat(32), bytes: wav([128, 192, 64, 128]) };
  const extraCue = { key: 'c'.repeat(32), bytes: wav([128, 144, 112, 128]) };

  async function release(bundle, cues, previous) {
    const assets = cues.map(({ key }) => ({ path: `assets/${key}`, ext: 'wav' }));
    await writeExport(site.exportDirectory, bundle, assets);
    await Promise.all(cues.map(({ key, bytes }) => writeFile(join(site.exportDirectory, 'assets', key), bytes)));
    await site.publish();
    const response = await site.manifest(previous && { 'expo-current-update-id': previous.id });
    assert.equal(response.status, 200);
    const body = Buffer.from(await response.arrayBuffer());
    const signature = /^sig="([A-Za-z0-9+/=]+)", keyid="main", alg="rsa-v1_5-sha256"$/.exec(response.headers.get('expo-signature'));
    assert.ok(signature);
    assert.ok(verify('sha256', body, signingKey.publicKey, Buffer.from(signature[1], 'base64')));
    const manifest = JSON.parse(body);
    assert.equal(manifest.runtimeVersion, nativeRuntime);
    assert.equal(manifest.assets.length, cues.length);
    for (const { key, bytes } of cues) {
      const asset = manifest.assets.find((entry) => entry.key === key);
      assertAsset(asset, site.origin, bytes, key, 'wav', 'audio/wav');
      await assertDownload(site, asset, bytes);
    }
    return manifest;
  }

  const first = await release(initialBundle, [oldCue]);
  const second = await release(hermesBundle('Hermes bundle with updated cues'), [newCue, extraCue], first);
  assert.notEqual(second.id, first.id);
  await assertDownload(site, first.assets[0], oldCue.bytes);
  assert.equal(await site.rawRequest('/apk.json'), 204);
});

async function apkPublisher(site) {
  // Exercise the real CLI and publication directory with only the SDK command
  // boundary substituted. Both tools must inspect the same staged APK.
  const android = join(site.root, 'android');
  await mkdir(android);
  const identity = generateKeyPairSync('rsa', { modulusLength: 2048 });
  const key = join(android, 'key.der');
  await writeFile(key, identity.privateKey.export({ type: 'pkcs8', format: 'der' }), { mode: 0o600 });
  const cert = execFileSync('openssl', ['req', '-new', '-x509', '-keyform', 'DER', '-key', key, '-subj', '/CN=Test/']);
  await writeFile(join(android, 'certificate.pem'), cert);
  const fingerprint = new X509Certificate(cert).fingerprint256.replaceAll(':', '').toLowerCase();
  const tools = join(site.root, 'build-tools', '37.0.0');
  await mkdir(tools, { recursive: true });
  await writeFile(join(tools, 'apksigner'), `#!${process.execPath}
const [command, flag, apk] = process.argv.slice(2);
if (process.env.INTERRUPT_PUBLISHER) {
  // A second process must see the publisher's lock, even after flock itself exits.
  const attempt = require('node:child_process').spawnSync('flock',
    ['-n', '-E', '75', require('node:path').resolve(apk, '../../apk'), 'true']);
  if (attempt.status !== 75) process.exit(1);
  process.kill(process.ppid, 'SIGKILL');
  process.exit(0);
}
const [verified,,, signer] = require('node:fs').readFileSync(apk);
if (command !== 'verify' || flag !== '--print-certs' || verified !== 1) process.exit(1);
const prefix = signer === 0 ? 'V3.0 Signer:' : 'Signer #1';
console.log(prefix + ' certificate SHA-256 digest: ' + (signer === 1 ? '0'.repeat(64) : '${fingerprint}'));
if (signer === 2) console.log('V3.0 Signer: certificate SHA-256 digest: ' + '0'.repeat(64));
`, { mode: 0o700 });
  await writeFile(join(tools, 'aapt'), `#!${process.execPath}
const [command, type, apk] = process.argv.slice(2);
if (command !== 'dump' || type !== 'badging') process.exit(1);
const [, code, wrongPackage] = require('node:fs').readFileSync(apk);
const name = wrongPackage ? 'dev.hamstah.other' : 'dev.hamstah.bookmarks';
console.log("package: name='" + name + "' versionCode='" + code + "' versionName='1." + code + "' platformBuildVersionName='16'");
`, { mode: 0o700 });
  const source = join(site.root, 'app release.apk');
  const publish = (overrides = {}) => execFileSync(process.execPath, ['scripts/ota.mjs', 'publish-apk', source, site.publicationDirectory], {
    env: { ...process.env, ANDROID_HOME: site.root, AAPT: '', APKSIGNER: '', BOOKMARKS_UPDATE_ORIGIN: site.origin,
      BOOKMARKS_KEY_DIR: site.root, ...overrides },
    stdio: 'pipe',
  });
  return { source, publish, publicKey: identity.publicKey, metadata: () => fetch(`${site.base}/apk.json`) };
}

test('APK publication recovers after process death with leftover old and unique staging directories', async t => {
  const site = await fixture(t);
  const { source, publish, metadata } = await apkPublisher(site);
  await mkdir(join(site.publicationDirectory, '.publish-apk'), { recursive: true });
  await writeFile(source, Buffer.from([1, 42]));
  assert.throws(() => publish({ INTERRUPT_PUBLISHER: '1' }), { signal: 'SIGKILL' });
  assert.equal((await metadata()).status, 204);
  const leftover = (await readdir(site.publicationDirectory)).find(name => name.startsWith('.publish-apk-'));
  assert.ok(leftover);
  await writeFile(source, Buffer.from([1, 43]));
  publish();
  assert.equal((await (await metadata()).json()).versionCode, 43);
  assert.deepEqual(await readFile(join(site.publicationDirectory, leftover, 'release.apk')), Buffer.from([1, 42]));
});

test('rejects unsigned, foreign and out-of-bounds APKs without changing the last release', async (t) => {
  const site = await fixture(t);
  const { source, publish, metadata } = await apkPublisher(site);
  await writeFile(source, Buffer.from([1, 42]));
  publish();
  const release = await (await metadata()).json();
  for (const invalid of [[0, 43], [1, 43, 1], [1, 0], [1, 43, 0, 1], [1, 43, 0, 2]]) {
    const bytes = Buffer.from(invalid);
    await writeFile(source, bytes);
    assert.throws(publish, { status: 1 });
    assert.deepEqual(await (await metadata()).json(), release);
    const hash = createHash('sha256').update(bytes).digest('hex');
    assert.equal(await site.rawRequest(`/apk/${hash}.apk`), 404);
  }
  await truncate(source, 1024 ** 3 + 1);
  assert.throws(publish, /1 GiB/);
  assert.deepEqual(await (await metadata()).json(), release);
});

test('APK publication requires a higher code or identical bytes, including over legacy metadata', async t => {
  const site = await fixture(t);
  const { source, publish, metadata } = await apkPublisher(site);
  const original = Buffer.from([1, 24]);
  const legacy = { versionName: '1.24', versionCode: 24, size: original.length,
    sha256: createHash('sha256').update(original).digest('hex') };
  await mkdir(site.publicationDirectory);
  const current = join(site.publicationDirectory, 'apk.json');
  await writeFile(current, JSON.stringify(legacy));
  assert.equal((await metadata()).status, 204);
  for (const invalid of [[1, 23], [1, 24, 0]]) {
    await writeFile(source, Buffer.from(invalid));
    assert.throws(publish, /versionCode must increase/);
    assert.deepEqual(JSON.parse(await readFile(current)), legacy);
  }
  await writeFile(source, original);
  publish();
  publish();
  assert.deepEqual(await (await metadata()).json(), legacy);
  await writeFile(source, Buffer.from([1, 25, 0, 0]));
  publish();
  assert.equal((await (await metadata()).json()).versionCode, 25);
});

test('publishes verified APKs independently of Expo updates and keeps previous downloads intact', async (t) => {
  const site = await fixture(t);
  const { source, publish, metadata, publicKey } = await apkPublisher(site);
  const empty = await metadata();
  assert.equal(empty.status, 204);
  assert.match(empty.headers.get('cache-control'), /\bno-store\b/);

  const first = Buffer.alloc(256 * 1024);
  first.set([1, 42]);
  await writeFile(source, first);
  publish();
  const response = await metadata();
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('content-type'), 'application/json');
  assert.match(response.headers.get('cache-control'), /\bno-store\b/);
  const signature = Buffer.from(response.headers.get('bookmarks-apk-signature'), 'base64');
  const body = await response.text();
  const signed = Buffer.from(`Bookmarks APK metadata v1\0${body}`);
  assert.ok(verify('sha256', signed, publicKey, signature));
  assert.ok(!verify('sha256', signed, signingKey.publicKey, signature));
  assert.ok(!verify('sha256', Buffer.concat([signed, Buffer.from(' ')]), publicKey, signature));
  const release = JSON.parse(body);
  assert.deepEqual(release, {
    versionCode: 42, versionName: '1.42', sha256: createHash('sha256').update(first).digest('hex'), size: first.length,
  });
  assert.equal((await site.manifest()).status, 204);
  const update = await site.publish();
  assert.deepEqual(await (await metadata()).json(), release);

  const next = Buffer.from([1, 43]);
  await writeFile(source, next);
  publish();
  const current = await (await metadata()).json();
  assert.equal(current.versionCode, 43);
  assert.equal((await (await site.manifest()).json()).id, update.id);
  for (const [info, bytes] of [[release, first], [current, next]]) {
    const download = await fetch(`${site.base}/apk/${info.sha256}.apk`);
    assert.equal(download.status, 200);
    assert.equal(download.headers.get('content-type'), 'application/vnd.android.package-archive');
    assert.equal(download.headers.get('content-length'), String(bytes.length));
    assert.match(download.headers.get('cache-control'), /\bimmutable\b/);
    assert.deepEqual(Buffer.from(await download.arrayBuffer()), bytes);
  }
  const path = `/apk/${current.sha256}.apk`;
  const ghost = `${'a'.repeat(64)}.apk`;
  await symlink(source, join(site.publicationDirectory, 'apk', ghost));
  const paths = ['/apk.json?x', '/apk/', '/apk/../apk.json', `/apk/${ghost}`, `${path}?x`,
    path.toUpperCase(), `/apk/${current.sha256}`, `/apk/${current.sha256}.zip`];
  assert.deepEqual(await Promise.all(paths.map(site.rawRequest)), paths.map(() => 404));
  for (const route of ['/apk.json', path]) {
    const post = await fetch(`${site.base}${route}`, { method: 'POST' });
    assert.equal(post.status, 405);
    assert.equal(post.headers.get('allow'), 'GET');
  }
});

test('filters manifest requests by protocol, Android platform and native runtime', async (t) => {
  const site = await fixture(t);
  const empty = await site.manifest();
  assert.equal(empty.status, 204);
  assert.equal(empty.headers.get('content-type'), null);
  assert.equal(empty.headers.get('expo-protocol-version'), '1');
  const update = await site.publish();
  const [wrongRuntime, wrongPlatform, wrongProtocol, current, jsonOnly, unsupported] = await Promise.all([
    site.manifest({ 'expo-runtime-version': 'android-2' }),
    site.manifest({ 'expo-platform': 'ios' }),
    site.manifest({ 'expo-protocol-version': '0' }),
    site.manifest({ 'expo-current-update-id': update.id }),
    site.manifest({ accept: 'application/expo+json;q=0, application/json;q=0.5' }),
    site.manifest({ accept: 'text/html' }),
  ]);
  assert.equal(wrongRuntime.status, 204);
  assert.equal(wrongRuntime.headers.get('expo-signature'), null);
  assert.equal(await wrongRuntime.text(), '');
  assert.equal(wrongPlatform.status, 400);
  assert.equal(wrongProtocol.status, 406);
  assert.equal(current.status, 204);
  assert.equal(await current.text(), '');
  assert.equal(jsonOnly.headers.get('content-type'), 'application/json');
  assert.equal((await jsonOnly.json()).id, update.id);
  assert.equal(unsupported.status, 406);
});

test('keeps old assets available and does not replace the manifest with a failed publish', async (t) => {
  const site = await fixture(t);
  const first = await site.publish();
  const nextBundle = hermesBundle('next Hermes bundle');
  await writeExport(site.exportDirectory, nextBundle);
  const second = await site.publish();
  assert.notEqual(new URL(second.launchAsset.url).pathname, new URL(first.launchAsset.url).pathname);
  const current = await site.manifest({ 'expo-current-update-id': first.id });
  assert.equal((await current.json()).id, second.id);
  await Promise.all([
    assertDownload(site, first.launchAsset, initialBundle),
    assertDownload(site, second.launchAsset, nextBundle),
  ]);

  await writeFile(join(site.root, 'outside.txt'), 'not part of the export');
  await symlink(join(site.root, 'outside.txt'), join(site.exportDirectory, 'untrusted.txt'));
  await writeExport(site.exportDirectory, hermesBundle('unpublished'), [{ path: 'untrusted.txt', ext: 'txt' }]);
  await assert.rejects(site.publish(), /outside the export directory/);
  assert.equal((await (await site.manifest()).json()).id, second.id);
});

test('routes only the literal manifest path and existing content-addressed asset files', async (t) => {
  const site = await fixture(t);
  const update = await site.publish();
  const assetPath = new URL(update.launchAsset.url).pathname;
  const rawManifestName = createHash('sha256').update(runtimeVersion).digest('hex') + '.json';
  const ghostName = `${'a'.repeat(43)}.txt`;
  await symlink(join(site.publicationDirectory, rawManifestName), join(site.publicationDirectory, 'assets', ghostName));
  const paths = [
    '/', '/manifest?runtime=android-1', '/manifest/', '/%6danifest', `/${rawManifestName}`,
    `/assets/../${rawManifestName}`, `/assets/%2e%2e/${rawManifestName}`, `/assets/${ghostName}`,
    `${assetPath}?filename=untrusted`, `http://bookmarks.test:8097${assetPath}`,
  ];
  assert.deepEqual(await Promise.all(paths.map(site.rawRequest)), paths.map(() => 404));
  const post = await fetch(`${site.base}/manifest`, { method: 'POST', headers: expoHeaders });
  assert.equal(post.status, 405);
  assert.equal(post.headers.get('allow'), 'GET');
});
