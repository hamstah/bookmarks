import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { networkInterfaces, tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import otaConfig from './ota-config.cjs';

const env = { ...process.env, BOOKMARKS_UPDATE_ORIGIN: '', BOOKMARKS_RUNTIME_VERSION: '' };

test('LAN updates default to the Bookmarks mDNS host and require a bare HTTP(S) origin', () => {
  assert.equal(otaConfig.parseOrigin().origin, 'http://bookmarks.local:8088');
  assert.equal(otaConfig.parseOrigin('https://192.168.10.2:9090/').origin, 'https://192.168.10.2:9090');
  for (const origin of ['file:///tmp', 'http://somebody@server', 'http://server:0', 'http://server/path',
    'http://server?a=b', 'http://server#fragment', 'http://server:65536']) {
    assert.throws(() => otaConfig.parseOrigin(origin), /BOOKMARKS_UPDATE_ORIGIN/);
  }
});

test('LAN serving advertises its bound address and withdraws it when stopped', { timeout: 5000 }, async (t) => {
  const address = Object.values(networkInterfaces()).flat().find(({ family, internal }) => family === 'IPv4' && !internal)?.address;
  if (!address) return t.skip('No non-loopback LAN IPv4 address');
  const dir = await mkdtemp(join(tmpdir(), 'bookmarks-mdns-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const probe = createServer().listen(0, address);
  await once(probe, 'listening');
  const { port } = probe.address();
  await new Promise((resolve) => probe.close(resolve));
  // Emulate just the Avahi CLI boundary: capture the address record, then remain
  // alive until the real wrapper shuts it down.
  const record = join(dir, 'record');
  const ended = join(dir, 'ended');
  await writeFile(join(dir, 'avahi-publish'), `#!${process.execPath}
const fs = require('node:fs');
fs.writeFileSync(process.env.TEST_RECORD, process.argv.slice(2).join(' '));
process.on('SIGTERM', () => { fs.writeFileSync(process.env.TEST_ENDED, 'withdrawn'); process.exit(0); });
if (process.env.TEST_COLLISION) console.error("Name collision, picking new name 'ota-test-2.local'.");
console.log('test-avahi-ready');
setInterval(() => {}, 1000);
`, { mode: 0o700 });
  const testEnv = {
    ...env, BOOKMARKS_UPDATE_ORIGIN: `http://ota-test.local:${port}`, BOOKMARKS_UPDATE_BIND: address,
    PATH: `${dir}:${env.PATH}`, TEST_RECORD: record, TEST_ENDED: ended,
  };
  const child = spawn(process.execPath, ['scripts/ota-lan.mjs', 'serve', dir], { env: testEnv });
  const exit = once(child, 'exit');
  let output = '';
  try {
    await Promise.race([new Promise((resolve) => child.stdout.on('data', (data) => {
      output += data;
      if (output.includes('test-avahi-ready') && output.includes('/manifest on ')) resolve();
    })), exit.then(([code]) => { throw new Error(`LAN process exited early: ${code}\n${output}`); })]);
    assert.equal(await readFile(record, 'utf8'), `-a -R -- ota-test.local ${address}`);
    const response = await fetch(`http://${address}:${port}/not-an-update`, { signal: AbortSignal.timeout(1000) });
    assert.equal(response.status, 404);
    child.kill('SIGTERM');
    assert.deepEqual(await exit, [0, null]);
    assert.equal(await readFile(ended, 'utf8'), 'withdrawn');
  } finally {
    child.kill();
    await exit;
  }
  assert.throws(() => execFileSync(process.execPath, ['scripts/ota-lan.mjs', 'advertise'], {
    env: { ...testEnv, TEST_COLLISION: '1' }, stdio: 'pipe', timeout: 2000,
  }), (error) => error.status === 1 && /already in use/.test(error.stderr.toString()));
});

test('advertise rejects a normal DNS origin and LAN serving rejects a wildcard bind', () => {
  const failed = (command, overrides) => {
    assert.throws(() => execFileSync(process.execPath, ['scripts/ota-lan.mjs', command], {
      env: { ...env, ...overrides }, stdio: 'pipe',
    }), { status: 1 });
  };
  failed('advertise', { BOOKMARKS_UPDATE_ORIGIN: 'http://updates.example.test:8088' });
  failed('serve', { BOOKMARKS_UPDATE_BIND: '0.0.0.0' });
});
