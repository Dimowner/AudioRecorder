// SPDX-License-Identifier: Apache-2.0

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const { Archive } = require('../.test-output/Archive.js');
const { RecorderController } = require('../.test-output/Session.js');

class Disk {
  constructor(t) {
    this.root = fs.mkdtempSync(path.join(__dirname, '../.test-output/archive-'));
    t.after(() => fs.rmSync(this.root, { recursive: true, force: true }));
  }
  path(name) { return path.join(this.root, name); }
  entries() { return fs.readdirSync(this.root); }
  fileSize(name) {
    const stat = fs.statSync(this.path(name));
    return stat.isFile() ? stat.size : 0;
  }
  exists(name) { return fs.existsSync(this.path(name)); }
  move(from, to) { fs.renameSync(this.path(from), this.path(to)); }
  remove(name) { fs.unlinkSync(this.path(name)); }
  write(name, size = 256) { fs.writeFileSync(this.path(name), Buffer.alloc(size)); }
}

function gate() {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}

class MockSession {
  constructor(complete, options) {
    this.complete = complete;
    this.options = options;
    this.ready = gate();
    this.started = false;
    this.closes = [];
    this.cancellations = 0;
  }
  async start(allowed, onEnd) {
    this.onEnd = onEnd;
    this.ready.resolve();
    await this.options.setup?.promise;
    if (!allowed()) return;
    if (this.options.startFails) throw new Error('Native start error');
    this.started = true;
    await this.options.nativeStart?.promise;
  }
  cancelStart() {
    this.cancellations++;
    this.options.setup?.resolve();
  }
  async close(canSave) {
    this.closes.push(canSave());
    if (this.options.closeGate) await this.options.closeGate.promise;
    if (this.options.closeFails) throw new Error('Native release error');
    return this.complete(canSave() && !this.options.saveFails);
  }
}

function harness(t) {
  const disk = new Disk(t);
  const archive = new Archive(disk);
  const options = {};
  let permissionChecks = 0;
  const captures = [];
  const plays = [];
  const controller = new RecorderController(archive, {
    async requestMicrophone() {
      permissionChecks++;
      if (options.permissionError) throw new Error('Permission API failed');
      return options.permissionGate ? options.permissionGate.promise : options.authorized === true;
    },
    capture(id) {
      disk.write(archive.pending(id)); // Mock bytes only, no microphone or encoder.
      const session = new MockSession(save => {
        archive.finish(id, save);
        return save;
      }, options);
      captures.push(session);
      return session;
    },
    playback(filename) {
      assert.ok(disk.exists(filename));
      const session = new MockSession(() => false, options);
      plays.push(session);
      return session;
    }
  });
  let state;
  controller.observe(value => { state = value; });
  controller.initialize();
  const show = () => { controller.setForeground(true); controller.setPageVisible(true); };
  return { disk, archive, controller, options, captures, plays, show,
    state: () => state, permissionChecks: () => permissionChecks };
}

function saveMock(disk, archive, now) {
  const id = archive.nextId(now);
  disk.write(archive.pending(id));
  archive.finish(id, true);
  return id;
}

test('archive persists finalized files, sorts newest first, and preserves stable IDs on rename', t => {
  const disk = new Disk(t);
  const archive = new Archive(disk);
  const earlier = saveMock(disk, archive, 1721000000000);
  const later = saveMock(disk, archive, 1721000000001);
  const sameTime = saveMock(disk, new Archive(disk), 1721000000001);
  assert.notEqual(later, sameTime);
  archive.rename(later, ' 中文 café 🎙 ');
  const reopened = new Archive(disk);
  const entries = reopened.list();
  assert.deepEqual(entries.slice(0, 2).map(row => row.id).sort(), [sameTime, later].sort());
  assert.equal(entries[2].id, earlier);
  assert.equal(entries.find(row => row.id === later).name, '中文 café 🎙');
  assert.equal(disk.fileSize(reopened.locate(later)), 256);
  reopened.rename(later, '中文 café 🎙'); // no-op
  reopened.delete(later);
  assert.throws(() => reopened.locate(later), /no longer available/);
  assert.equal(reopened.list().length, 2);
});

