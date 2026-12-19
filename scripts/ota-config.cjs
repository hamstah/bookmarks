const {createHash} = require('node:crypto');
const {existsSync, readFileSync, readdirSync} = require('node:fs');
const {join, resolve} = require('node:path');
const defaultOrigin = 'http://bookmarks.local:8088';
// ReactAndroid doesn't live under android/, and the bytecode compiler and
// code generators don't have an Android module. Include nested resolutions too.
const nativeToolchain = /(?:^|\/)node_modules\/(?:react-native|hermes-compiler|@react-native\/(?:codegen|babel-plugin-codegen|gradle-plugin))$/;

// Expo prefers a local build over the lockfile's hermes-compiler package.
function assertReleaseCompiler(env = process.env, root = resolve(__dirname, '..')) {
  for (const name of ['REACT_NATIVE_OVERRIDE_HERMES_DIR', 'HERMES_OVERRIDE_HERMESC_PATH',
    'HERMESC', 'HERMESC_PATH', 'HERMES_CLI_PATH', 'HERMES_COMMAND', 'HERMES_COMPILER', 'HERMES_COMPILER_PATH']) {
    if (env[name]) throw new Error(`Unset ${name} before exporting or publishing a release.`);
  }
  if (existsSync(join(root, 'node_modules/react-native/ReactAndroid/hermes-engine/build/hermes/bin/hermesc'))) {
    throw new Error('Remove the locally built hermesc before exporting or publishing a release.');
  }
}

// Hash native inputs, not JS, web files, policy data, tests or release numbers.
// Only the build and publisher compute this; the phone compares opaque strings.
function nativeRuntime(root = resolve(__dirname, '..')) {
  assertReleaseCompiler(process.env, root);
  const hash = createHash('sha256');
  function add(name) {
    hash.update(name).update('\0').update(readFileSync(join(root, name))).update('\0');
  }
  for (const name of ['android/app/build.gradle', 'android/build.gradle', 'android/gradle.properties', 'android/settings.gradle']) add(name);
  for (const dir of ['android/app/src/main', 'android/app/src/release', 'src/specs']) {
    if (!existsSync(join(root, dir))) continue;
    for (const file of readdirSync(join(root, dir), {recursive: true, withFileTypes: true})
      .filter(entry => entry.isFile()).map(entry => join(entry.parentPath, entry.name).slice(root.length + 1)).sort()) add(file);
  }
  const {packages} = JSON.parse(readFileSync(join(root, 'package-lock.json')));
  for (const [path, dep] of Object.entries(packages)) {
    if (path && (nativeToolchain.test(path) || existsSync(join(root, path, 'android/build.gradle')) ||
      existsSync(join(root, path, 'android/build.gradle.kts')) || existsSync(join(root, path, 'expo-module.config.json')))) {
      hash.update(`${path}@${dep.version} ${dep.integrity ?? dep.resolved ?? ''}\n`);
    }
  }
  hash.update(JSON.stringify(JSON.parse(readFileSync(join(root, 'package.json'))).codegenConfig));
  return `android-${hash.digest('hex').slice(0, 16)}`;
}

function parseOrigin(value = defaultOrigin) {
  if (typeof value !== 'string' || !/^https?:\/\/[^/?#@\\\s]+\/?$/i.test(value)) {
    throw new Error('BOOKMARKS_UPDATE_ORIGIN must be an HTTP(S) LAN origin without a path.');
  }
  const url = URL.parse(value);
  if (!url || url.port === '0') throw new Error('BOOKMARKS_UPDATE_ORIGIN must have a valid host and port.');
  return url;
}

module.exports = { assertReleaseCompiler, nativeRuntime, parseOrigin };
