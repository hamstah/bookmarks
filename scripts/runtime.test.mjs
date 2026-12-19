import assert from 'node:assert/strict';
import test from 'node:test';
import assets from '../runtime/assets.js';
import extraction from '../runtime/extraction.mts';
import links from '../runtime/links.mts';
import prompts from '../runtime/prompts.mts';
import {validateRuntimeFiles, validateRuntimePolicy} from './runtime.mjs';

const {requiredAssets, runtimePaths} = assets;

test('a partial Expo launch passes the embedded reset rather than a mixed generation to the bridge', () => {
  const keys = Object.fromEntries(requiredAssets.map((name, i) => [name, `hash${i}`]));
  const local = Object.fromEntries(Object.values(keys).map(key => [key, `file:///expo/${key}`]));
  assert.deepEqual(JSON.parse(runtimePaths(keys, local)), Object.fromEntries(
    requiredAssets.map(name => [name, local[keys[name]]])));
  assert.equal(runtimePaths(undefined, local), '');
  assert.equal(runtimePaths(keys, null), '');
  assert.equal(runtimePaths({...keys, 'capture.js': 'missing-script'}, local), '');
  for (const name of requiredAssets) {
    const manifest = {...keys};
    const files = {...local};
    delete manifest[name];
    delete files[keys[name]];
    assert.equal(runtimePaths(manifest, local), '', name);
    assert.equal(runtimePaths(keys, files), '', name);
    assert.throws(() => validateRuntimeFiles(Object.keys(manifest)), /complete runtime/);
  }
});

test('forbids origins unsafe in frame-src and unusable routes before signing', () => {
  const invalid = (mutate, error) => {
    const policy = structuredClone(links);
    mutate(policy.renderers[0]);
    assert.throws(() => validateRuntimePolicy('links.json', Buffer.from(JSON.stringify(policy))), error);
  };
  for (const origin of ['https://video.example:443', 'https://video.example/', 'http://video.example',
    'https://video.example; script-src *']) invalid(site => { site.origin = origin; }, /origin/);
  invalid(site => { site.routes[0].embed = '/watch'; }, /embed/);
  invalid(site => { site.routes[0].idLength = [8, 2]; }, /idLength/);
  invalid(site => { site.routes[0].start = 'start'; }, /start/);
});

test('policy strings reject blank separators and enforce portable extractor lengths', () => {
  for (const blank of ['\u001c', '\u001d', '\u001e', '\u001f', ' \u00a0\ufeff']) {
    assert.throws(() => validateRuntimePolicy('prompts.json', JSON.stringify({...prompts, instruction: blank})), /instruction/);
    assert.throws(() => validateRuntimePolicy('links.json', JSON.stringify({...links, strip: [blank]})), /strip/);
  }
  const policy = structuredClone(extraction);
  for (const rule of [policy, policy.sites[0]]) {
    rule.extractor = '\u{10400}'.repeat(64);
    validateRuntimePolicy('extraction.json', JSON.stringify(policy));
    rule.extractor += 'x';
    assert.throws(() => validateRuntimePolicy('extraction.json', JSON.stringify(policy)), /extractor/);
    rule.extractor = 'valid';
  }
});

test('checks hidden article selectors and bounded fallback thresholds before signing', () => {
  const validate = fallback => validateRuntimePolicy('extraction.json', JSON.stringify({...extraction, fallback}));
  validate(extraction.fallback);
  for (const field of ['hidden', 'exclude']) {
    assert.throws(() => validate({...extraction.fallback, [field]: '['}), new RegExp(`fallback\\.${field}`));
  }
  for (const field of ['thinChars', 'minGain']) {
    for (const value of ['100', 1.5, 0, 65537]) {
      assert.throws(() => validate({...extraction.fallback, [field]: value}), new RegExp(`fallback\\.${field}`));
    }
  }
});

test('checks nested extraction selectors, source counts and provider limits on exported bytes', () => {
  const invalid = (name, source, mutate, error) => {
    const policy = structuredClone(source);
    mutate(policy);
    assert.throws(() => validateRuntimePolicy(name, Buffer.from(JSON.stringify(policy))), error);
  };
  invalid('extraction.json', extraction, p => { p.sites[0].remove = '['; }, /site.remove/);
  invalid('extraction.json', extraction, p => { p.sites[0].title[0].pathSegments = -1; }, /title/);
  invalid('extraction.json', extraction, p => { p.leadImages[0].url[0].selector = 'meta,'; }, /leadImages.url/);
  invalid('prompts.json', prompts, p => { p.user = 'No input'; }, /user/);
  invalid('prompts.json', prompts, p => { p.cloudTextBytes = 8193; }, /cloudTextBytes/);
  invalid('prompts.json', prompts, p => { p.gemma.outputTokens = p.gemma.contextTokens; }, /outputTokens/);
  invalid('prompts.json', prompts, p => { p.gemma.topK = '1'; }, /topK/);
  invalid('prompts.json', prompts, p => { p.go.maxChoices = 13; }, /maxChoices/);
  invalid('prompts.json', prompts, p => { p.go.threshold = -0.5; }, /threshold/);
});
