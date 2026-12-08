// Test-only faults/barriers around the real built server. No production fault API.
import fs from 'node:fs';
import { syncBuiltinESMExports } from 'node:module';
import { basename, dirname, join } from 'node:path';
import { randomUUID } from 'node:crypto';
import sharp from 'sharp';

const [root, initialClock] = process.argv.slice(2);
const parentPid = process.ppid;
process.on('disconnect', () => process.exit(1));
const mediaDirectory = join(root, 'questions.sqlite.images');
let clock = Number(initialClock);
let armed;
let releaseDecode;
const descriptors = new Map();
const original = {
  openSync: fs.openSync, writeFileSync: fs.writeFileSync, renameSync: fs.renameSync, unlinkSync: fs.unlinkSync
};
function barrier(point, paths) {
  if (armed !== point) return;
  armed = undefined;
  // Synchronous output reaches the parent even while this thread is blocked.
  fs.writeSync(1, 'MEDIA_BARRIER ' + JSON.stringify({ point, ...paths }) + '\n');
  // The event loop is blocked here, so disconnect alone cannot reap this child.
  // This wait is a kill barrier, not timing-based test synchronization.
  const deadline = Date.now() + 30_000;
  const wait = new Int32Array(new SharedArrayBuffer(4));
  // process.connected cannot change while this loop blocks the event loop; the
  // reparenting check (ppid) and the hard deadline are what end an orphaned wait.
  while (process.ppid === parentPid && Date.now() < deadline) {
    Atomics.wait(wait, 0, 0, 1000);
  }
  process.exit(1);
}
fs.openSync = function(path, ...args) {
  const fd = original.openSync(path, ...args);
  descriptors.set(fd, String(path));
  return fd;
};
fs.writeFileSync = function(fd, data, ...args) {
  const path = descriptors.get(fd);
  if (armed === 'partial-write' && path?.startsWith(mediaDirectory + '/') && path.endsWith('.tmp')) {
    original.writeFileSync(fd, data.subarray(0, Math.floor(data.length / 2)), ...args);
    barrier('partial-write', { temporary: path });
  }
  return original.writeFileSync(fd, data, ...args);
};
fs.renameSync = function(from, to) {
  if (String(from).startsWith(mediaDirectory + '/') && String(from).endsWith('.tmp')) {
    barrier('before-rename', { temporary: String(from), destination: String(to) });
    const result = original.renameSync(from, to);
    barrier('after-rename', { temporary: String(from), destination: String(to) });
    return result;
  }
  return original.renameSync(from, to);
};
fs.unlinkSync = function(path) {
  const result = original.unlinkSync(path);
  if (dirname(String(path)) === mediaDirectory && /^[0-9a-f]{64}$/.test(basename(String(path)))) {
    barrier('after-unlink', { path: String(path) });
  }
  return result;
};
syncBuiltinESMExports();
const metadata = sharp.prototype.metadata;
sharp.prototype.metadata = async function(...args) {
  const result = await metadata.apply(this, args);
  if (armed === 'decode') {
    armed = undefined;
    await new Promise(resolve => {
      releaseDecode = resolve;
      process.send({ type: 'decoding' });
    });
  }
  return result;
};

// Import after patching built-in named exports. All persistence, HTTP/WS and
// cleanup behavior below belongs to the compiled runtime under test.
const { createPostboxApp } = await import('../../dist/app.js');
const { getServerRuntimeIdentity } = await import('../../dist/runtimeIdentity.js');
const { PROTOCOL_VERSION } = await import('../../dist/protocol.js');
const identity = getServerRuntimeIdentity();
const profile = { kind: 'development', id: 'development:0000000000000028' };
const app = await createPostboxApp({
  databasePath: join(root, 'questions.sqlite'), profileStateDir: root,
  profile, ...identity, now: () => clock, expirySweepMs: 0,
  logger: { level: 'warn' }
});
const url = await app.listen({ host: '127.0.0.1', port: 0 });
app.setServerInstance({ profile, instanceId: randomUUID(), url, protocolVersion: PROTOCOL_VERSION, buildId: identity.buildId });
process.on('message', message => {
  if (message.command === 'clock') clock = message.value;
  else if (message.command === 'arm') armed = message.point;
  else if (message.command === 'release') { releaseDecode(); releaseDecode = undefined; }
  else throw new Error('Unknown fixture command');
  process.send({ type: 'ack', id: message.id });
});
process.once('SIGTERM', () => { void app.close().then(() => process.disconnect()); });
process.send({ type: 'ready', url, pid: process.pid, startedAt: performance.timeOrigin });
