import { execFile, execFileSync, spawn } from 'node:child_process';
import { createHash, createPrivateKey, randomUUID, sign, X509Certificate } from 'node:crypto';
import { once } from 'node:events';
import { constants, createWriteStream } from 'node:fs';
import { link, mkdir, mkdtemp, open, readFile, realpath, rename, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { createServer as createTlsServer } from 'node:https';
import { homedir } from 'node:os';
import { basename, dirname, isAbsolute, join, relative, resolve, sep } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import otaConfig from './ota-config.cjs';
import { validateRuntimeFiles, validateRuntimePolicy } from './runtime.mjs';

const exec = promisify(execFile);
const defaultPublicationDirectory = '.ota/publication';
const assetRoute = /^\/assets\/([\w-]{43}\.([a-z0-9]{1,16}))$/;
const apkRoute = /^\/apk\/([a-f0-9]{64}\.apk)$/;
// Match the Android client's download and metadata limits.
const maxManifestSize = 1024 * 1024;
const maxApkSize = 1024 ** 3;
const maxApkMetadataSize = 16 * 1024;
const mimeTypes = new Map(Object.entries({
  aac: 'audio/aac', avif: 'image/avif', bundle: 'application/javascript',
  css: 'text/css', gif: 'image/gif', glb: 'model/gltf-binary', gltf: 'model/gltf+json',
  hbc: 'application/javascript', html: 'text/html', jpeg: 'image/jpeg', jpg: 'image/jpeg',
  js: 'application/javascript', json: 'application/json', m4a: 'audio/mp4', mp3: 'audio/mpeg',
  mp4: 'video/mp4', ogg: 'audio/ogg', otf: 'font/otf', png: 'image/png',
  svg: 'image/svg+xml', ttf: 'font/ttf', wav: 'audio/wav', webm: 'video/webm',
  webp: 'image/webp', woff: 'font/woff', woff2: 'font/woff2',
}));
const manifestHeaders = {
  'cache-control': 'private, no-store',
  'expo-protocol-version': '1',
  'expo-sfv-version': '0',
};

const { assertReleaseCompiler, nativeRuntime, parseOrigin } = otaConfig;

function digest(algorithm, value, encoding) {
  return createHash(algorithm).update(value).digest(encoding);
}

function publicationPaths(directory, runtimeVersion) {
  if (typeof runtimeVersion !== 'string' || !runtimeVersion || runtimeVersion.trim() !== runtimeVersion ||
    /[^\x20-\x7e]|,/.test(runtimeVersion)) {
    throw new Error('BOOKMARKS_RUNTIME_VERSION must be set to the APK’s native runtime version.');
  }
  return {
    assets: join(directory, 'assets'),
    manifest: join(directory, `${digest('sha256', runtimeVersion, 'hex')}.json`),
  };
}

function contentType(extension) {
  return mimeTypes.get(extension) ?? 'application/octet-stream';
}

async function openRegularFile(path) {
  const file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const info = await file.stat();
    if (!info.isFile()) {
      throw Object.assign(new Error('Expected a regular file.'), { code: 'ENOENT' });
    }
    return { file, size: info.size };
  } catch (error) {
    await file.close();
    throw error;
  }
}

async function readRegularFile(path) {
  const { file } = await openRegularFile(path);
  try {
    return await file.readFile();
  } finally {
    await file.close();
  }
}

async function readExportFile(root, path) {
  if (typeof path !== 'string' || !path || isAbsolute(path)) {
    throw new Error('Expected a relative file path in Expo export metadata.');
  }
  const candidate = await realpath(resolve(root, path));
  const fromRoot = relative(root, candidate);
  if (!fromRoot || fromRoot === '..' || fromRoot.startsWith(`..${sep}`) || isAbsolute(fromRoot)) {
    throw new Error('Expo export metadata points outside the export directory.');
  }
  return readRegularFile(candidate);
}

