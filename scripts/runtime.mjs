import {copyFile, mkdir, readFile, readdir, writeFile} from 'node:fs/promises';
import {join, resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import config from '../app.config.js';
import assets from '../runtime/assets.js';
import otaConfig from './ota-config.cjs';

const {requiredAssets} = assets;

export function validateRuntimeFiles(files) {
  if (!Array.isArray(files) || files.length !== requiredAssets.length || !requiredAssets.every(name => files.includes(name))) {
    throw new Error('Expected the complete runtime asset set. Run make ota-export again.');
  }
}

// Check the bytes being signed, not just the TypeScript sources used for export.
// Installed APKs can predate native validation and must still be safe to update.
function check(valid, field) {
  if (!valid) throw new Error(`Invalid runtime policy: ${field}`);
}

function array(value, field) {
  check(Array.isArray(value), field);
  return value;
}

function text(value, field, maxLength = Infinity) {
  // Kotlin also treats the four ASCII information separators as whitespace.
  check(typeof value === 'string' && value.length <= maxLength && /[^\s\u001c-\u001f]/.test(value), field);
  return value;
}

function strings(values, field) {
  for (const value of array(values, field)) text(value, field);
  return values;
}

function number(value, field, min, max = 2147483647) {
  check(Number.isInteger(value) && value >= min && value <= max, field);
}

function host(value, field) {
  check(/^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*$/.test(text(value, field)), field);
}

function links(policy) {
  strings(policy.strip, 'strip');
  const hosts = new Set();
  for (const renderer of array(policy.renderers, 'renderers')) {
    text(renderer.title, 'title');
    check(text(renderer.origin, 'origin').startsWith('https://'), 'origin');
    host(renderer.origin.slice(8), 'origin');
    strings(renderer.strip, 'strip');
    check(array(renderer.hosts, 'hosts').length && array(renderer.routes, 'routes').length, 'hosts/routes');
    for (const name of renderer.hosts) {
      host(name, 'hosts');
      check(!hosts.has(name), 'duplicate host');
      hosts.add(name);
    }
    const paths = new Set();
    for (const route of renderer.routes) {
      const path = text(route.path, 'path');
      check(/^\/(?!\/)[^?#\s]*[^/?#\s]$/.test(path) && !paths.has(path), 'path');
      paths.add(path);
      if ('query' in route) {
        text(route.query, 'query');
        check(!path.includes(':id'), 'query path');
      } else check(path.endsWith('/:id'), 'path');
      const lengths = array(route.idLength, 'idLength');
      check(lengths.length === 2, 'idLength');
      number(lengths[0], 'idLength', 1);
      number(lengths[1], 'idLength', lengths[0]);
      check(/^\/[^{}\s]*\{id\}[^{}\s]*$/.test(text(route.embed, 'embed')), 'embed');
      if ('start' in route) strings(route.start, 'start');
      if ('playlist' in route) text(route.playlist, 'playlist');
    }
  }
}

// Publish only the portable subset of Jsoup selectors used by the policy:
// groups of descendant, tag, class, ID and attribute selectors. Android also
// compiles each selector with Jsoup itself before activating the generation.
const compound = /^(?:[a-zA-Z][\w-]*|\*)?(?:[.#][\w-]+|\[[\w:-]+(?:=[\w:.-]+)?\])*$/;
function selector(value, field) {
  for (const group of text(value, field).split(',')) {
    check(group.trim().split(/\s+/).every(part => part && compound.test(part)), field);
  }
}

function sources(values, field) {
  for (const source of array(values, field)) {
    check(['documentTitle', 'pathSegments', 'selector'].filter(key => key in source).length === 1, field);
    if ('documentTitle' in source) check(source.documentTitle === true, field);
    else if ('pathSegments' in source) number(source.pathSegments, field, 0);
    else {
      selector(source.selector, field);
      if ('attribute' in source) text(source.attribute, field);
    }
  }
}

function extraction(policy) {
  const extractorLimit = 128; // Portable bookmark field, in UTF-16 code units.
  text(policy.extractor, 'extractor', extractorLimit);
  for (const field of ['title', 'description', 'author', 'base', 'canonical']) sources(policy[field], field);
  for (const field of ['remove', 'links', 'images']) selector(policy[field], field);
  for (const field of ['hidden', 'exclude']) selector(policy.fallback?.[field], `fallback.${field}`);
  for (const field of ['thinChars', 'minGain']) number(policy.fallback[field], `fallback.${field}`, 1, 65536);
  for (const root of array(policy.roots, 'roots')) selector(root, 'roots');
  for (const image of array(policy.leadImages, 'leadImages')) {
    sources(image.url, 'leadImages.url');
    sources(image.alt, 'leadImages.alt');
  }
  strings(policy.imageSources, 'imageSources');
  number(policy.minImagePixels, 'minImagePixels', 0);
  for (const site of array(policy.sites, 'sites')) {
    host(site.host, 'site.host');
    text(site.extractor, 'site.extractor', extractorLimit);
    selector(site.root, 'site.root');
    if ('remove' in site) selector(site.remove, 'site.remove');
    if ('pathDepth' in site) number(site.pathDepth, 'site.pathDepth', 0);
    for (const field of ['title', 'description', 'author']) if (field in site) sources(site[field], field);
  }
}

function prompts(policy) {
  text(policy.instruction, 'instruction');
  check(text(policy.user, 'user').includes('{document}'), 'user');
  number(policy.titleBytes, 'titleBytes', 1, 256);
  number(policy.cloudTextBytes, 'cloudTextBytes', 1, 8192);
  const {gemma, go} = policy;
  number(gemma.textBytes, 'gemma.textBytes', 1, 3000);
  number(gemma.contextTokens, 'gemma.contextTokens', 1, 6144);
  number(gemma.outputTokens, 'gemma.outputTokens', 1, gemma.contextTokens - 1);
  number(gemma.topK, 'gemma.topK', 1);
  check(Number.isFinite(gemma.topP) && gemma.topP >= 0 && gemma.topP <= 1, 'gemma.topP');
  check(Number.isFinite(gemma.temperature) && gemma.temperature >= 0, 'gemma.temperature');
  check(typeof gemma.enableThinking === 'boolean', 'gemma.enableThinking');
  check(gemma.schema && typeof gemma.schema === 'object' && !Array.isArray(gemma.schema), 'gemma.schema');
  text(go.model, 'go.model');
  check(text(go.question, 'go.question').includes('{tag}'), 'go.question');
  number(go.maxChoices, 'go.maxChoices', 1, 12);
  check(Number.isFinite(go.threshold) && go.threshold >= 0 && go.threshold <= 1, 'go.threshold');
}

const policies = new Map([['links.json', links], ['extraction.json', extraction], ['prompts.json', prompts]]);
const utf8 = new TextDecoder('utf-8', {fatal: true});
export function validateRuntimePolicy(name, bytes) {
  const validate = policies.get(name);
  if (!validate) return;
  validate(JSON.parse(typeof bytes === 'string' ? bytes : utf8.decode(bytes)));
}

// The APK and Expo exports have one source of truth. Workers read the compiled
// policies directly; they never start Hermes or run downloaded scripts.
export async function buildRuntime(directory) {
  const root = join(directory, 'bookmarks');
  await mkdir(join(root, 'web'), {recursive: true});
  const fonts = 'node_modules/@expo-google-fonts';
  const files = {
    'capture.js': 'chrome-extension/capture.js',
    'web/mono.ttf': `${fonts}/ibm-plex-mono/500Medium/IBMPlexMono_500Medium.ttf`,
    'web/sans.ttf': `${fonts}/space-grotesk/400Regular/SpaceGrotesk_400Regular.ttf`,
    'web/bold.ttf': `${fonts}/space-grotesk/700Bold/SpaceGrotesk_700Bold.ttf`,
  };
  for (const name of ['app.js', 'app.css', 'index.html', 'favicon.svg']) files[`web/${name}`] = `runtime/web/${name}`;
  for (const [name, source] of Object.entries(files)) await copyFile(source, join(root, name));
  const names = Object.keys(files);
  for (const file of (await readdir('runtime')).sort()) {
    if (!file.endsWith('.mts')) continue;
    const {default: policy} = await import(pathToFileURL(resolve('runtime', file)));
    const name = file.replace(/\.mts$/, '.json');
    const json = JSON.stringify(policy);
    validateRuntimePolicy(name, json);
    await writeFile(join(root, name), json);
    names.push(name);
  }
  validateRuntimeFiles(names);
  return names;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const [, , directory, mode] = process.argv;
  if (mode === '--expo') otaConfig.assertReleaseCompiler();
  const files = await buildRuntime(directory);
  if (mode === '--expo') {
    const path = join(directory, 'metadata.json');
    const metadata = JSON.parse(await readFile(path));
    metadata.bookmarks = {runtimeVersion: config().runtimeVersion, files};
    await writeFile(path, JSON.stringify(metadata));
  } else {
    await writeFile(join(directory, 'bookmarks/required.txt'), requiredAssets.join('\n'));
  }
}