test('archive rejects unsafe paths and never replaces a colliding destination', t => {
  const disk = new Disk(t);
  const archive = new Archive(disk);
  const id = saveMock(disk, archive, 1721000000000);
  const original = archive.locate(id);
  for (const input of ['', '   ', '../other', 'dir\\name', 'a\0b', 'a\u202Eb', 'name:extension', 'title.', 'x'.repeat(61)]) {
    assert.throws(() => archive.rename(id, input), /Use 1–60/);
  }
  const destination = `${id}__Collision.m4a`;
  disk.write(destination, 0);
  assert.throws(() => archive.rename(id, 'Collision'), /Destination already exists/);
  assert.equal(disk.fileSize(original), 256);
  assert.equal(disk.fileSize(destination), 0);
  assert.throws(() => archive.pending('../../escape'), /Invalid recording ID/);
});

test('archive never lists empty/uncommitted data and removes only recognized abandoned pending files', t => {
  const disk = new Disk(t);
  const archive = new Archive(disk);
  const id = archive.nextId(1721000000000);
  disk.write(archive.pending(id), 0);
  assert.throws(() => archive.finish(id, true), /empty/);
  disk.write('.manual.pending');
  disk.write('unrelated.m4a');
  fs.mkdirSync(disk.path('1721000000000-999999__Directory.m4a'));
  assert.deepEqual(archive.list(), []);
  assert.equal(archive.discardInterrupted(), true);
  assert.equal(disk.exists(archive.pending(id)), false);
  assert.equal(disk.exists('.manual.pending'), true);
  assert.equal(disk.exists('unrelated.m4a'), true);
});

test('loading or foregrounding never requests permission or starts media; denial is inert', async t => {
  const h = harness(t);
  await h.controller.record();
  h.show();
  assert.equal(h.permissionChecks(), 0);
  assert.equal(h.captures.length, 0);
  await h.controller.record();
  assert.equal(h.permissionChecks(), 1);
  assert.equal(h.captures.length, 0);
  assert.match(h.state().message, /not granted/);
  h.options.permissionError = true;
  await h.controller.record();
  assert.match(h.state().message, /Could not request/);
  assert.equal(h.captures.length, 0);
});

test('permission arriving after hide/show cannot resume or cause duplicate starts', async t => {
  const h = harness(t);
  h.show();
  h.options.permissionGate = gate();
  const pending = h.controller.record();
  await h.controller.record();
  assert.equal(h.permissionChecks(), 1);
  h.controller.setForeground(false);
  h.controller.setForeground(true);
  h.options.permissionGate.resolve(true);
  await pending;
  assert.equal(h.captures.length, 0);
  assert.equal(h.state().phase, 'idle');
});

test('hiding the page cancels asynchronous prepare/does not call native start', async t => {
  const h = harness(t);
  h.show();
  h.options.authorized = true;
  h.options.setup = gate();
  const pending = h.controller.record();
  await Promise.resolve();
  assert.equal(h.state().phase, 'starting');
  const session = h.captures[0];
  await session.ready.promise;
  h.controller.setPageVisible(false);
  await pending;
  assert.equal(session.started, false);
  assert.deepEqual(session.closes, [false]);
  assert.deepEqual(h.disk.entries(), []);
});

test('lifecycle cancellation while native start is in flight closes once without publishing', async t => {
  const h = harness(t);
  h.show();
  h.options.authorized = true;
  h.options.nativeStart = gate();
  const pending = h.controller.record();
  await Promise.resolve();
  const session = h.captures[0];
  await session.ready.promise;
  assert.equal(session.started, true);
  await h.controller.stop();
  h.controller.setForeground(false);
  h.controller.setForeground(true);
  await h.controller.record();
  assert.equal(h.captures.length, 1);
  h.options.nativeStart.resolve();
  await pending;
  assert.deepEqual(session.closes, [false]);
  assert.equal(h.state().records.length, 0);
});