export async function publishUpdate({
  exportDirectory, publicationDirectory = defaultPublicationDirectory, origin, runtimeVersion, privateKey, requireResources = false,
  apkFile, env = process.env,
}) {
  assertReleaseCompiler(env);
  const updateOrigin = parseOrigin(origin).origin;
  const paths = publicationPaths(publicationDirectory, runtimeVersion);
  const key = createPrivateKey(privateKey);
  if (key.asymmetricKeyType !== 'rsa') {
    throw new Error('BOOKMARKS_UPDATE_PRIVATE_KEY must be an RSA PEM private key for rsa-v1_5-sha256.');
  }
  const root = await realpath(exportDirectory);
  const metadata = JSON.parse(await readExportFile(root, 'metadata.json'));
  const android = metadata.fileMetadata?.android;
  const resources = metadata.bookmarks;
  if (requireResources && !resources?.files?.length) throw new Error('Missing runtime assets. Run make ota-export first.');
  if (resources && resources.runtimeVersion !== runtimeVersion) {
    throw new Error('Export targets a different native runtime. Export again before publishing.');
  }
  if (resources) validateRuntimeFiles(resources.files);
  if (metadata.version !== 0 || metadata.bundler !== 'metro' ||
    typeof android?.bundle !== 'string' || !Array.isArray(android.assets)) {
    throw new Error('Expected Android Metro export metadata from expo export --platform android.');
  }

  const target = apkFile ?? await targetApk(publicationDirectory, env);
  const bytecode = await checkApkRuntime(target, runtimeVersion, env);
  await mkdir(paths.assets, { recursive: true });
  const staging = await mkdtemp(join(publicationDirectory, '.publish-'));
  const files = new Set();
  try {
    async function stageAsset(path, extension, launch = false) {
      if (typeof extension !== 'string' || !/^[a-z0-9]{1,16}$/i.test(extension)) {
        throw new Error('Invalid asset extension in Expo export metadata.');
      }
      const bytes = await readExportFile(root, path);
      if (launch && hermesVersion(bytes, 'export') !== bytecode) {
        throw new Error('Exported Hermes bytecode version differs from the target APK. Run make ota-native.');
      }
      const metroPath = path.replaceAll('\\', '/');
      if (metroPath.startsWith('bookmarks/')) validateRuntimePolicy(metroPath.slice('bookmarks/'.length), bytes);
      const hash = digest('sha256', bytes, 'base64url');
      const ext = extension.toLowerCase();
      const name = `${hash}.${ext}`;
      if (!files.has(name)) {
        await writeFile(join(staging, name), bytes, { flag: 'wx' });
        files.add(name);
      }
      // Metro's native asset paths carry the keys used by the app. Launch and
      // other artifacts use Expo's MD5-of-file key, independent of integrity.
      // Keep worker files distinct from Android resource IDs, including fonts
      // that Metro also embeds. Expo can reuse unchanged files across releases.
      const assetKey = metroPath.startsWith('bookmarks/') ? hash :
        !launch && /^assets\/[a-f0-9]{32}$/.test(metroPath) ? basename(metroPath) : digest('md5', bytes, 'hex');
      return {
        hash,
        key: assetKey,
        contentType: contentType(ext),
        ...(!launch && { fileExtension: `.${ext}` }),
        url: `${updateOrigin}/assets/${name}`,
      };
    }

    const launchAsset = await stageAsset(android.bundle, 'bundle', true);
    const assets = [];
    for (const { path, ext } of android.assets) {
      assets.push(await stageAsset(path, ext));
    }
    const extra = {};
    if (resources) {
      const keys = {};
      for (const name of resources.files) {
        if (!/^(web\/)?[\w-]+\.[a-z0-9]+$/.test(name)) throw new Error('Invalid runtime asset name.');
        const asset = await stageAsset(`bookmarks/${name}`, name.split('.').at(-1));
        keys[name] = asset.key;
        assets.push(asset);
      }
      extra.bookmarks = keys;
    }
    const manifest = {
      id: randomUUID(),
      createdAt: new Date().toISOString(),
      runtimeVersion,
      launchAsset,
      assets,
      metadata: {},
      extra,
    };
    const body = JSON.stringify(manifest);
    if (Buffer.byteLength(body) > maxManifestSize) throw new Error('Expo manifest exceeds 1 MiB.');
    const signature = sign('sha256', Buffer.from(body), key).toString('base64');
    const stagedManifest = join(staging, 'manifest.json');
    await writeFile(stagedManifest, JSON.stringify({ origin: updateOrigin, id: manifest.id, body, signature }));

    // Never replace an asset: a previous manifest may still be in use. The
    // manifest and its signature become visible together, after every asset.
    for (const name of files) {
      try {
        await link(join(staging, name), join(paths.assets, name));
      } catch (error) {
        if (error.code !== 'EEXIST') throw error;
      }
    }
    await rename(stagedManifest, paths.manifest);
    return manifest;
  } finally {
    await rm(staging, { recursive: true, force: true });
  }
}

