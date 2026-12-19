import test from 'node:test';
import assert from 'node:assert/strict';
import {addTags, dismissAll, dismissTag, mergePending, searchTags} from '../src/ui/tagReview.ts';

const key = label => label.normalize('NFKC').toLowerCase();
const item = {tags: ['My Tag'], suggestions: ['Android', 'Coffee', 'Maps'], dismissed: ['Spam'], summary: 'Keep this.'};

test('quick tag search distinguishes partial matches, existing spelling and new labels', () => {
  const tags = [{label: 'Café Guide'}, {label: 'Café'}, {label: 'Maps'}];
  const found = searchTags(tags, '  CAFE\u0301 ');
  assert.deepEqual(found.matches, tags.slice(0, 2));
  assert.equal(found.exact.label, 'Café');
  assert.equal(searchTags(tags, 'guide').exact, undefined);
  const create = searchTags(tags, '  Road   Trips  ');
  assert.equal(create.name, 'Road Trips');
  assert.equal(create.exact, undefined);
  assert.deepEqual(addTags(item, [create.name], key).tags, ['My Tag', 'Road Trips']);
  assert.deepEqual(searchTags(tags, '  ').matches, tags);
});

test('approve one, dismiss one and approve all leaves manual tags and summary intact', () => {
  const one = addTags(item, ['Coffee'], key);
  assert.deepEqual(one.tags, ['My Tag', 'Coffee']);
  assert.deepEqual(one.suggestions, ['Android', 'Maps']);
  const rest = dismissTag(one, 'Maps', key);
  const all = addTags(rest, rest.suggestions, key);
  assert.deepEqual(all.tags, ['My Tag', 'Coffee', 'Android']);
  assert.deepEqual(all.dismissed, ['Spam', 'Maps']);
  assert.deepEqual(all.suggestions, []);
  assert.equal(all.summary, 'Keep this.');
  assert.deepEqual(item.tags, ['My Tag']);
});

test('reject all remembers only remaining suggestions, not already accepted tags', () => {
  const rest = dismissAll(addTags(item, ['Coffee'], key));
  assert.deepEqual(rest.tags, ['My Tag', 'Coffee']);
  assert.deepEqual(rest.dismissed, ['Spam', 'Android', 'Maps']);
  assert.deepEqual(rest.suggestions, []);
  assert.equal(mergePending(rest, ['coffee', 'maps', 'Android'], key), rest);
});

test('late results cannot resurrect a dismissal or duplicate a newly typed tag', () => {
  const typed = addTags(dismissTag(item, 'Maps', key), ['  my   TAG ', 'cloud', 'Cloud'], key);
  const latest = mergePending(typed, ['CLOUD', 'MAPS', 'spam', 'android', 'Web', 'WEB'], key);
  assert.deepEqual(latest.tags, ['My Tag', 'cloud']);
  assert.deepEqual(latest.suggestions, ['Android', 'Coffee', 'Web']);
  const all = addTags(latest, latest.suggestions, key);
  assert.deepEqual(all.tags, ['My Tag', 'cloud', 'Android', 'Coffee', 'Web']);
  assert.equal(mergePending(all, ['Web', 'cloud', 'spam'], key), all);
});