test('foreground recording shows active state; concurrent stop/background finalize once', async t => {
  const h = harness(t);
  h.show();
  h.options.authorized = true;
  await h.controller.record();
  assert.equal(h.state().phase, 'recording');
  assert.ok(h.state().startTime > 0);
  h.options.closeGate = gate();
  h.controller.setForeground(false);
  assert.equal(h.state().phase, 'closing');
  await h.controller.stop();
  h.options.closeGate.resolve();
  await h.options.closeGate.promise;
  await Promise.resolve();
  assert.deepEqual(h.captures[0].closes, [true]);
  assert.equal(h.state().records.length, 1);
  assert.match(h.state().message, /left the foreground/);
  h.controller.setForeground(true);
  assert.equal(h.captures.length, 1);
});

test('failed start and failed save discard partial files', async t => {
  const h = harness(t);
  h.show();
  h.options.authorized = true;
  h.options.startFails = true;
  await h.controller.record();
  assert.equal(h.state().phase, 'idle');
  assert.match(h.state().message, /Could not start/);
  h.options.startFails = false;
  h.options.saveFails = true;
  await h.controller.record();
  await h.controller.stop();
  assert.match(h.state().message, /could not be saved/);
  assert.deepEqual(h.disk.entries(), []);
});

test('runtime recorder interruption discards capture, and release failure blocks new audio until retry', async t => {
  const h = harness(t);
  h.show();
  h.options.authorized = true;
  await h.controller.record();
  const session = h.captures[0];
  h.options.closeFails = true;
  session.onEnd('error');
  await Promise.resolve();
  assert.equal(h.state().phase, 'blocked');
  await h.controller.record();
  assert.equal(h.captures.length, 1);
  h.options.closeFails = false;
  await h.controller.retryCleanup();
  assert.deepEqual(session.closes, [false, false]);
  assert.equal(h.state().phase, 'idle');
  assert.equal(h.state().records.length, 0);
});

test('playback uses saved file, blocks edits/recording during use, ignores stale events', async t => {
  const h = harness(t);
  h.show();
  const id = saveMock(h.disk, h.archive, 1721000000000);
  h.controller.refresh();
  await h.controller.play(id);
  assert.equal(h.state().phase, 'playing');
  assert.equal(h.state().playingId, id);
  assert.equal(h.controller.rename(id, 'Busy'), false);
  h.controller.deleteConfirmed(id);
  await h.controller.record();
  assert.equal(h.permissionChecks(), 0);
  assert.equal(h.archive.list().length, 1);
  h.plays[0].onEnd('completed');
  await Promise.resolve();
  assert.match(h.state().message, /Playback finished/);
  await h.controller.play(id);
  h.plays[0].onEnd('error');
  assert.equal(h.state().phase, 'playing');
  await h.controller.stop();
  assert.deepEqual(h.plays.map(session => session.closes), [[false], [false]]);
  assert.equal(h.controller.rename(id, 'New name'), true);
  h.controller.deleteConfirmed(id);
  assert.equal(h.state().records.length, 0);
});

test('missing file, setup error, and background playback cancellation never request the microphone', async t => {
  const h = harness(t);
  h.show();
  await h.controller.play('missing');
  assert.match(h.state().message, /Could not open/);
  const id = saveMock(h.disk, h.archive, 1721000000000);
  h.options.startFails = true;
  await h.controller.play(id);
  assert.match(h.state().message, /Could not play/);
  h.options.startFails = false;
  h.options.setup = gate();
  const pending = h.controller.play(id);
  assert.equal(h.state().phase, 'playLoading');
  h.controller.setForeground(false);
  await pending;
  assert.equal(h.plays[1].started, false);
  assert.equal(h.permissionChecks(), 0);
  assert.equal(h.archive.list().length, 1);
});
