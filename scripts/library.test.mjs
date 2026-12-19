import test from 'node:test';
import assert from 'node:assert/strict';
import {initialPage, pageState, readWindow, searchText} from '../src/ui/libraryState.ts';

const page = (next, ...ids) => ({next, rows: ids.map(id => ({id}))});
const loaded = pageState(initialPage, {type: 'success', page: page('older', 'stale')});

test('retry of a failed refresh replaces stale rows instead of continuing their cursor', () => {
  const refreshing = pageState(loaded, {type: 'start', cursor: ''});
  const failed = pageState(refreshing, {type: 'failure', error: 'Offline'});
  assert.deepEqual(failed.rows, loaded.rows);
  assert.deepEqual(failed.attempt, {cursor: '', error: 'Offline'});
  const retry = pageState(failed, {type: 'start', cursor: failed.attempt.cursor});
  const result = pageState(retry, {type: 'success', page: page('different', 'fresh')});
  assert.deepEqual(result, {...page('different', 'fresh'), attempt: null});
});

test('retry of a failed continuation appends only unseen cards', () => {
  const more = pageState(loaded, {type: 'start', cursor: loaded.next});
  const failed = pageState(more, {type: 'failure', error: 'Busy'});
  assert.equal(failed.attempt.cursor, 'older');
  const retry = pageState(failed, {type: 'start', cursor: failed.attempt.cursor});
  const result = pageState(retry, {type: 'success', page: page('', 'stale', 'oldest')});
  assert.deepEqual(result, {...page('', 'stale', 'oldest'), attempt: null});
});

test('a hidden window stops paging; returning refreshes the loaded depth with new cursors', async () => {
  const requests = [];
  const list = async (_query, cursor) => {
    requests.push(cursor);
    return cursor ? page('unseen', 'two', 'three') : page('continue', 'one', 'two');
  };
  let active = true;
  const interrupted = readWindow(list, '', '', 2, () => active);
  active = false;
  assert.equal(await interrupted, undefined);
  assert.deepEqual(requests, ['']);
  const window = await readWindow(list, '', '', 2, () => true);
  assert.deepEqual(requests, ['', '', 'continue']);
  assert.deepEqual(window, {page: page('unseen', 'one', 'two', 'three'), depth: 2});
  const shortened = await readWindow(async () => page('', 'last'), '', '', 2, () => true);
  assert.deepEqual(shortened, {page: page('', 'last'), depth: 1});
});

test('ranked restarts replace stale rows during continuation and multi-page refresh', async () => {
  const restart = {...page('new-cursor', 'updated'), restart: true};
  const list = async (_query, cursor) => cursor ? restart : page('older', 'stale');
  for (const cursor of ['', loaded.next]) {
    const result = await readWindow(list, 'maps', cursor, 2, () => true);
    assert.deepEqual(result, {page: restart, depth: 1});
    const attempt = pageState(loaded, {type: 'start', cursor});
    assert.deepEqual(pageState(attempt, {type: 'success', page: result.page}),
      {...page('new-cursor', 'updated'), attempt: null});
  }
});

test('live search waits for two characters, while submit allows a single character', () => {
  assert.equal(searchText('  x ', ''), '');
  assert.equal(searchText('  x ', 'x'), 'x');
  assert.equal(searchText('y', 'x'), '');
  assert.equal(searchText('𐐀', ''), '');
  assert.equal(searchText('  xy ', ''), 'xy');
  assert.equal(searchText('  ', 'x'), '');
});