async function inspectApk(path, env, certificate) {
  const aapt = env.AAPT || (env.ANDROID_HOME ? join(env.ANDROID_HOME, 'build-tools', '37.0.0', 'aapt') : 'aapt');
  const apksigner = env.APKSIGNER || join(dirname(aapt), 'apksigner');
  const options = { env: { ...env, BOOKMARKS_UPDATE_PRIVATE_KEY: undefined } };
  const verification = await exec(apksigner, ['verify', '--print-certs', path], options);
  // Build Tools 37 uses "V3.0 Signer:" rather than "Signer #1". Count
  // every certificate digest first so an unfamiliar extra signer fails closed.
  const digests = verification.stdout.split(/\r?\n/).filter(line => line.includes('certificate SHA-256 digest:'));
  const signer = /^(?:Signer #\d+|V\d+(?:\.\d+)? Signer:) certificate SHA-256 digest: ([\da-f]{64})$/i.exec(digests[0]);
  if (digests.length !== 1 || signer?.[1].toUpperCase() !== certificate.fingerprint256.replaceAll(':', '')) {
    throw new Error('The APK must be signed only by the configured Android release certificate.');
  }
  const { stdout } = await exec(aapt, ['dump', 'badging', path], options);
  const pkg = /^package: name='([^']+)' versionCode='(\d+)' versionName='([^'\r\n]+)'(?: |$)/m.exec(stdout);
  if (!pkg || pkg[1] !== 'dev.hamstah.bookmarks' || !pkg[3].trim()) {
    throw new Error('Expected an Android APK for dev.hamstah.bookmarks with a version code and name.');
  }
  const versionCode = Number(pkg[2]);
  if (versionCode < 1 || versionCode > 2147483647) throw new Error('Invalid APK version code.');
  return { versionCode, versionName: pkg[3] };
}

export async function publishApk({ apkFile, publicationDirectory = defaultPublicationDirectory, env = process.env }) {
  assertReleaseCompiler(env);
  const directory = join(publicationDirectory, 'apk');
  const current = join(publicationDirectory, 'apk.json');
  const identity = join(env.BOOKMARKS_KEY_DIR || join(homedir(), 'bookmarks-keys'), 'android');
  const certificate = new X509Certificate(await readFile(join(identity, 'certificate.pem')));
  await mkdir(directory, { recursive: true });
  // flock locks the shared open file description, so the parent owns the
  // lock until close (including process death), not until staging is removed.
  const lock = await open(directory, 'r');
  let staging;
  try {
    try {
      execFileSync('flock', ['-n', '-E', '75', '3'], { stdio: ['ignore', 'ignore', 'pipe', lock.fd] });
    } catch (error) {
      if (error.status === 75) throw new Error('An APK publication is already in progress.');
      throw error;
    }
    staging = await mkdtemp(join(resolve(publicationDirectory), '.publish-apk-'));
    // Hash, verify and publish the same bytes even if Gradle replaces its output.
    const stagedApk = join(staging, 'release.apk');
    const hash = createHash('sha256');
    const { file, size } = await openRegularFile(apkFile);
    if (!size || size > maxApkSize) {
      await file.close();
      throw new Error('Expected a nonempty APK no larger than 1 GiB.');
    }
    const source = file.createReadStream({ end: size - 1 });
    await pipeline(source, async function* (chunks) {
      for await (const chunk of chunks) {
        hash.update(chunk);
        yield chunk;
      }
    }, createWriteStream(stagedApk, { flags: 'wx' }));
    if (source.bytesRead !== size) throw new Error('APK was truncated during publication.');
    const version = await inspectApk(stagedApk, env, certificate);
    const release = { ...version, sha256: hash.digest('hex'), size };
    try {
      const previous = JSON.parse(await readRegularFile(current));
      if (!Number.isInteger(previous.versionCode) || release.versionCode < previous.versionCode ||
        (release.versionCode === previous.versionCode && release.sha256 !== previous.sha256)) {
        throw new Error('APK versionCode must increase unless republishing the identical APK.');
      }
    } catch (error) {
      if (error.code !== 'ENOENT') throw error;
    }
    const metadata = join(staging, 'apk.json');
    const body = JSON.stringify(release);
    if (Buffer.byteLength(body) > maxApkMetadataSize) throw new Error('APK metadata exceeds 16 KiB.');
    // Use the installed app's identity, independent of Expo certificate rotation.
    // Keep the four-field JSON exact for older clients and servers.
    const key = createPrivateKey({ key: await readFile(join(identity, 'key.der')), format: 'der', type: 'pkcs8' });
    if (key.asymmetricKeyType !== 'rsa' || !certificate.checkPrivateKey(key)) {
      throw new Error('Expected the Android release certificate’s RSA private key.');
    }
    const signature = sign('sha256', Buffer.from(`Bookmarks APK metadata v1\0${body}`), key);
    const proof = join(staging, 'apk.sig');
    await writeFile(proof, signature);
    await writeFile(metadata, body);
    // Readers can still finish downloading the previous release after promotion.
    await rename(stagedApk, join(directory, `${release.sha256}.apk`));
    await rename(proof, join(directory, `${digest('sha256', body, 'hex')}.sig`));
    await rename(metadata, current);
    return release;
  } finally {
    await lock.close();
    if (staging) await rm(staging, { recursive: true, force: true });
  }
}

function acceptedQuality(accept, type) {
  const family = `${type.split('/')[0]}/*`;
  let bestSpecificity = -1;
  let quality = 0;
  for (const range of accept.split(',')) {
    const [media, ...parameters] = range.trim().toLowerCase().split(';').map((part) => part.trim());
    const specificity = media === type ? 2 : media === family ? 1 : media === '*/*' ? 0 : -1;
    if (specificity <= bestSpecificity) continue;
    const q = parameters.find((part) => part.startsWith('q='));
    quality = q === undefined ? 1 : Number(q.slice(2));
    if (!(quality >= 0 && quality <= 1)) quality = 0;
    bestSpecificity = specificity;
  }
  return quality;
}

function noUpdate(accept, response) {
  // v1 permits an empty multipart response to be returned as 204, without a
  // Content-Type. JSON-only clients cannot negotiate a no-update response.
  response.writeHead(acceptedQuality(accept, 'multipart/mixed') > 0 ? 204 : 406, manifestHeaders).end();
}

async function serveManifest(request, response, directory, origin, runtimeVersion) {
  const headers = request.headers;
  if (headers['expo-protocol-version'] !== '1') {
    response.writeHead(406, manifestHeaders).end();
    return;
  }
  if (headers['expo-platform'] !== 'android' || !headers['expo-runtime-version']) {
    response.writeHead(400, manifestHeaders).end();
    return;
  }
  const accept = headers.accept ?? '*/*';
  const requested = headers['expo-runtime-version'];
  if ((runtimeVersion && requested !== runtimeVersion) || /[^\x20-\x7e]|,/.test(requested)) {
    noUpdate(accept, response);
    return;
  }
  let release;
  try {
    release = JSON.parse(await readRegularFile(publicationPaths(directory, requested).manifest));
  } catch (error) {
    if (error.code !== 'ENOENT') throw error;
  }
  if (!release || release.origin !== origin || headers['expo-current-update-id'] === release.id) {
    noUpdate(accept, response);
    return;
  }
  const expoJson = acceptedQuality(accept, 'application/expo+json');
  const json = acceptedQuality(accept, 'application/json');
  if (!expoJson && !json) {
    response.writeHead(406, manifestHeaders).end();
    return;
  }
  response.writeHead(200, {
    ...manifestHeaders,
    'content-type': expoJson >= json ? 'application/expo+json' : 'application/json',
    'content-length': Buffer.byteLength(release.body),
    'expo-signature': `sig="${release.signature}", keyid="main", alg="rsa-v1_5-sha256"`,
  }).end(release.body);
}

async function serveApkMetadata(response, path) {
  response.setHeader('cache-control', 'private, no-store');
  let body, signature;
  try {
    body = await readRegularFile(path);
    signature = await readRegularFile(join(dirname(path), 'apk', `${digest('sha256', body, 'hex')}.sig`));
  } catch (error) {
    if (error.code !== 'ENOENT') throw error;
    // Unpublished or still on the legacy unsigned format. Never offer either.
    response.writeHead(204).end();
    return;
  }
  response.writeHead(200, {
    'content-type': 'application/json',
    'bookmarks-apk-signature': signature.toString('base64'),
  }).end(body);
}

async function serveAsset(response, path, type) {
  let asset;
  try {
    asset = await openRegularFile(path);
  } catch (error) {
    if (!['ENOENT', 'ELOOP', 'ENOTDIR'].includes(error.code)) throw error;
    response.writeHead(404, { 'cache-control': 'no-store' }).end();
    return;
  }
  response.writeHead(200, {
    'cache-control': 'public, max-age=31536000, immutable',
    'content-length': asset.size,
    'content-type': type,
    'x-content-type-options': 'nosniff',
  });
  await pipeline(asset.file.createReadStream(), response);
}

export function createUpdateServer({
  publicationDirectory = defaultPublicationDirectory, origin, runtimeVersion, tls,
}) {
  const updateOrigin = parseOrigin(origin);
  async function handle(request, response) {
    const isManifest = request.url === '/manifest';
    const isApkMetadata = request.url === '/apk.json';
    const asset = assetRoute.exec(request.url);
    const apk = apkRoute.exec(request.url);
    if (!isManifest && !asset && !isApkMetadata && !apk) {
      response.writeHead(404).end();
    } else if (request.method !== 'GET') {
      response.writeHead(405, { allow: 'GET' }).end();
    } else if (isManifest) {
      await serveManifest(request, response, publicationDirectory, updateOrigin.origin, runtimeVersion);
    } else if (isApkMetadata) {
      await serveApkMetadata(response, join(publicationDirectory, 'apk.json'));
    } else if (apk) {
      await serveAsset(response, join(publicationDirectory, 'apk', apk[1]), 'application/vnd.android.package-archive');
    } else {
      await serveAsset(response, join(publicationDirectory, 'assets', asset[1]), contentType(asset[2]));
    }
  }
  function respond(request, response) {
    handle(request, response).catch(() => {
      if (response.headersSent) response.destroy();
      else response.writeHead(500, { 'cache-control': 'no-store' }).end();
    });
  }
  if (updateOrigin.protocol === 'https:') {
    if (!tls?.key || !tls.cert) throw new Error('HTTPS serving needs BOOKMARKS_UPDATE_TLS_CERT and BOOKMARKS_UPDATE_TLS_KEY.');
    return createTlsServer(tls, respond);
  }
  return createServer(respond);
}

function hermesVersion(bytes, source) {
  // BytecodeFileHeader starts with the 64-bit Hermes magic and a uint32 version.
  if (bytes.length < 12 || bytes.readBigUInt64LE() !== 0x1f1903c103bc1fc6n || !bytes.readUInt32LE(8)) {
    throw new Error(`Missing or invalid Hermes bytecode header in ${source}.`);
  }
  return bytes.readUInt32LE(8);
}

async function targetApk(directory, env) {
  let apk;
  try {
    apk = JSON.parse(await readRegularFile(join(directory, 'apk.json')));
  } catch (error) {
    // For a USB install use the signed output of make ota-apk.
    if (error.code === 'ENOENT') return env.APK || '.ota/bookmarks-release.apk';
    throw error;
  }
  if (!/^[a-f0-9]{64}$/.test(apk.sha256)) throw new Error('Invalid APK digest.');
  return join(directory, 'apk', `${apk.sha256}.apk`);
}

async function checkApkRuntime(apk, expected, env) {
  const aapt = env.AAPT || (env.ANDROID_HOME ? join(env.ANDROID_HOME, 'build-tools', '37.0.0', 'aapt') : 'aapt');
  const options = { env: { ...env, BOOKMARKS_UPDATE_PRIVATE_KEY: undefined } };
  const { stdout } = await exec(aapt, ['dump', '--values', 'resources', apk], { ...options, maxBuffer: 16 * 1024 * 1024 });
  const runtime = /:string\/expo_runtime_version: t=[^\n]*\n\s*\(string\d*\) "([^"]+)"/.exec(stdout)?.[1];
  if (runtime !== expected) throw new Error('Native inputs differ from the target APK. Bump versionCode and run make ota-native.');

  // Stream the bundle rather than buffering a second release in memory.
  const header = Buffer.alloc(12);
  let length = 0;
  const unzip = spawn('unzip', ['-p', resolve(apk), 'assets/index.android.bundle'],
    { ...options, stdio: ['ignore', 'pipe', 'ignore'] });
  unzip.stdout.on('data', chunk => {
    if (length < header.length) length += chunk.copy(header, length);
  });
  const [status] = await once(unzip, 'close');
  if (status !== 0) throw new Error(`Cannot read assets/index.android.bundle from ${apk}.`);
  return hermesVersion(header.subarray(0, length), 'target APK');
}

