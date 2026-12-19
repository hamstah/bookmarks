#!/usr/bin/env node
import { execFileSync, spawn } from 'node:child_process';
import { isIPv4 } from 'node:net';
import { networkInterfaces } from 'node:os';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import otaConfig from './ota-config.cjs';

function lanAddress(origin, bind) {
  let address = bind || (isIPv4(origin.hostname) ? origin.hostname : undefined);
  if (!address) {
    try {
      // Ask Linux which address it uses for mDNS multicast, not for internet traffic.
      const [route] = JSON.parse(execFileSync('ip', ['-j', '-4', 'route', 'get', '224.0.0.251'], { encoding: 'utf8' }));
      address = route?.prefsrc;
    } catch (error) {
      throw new Error('Could not find the mDNS route. Set BOOKMARKS_UPDATE_BIND to this computer’s LAN IPv4 address.', { cause: error });
    }
  }
  if (!address || !Object.values(networkInterfaces()).some((entries) =>
    entries.some((entry) => entry.family === 'IPv4' && !entry.internal && entry.address === address))) {
    throw new Error('BOOKMARKS_UPDATE_BIND must be an IPv4 address assigned to a non-loopback LAN interface.');
  }
  return address;
}

async function run([command, publicationDirectory, ...extra], env) {
  if (extra.length || (command !== 'serve' && (command !== 'advertise' || publicationDirectory !== undefined))) {
    throw new Error('Usage: node scripts/ota-lan.mjs advertise | serve [publication-directory]');
  }
  const origin = otaConfig.parseOrigin(env.BOOKMARKS_UPDATE_ORIGIN || undefined);
  const mdns = origin.hostname.endsWith('.local');
  if (command === 'advertise' && !mdns) throw new Error('mDNS advertising requires a .local BOOKMARKS_UPDATE_ORIGIN hostname.');
  const address = lanAddress(origin, env.BOOKMARKS_UPDATE_BIND);
  const processes = [];
  let stopping = false;
  let advertisementError;

  function start(executable, args, isPublisher = false) {
    const child = spawn(executable, args, { stdio: isPublisher ? ['ignore', 'inherit', 'pipe'] : 'inherit',
      env: { ...env, BOOKMARKS_UPDATE_BIND: address, ...(isPublisher ? { LC_ALL: 'C' } : {}) } });
    const ended = new Promise((resolve) => {
      child.once('error', (error) => resolve({ executable, error }));
      child.once('exit', (code, signal) => resolve({ executable, code, signal }));
    });
    processes.push({ child, ended });
    if (isPublisher) createInterface({ input: child.stderr }).on('line', (line) => {
      console.error(line);
      if (line.startsWith('Name collision,') || line.startsWith('Failed to register:')) {
        advertisementError = line.startsWith('Name collision,')
          ? new Error(`${origin.hostname} is already in use. Bookmarks would not find this server under a renamed host.`)
          : new Error(`Avahi could not advertise ${origin.hostname}.`);
        stop();
      }
    });
  }
  function stop() {
    stopping = true;
    for (const { child } of processes) child.kill();
  }
  process.on('SIGINT', stop);
  process.on('SIGTERM', stop);
  try {
    if (mdns) {
      console.log(`Advertising ${origin.hostname} → ${address} via mDNS`);
      start('avahi-publish', ['-a', '-R', '--', origin.hostname, address], true);
    }
    if (command === 'serve') {
      start(process.execPath, [fileURLToPath(new URL('./ota.mjs', import.meta.url)), 'serve',
        ...(publicationDirectory === undefined ? [] : [publicationDirectory])]);
    }
    const result = await Promise.race(processes.map(({ ended }) => ended));
    if (advertisementError) throw advertisementError;
    if (!stopping) {
      if (result.error) {
        const hint = mdns && result.executable === 'avahi-publish' ? ' Install the Avahi tools and start avahi-daemon.' : '';
        throw new Error(`Could not start ${result.executable}: ${result.error.message}.${hint}`);
      }
      if (result.code !== 0 || mdns) throw new Error(`${result.executable} stopped (${result.signal ?? `exit ${result.code}`}).`);
    }
  } finally {
    stop();
    await Promise.all(processes.map(({ ended }) => ended));
    process.off('SIGINT', stop);
    process.off('SIGTERM', stop);
  }
}

const env = { ...process.env };
delete env.BOOKMARKS_UPDATE_PRIVATE_KEY;
run(process.argv.slice(2), env).catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