async function run([command, ...args], env) {
  if (!((['publish', 'publish-apk'].includes(command) && (args.length === 1 || args.length === 2)) ||
    (command === 'serve' && args.length <= 1))) {
    throw new Error('Usage: node scripts/ota.mjs publish <export-directory> [publication-directory]\n' +
      '       node scripts/ota.mjs publish-apk <apk-file> [publication-directory]\n' +
      '       node scripts/ota.mjs serve [publication-directory]');
  }
  const url = parseOrigin(env.BOOKMARKS_UPDATE_ORIGIN || undefined);
  if (command === 'publish-apk') {
    const [apkFile, publicationDirectory] = args;
    const release = await publishApk({ apkFile, publicationDirectory, env });
    console.log(`Published APK ${release.versionName} (${release.versionCode}) at ${url.origin}/apk.json`);
    return;
  }
  const config = { origin: url.origin, runtimeVersion: env.BOOKMARKS_RUNTIME_VERSION || undefined };
  if (command === 'publish') {
    const [exportDirectory, publicationDirectory = defaultPublicationDirectory] = args;
    config.runtimeVersion ??= nativeRuntime();
    assertReleaseCompiler(env);
    const key = env.BOOKMARKS_UPDATE_PRIVATE_KEY;
    if (!key) throw new Error('Set BOOKMARKS_UPDATE_PRIVATE_KEY to a PEM file path or a PEM private key.');
    const privateKey = key.trimStart().startsWith('-----BEGIN ') ? key : await readFile(key);
    const manifest = await publishUpdate({ ...config, exportDirectory, publicationDirectory, privateKey, requireResources: true, env });
    console.log(`Published ${manifest.id} for Android ${manifest.runtimeVersion} at ${url.origin}/manifest`);
    return;
  }
  let tls;
  if (url.protocol === 'https:') {
    if (!env.BOOKMARKS_UPDATE_TLS_CERT || !env.BOOKMARKS_UPDATE_TLS_KEY) {
      throw new Error('HTTPS serving needs BOOKMARKS_UPDATE_TLS_CERT and BOOKMARKS_UPDATE_TLS_KEY PEM file paths.');
    }
    const [cert, key] = await Promise.all([readFile(env.BOOKMARKS_UPDATE_TLS_CERT), readFile(env.BOOKMARKS_UPDATE_TLS_KEY)]);
    tls = { cert, key };
  }
  const host = env.BOOKMARKS_UPDATE_BIND || '0.0.0.0';
  const port = url.port ? Number(url.port) : url.protocol === 'https:' ? 443 : 80;
  const server = createUpdateServer({ ...config, publicationDirectory: args[0], tls });
  server.on('error', (error) => {
    console.error(error.message);
    process.exitCode = 1;
  });
  server.listen(port, host, () => console.log(`Serving ${url.origin}/manifest on ${host}:${port}`));
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  run(process.argv.slice(2), process.env).catch((error) => {
    console.error(error.message);
    process.exitCode = 1;
  });
}
