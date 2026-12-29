// SPDX-License-Identifier: Apache-2.0

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const vm = require('node:vm');

const ts = require(path.join(process.env.DEVECO_SDK_HOME, 'hvigor/hvigor/node_modules/typescript'));
const nativePath = path.join(__dirname, '../entry/src/main/ets/platform/NativeMedia.ets');
const adapter = new vm.Script(ts.transpileModule(fs.readFileSync(nativePath, 'utf8'), {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  fileName: 'NativeMedia.ts'
}).outputText, { filename: nativePath });

const USER = 1;
const BACKGROUND = 2;
const turn = () => new Promise(resolve => setImmediate(resolve));

function gate() {
  let resolve;
  let reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
}

function harness(options = {}) {
  const root = '/private/recordings';
  const names = new Map();
  const calls = [];
  const recorders = [];
  let permissionChecks = 0;
  const timers = new Map();
  let timerId = 0;
  const dirEntries = () => [...names.keys()].map(name => name.slice(root.length + 1));
  const fileIo = {
    OpenMode: { CREATE: 1, READ_WRITE: 2 },
    accessSync: name => name === root || names.has(name),
    listFileSync: () => {
      if (options.listFails) throw new Error('Folder unavailable');
      return dirEntries();
    },
    openSync(name) {
      assert.ok(name.endsWith('.pending'));
      names.set(name, Buffer.alloc(256)); // Zero bytes, never captured or encoded audio.
      calls.push('open');
      return { fd: 4 };
    },
    statSync: name => ({ size: names.get(name).length, isFile: () => true }),
    closeSync: () => calls.push('close fd'),
    fsyncSync: () => calls.push('sync fd'),
    unlinkSync(name) {
      calls.push('unlink');
      if (options.unlinkFails) throw new Error('Cannot unlink pending');
      assert.ok(names.delete(name));
    },
    renameSync(from, to) {
      calls.push('publish');
      assert.ok(!names.has(to));
      names.set(to, names.get(from));
      names.delete(from);
    }
  };

  class FakeRecorder {
    state = 'idle';
    listeners = {};
    on(type, callback) { this.listeners[type] = callback; }
    setState(state, reason = USER) {
      this.state = state;
      this.listeners.stateChange(state, reason);
    }
    async prepare() { this.setState('prepared'); }
    async start() {
      calls.push('start');
      if (options.startGate) return options.startGate.promise;
      this.setState('started');
    }
    async stop() {
      assert.ok(['started', 'paused'].includes(this.state));
      calls.push('stop');
      if (options.stopGate) await options.stopGate.promise;
      if (!options.manualStopEvent) this.setState('stopped');
    }
    async release() {
      assert.notEqual(this.state, 'released');
      calls.push('release');
      if (options.releaseGate) await options.releaseGate.promise;
      if (options.releaseFails) throw new Error('Cannot release');
      if (!options.manualReleaseEvent) this.setState('released');
    }
    error(code = 5400103) { this.listeners.error({ code }); }
  }

  const modules = new Map([
    ['../core/Archive', require('../.test-output/Archive.js')],
    ['../core/Session', require('../.test-output/Session.js')],
    ['@kit.CoreFileKit', { fileIo }],
    ['@kit.MediaKit', { media: {
      CodecMimeType: { AUDIO_AAC: 'aac' },
      ContainerFormatType: { CFT_MPEG_4A: 'm4a' },
      AudioSourceType: { AUDIO_SOURCE_TYPE_MIC: 1 },
      StateChangeReason: { USER, BACKGROUND },
      async createAVRecorder() {
        const recorder = new FakeRecorder();
        recorders.push(recorder);
        return recorder;
      }
    } }],
    ['@kit.AbilityKit', { abilityAccessCtrl: {
      GrantStatus: { PERMISSION_GRANTED: 0 },
      createAtManager: () => ({ async requestPermissionsFromUser() {
        permissionChecks++;
        return { permissions: ['ohos.permission.MICROPHONE'], authResults: [0] };
      } })
    } }]
  ]);
  const exports = {};
  adapter.runInNewContext({
    exports,
    require(module) {
      assert.ok(modules.has(module), `Unexpected adapter dependency: ${module}`);
      return modules.get(module);
    },
    setTimeout(callback) { timers.set(++timerId, callback); return timerId; },
    clearTimeout(id) { timers.delete(id); }
  });
  const controller = exports.createController({ filesDir: '/private' });
  let state;
  controller.observe(value => { state = value; });
  const show = () => { controller.setForeground(true); controller.setPageVisible(true); };
  return { names, calls, recorders, controller, show, state: () => state,
    pending: () => dirEntries().filter(name => name.endsWith('.pending')),
    saved: () => dirEntries().filter(name => name.endsWith('.m4a')),
    createPending: () => names.set(`${root}/.1721000000000-000001.pending`, Buffer.alloc(1)),
    permissionChecks: () => permissionChecks,
    expireTimers: () => [...timers.values()].forEach(callback => callback())
  };
}

for (const order of ['hide before event', 'manual cancel after event']) {
  test(`native started triggers single stop/release while start promise is pending: ${order}`, async () => {
    const options = { startGate: gate(), stopGate: gate(), releaseGate: gate() };
    const h = harness(options);
    h.controller.initialize();
    h.show();
    const start = h.controller.record();
    await turn();
    const recorder = h.recorders[0];
    assert.deepEqual(h.calls, ['open', 'start']);
    let cancel;
    if (order === 'hide before event') {
      h.controller.setForeground(false);
      recorder.setState('started');
    } else {
      recorder.setState('started');
      cancel = h.controller.stop();
    }
    assert.deepEqual(h.calls, ['open', 'start', 'stop']);
    assert.equal(h.state().phase, 'closing');
    recorder.setState('started'); // Duplicate callback must not launch another close.
    h.show();
    await h.controller.record();
    assert.equal(h.recorders.length, 1);
    options.stopGate.resolve();
    await turn();
    assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release']);
    assert.equal(h.pending().length, 1);
    options.releaseGate.resolve();
    await turn();
    await cancel;
    assert.equal(h.state().phase, 'idle');
    assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
    assert.deepEqual(h.pending(), []);
    assert.deepEqual(h.saved(), []);

    // Late rejection from a fully cleaned-up operation must not affect a new one.
    const previousGate = options.startGate;
    options.startGate = undefined;
    await h.controller.record();
    previousGate.reject(new Error('late start rejection'));
    await start;
    assert.equal(h.state().phase, 'recording');
    assert.equal(h.recorders.length, 2);
    await h.controller.stop();
    assert.equal(h.saved().length, 1);
  });
}

test('manual cancellation sees native started property before the callback is delivered', async () => {
  const options = { startGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  const start = h.controller.record();
  await turn();
  h.recorders[0].state = 'started';
  const cancel = h.controller.stop();
  assert.deepEqual(h.calls, ['open', 'start', 'stop']);
  await cancel;
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  assert.equal(h.state().phase, 'idle');
  options.startGate.resolve();
  await start;
  assert.deepEqual(h.saved(), []);
});

for (const state of ['error', 'stopped', 'released']) {
  for (const order of ['after hiding', 'in foreground', 'property before callback', 'callback before property']) {
    test(`native ${state} aborts pending start without waiting: ${order}`, async () => {
      const options = { startGate: gate(), releaseGate: gate() };
      const h = harness(options);
      h.controller.initialize();
      h.show();
      const start = h.controller.record();
      await turn();
      const recorder = h.recorders[0];
      assert.deepEqual(h.calls, ['open', 'start']);
      if (order === 'after hiding') h.controller.setForeground(false);
      if (order === 'property before callback') {
        recorder.state = state;
        h.controller.setForeground(false);
      } else if (order === 'callback before property') {
        h.controller.setForeground(false);
        recorder.listeners.stateChange(state, BACKGROUND);
        recorder.state = state;
      } else {
        recorder.setState(state, BACKGROUND);
      }
      const expected = state === 'released' ? ['open', 'start'] : ['open', 'start', 'release'];
      assert.deepEqual(h.calls, state === 'released' ? [...expected, 'close fd', 'unlink'] : expected);
      assert.deepEqual(h.saved(), []);

      // Repeat and deliver a queued older 'started' notification while cleanup may still be in flight.
      recorder.listeners.stateChange(state, BACKGROUND);
      recorder.listeners.stateChange('started', USER);
      options.releaseGate.resolve();
      await turn();
      assert.deepEqual(h.calls, [...expected, 'close fd', 'unlink']);
      assert.equal(h.state().phase, 'idle');
      assert.deepEqual(h.pending(), []);
      assert.deepEqual(h.saved(), []);

      const previousGate = options.startGate;
      options.startGate = undefined;
      h.show();
      await h.controller.record();
      recorder.listeners.stateChange('error', BACKGROUND);
      if (order === 'in foreground') previousGate.reject(new Error('late start rejection'));
      else previousGate.resolve();
      await start;
      assert.equal(h.state().phase, 'recording');
      assert.equal(h.recorders.length, 2);
      await h.controller.stop();
      assert.equal(h.saved().length, 1);
    });
  }
}

test('native pause during cancelled start stops and releases rather than waiting for start', async () => {
  const options = { startGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  const start = h.controller.record();
  await turn();
  h.controller.setForeground(false);
  h.recorders[0].setState('paused', BACKGROUND);
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  assert.equal(h.state().phase, 'idle');
  options.startGate.resolve();
  await start;
  assert.deepEqual(h.saved(), []);
});

test('release rejection during terminal-start cleanup blocks until retry, without releasing an ended handle twice', async () => {
  const options = { startGate: gate(), releaseGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  const start = h.controller.record();
  await turn();
  const recorder = h.recorders[0];
  h.controller.setForeground(false);
  recorder.setState('error', BACKGROUND);
  options.releaseGate.reject(new Error('release interrupted'));
  await turn();
  assert.equal(h.state().phase, 'blocked');
  assert.equal(h.pending().length, 1);
  assert.deepEqual(h.calls, ['open', 'start', 'release']);
  h.show();
  await h.controller.record();
  assert.equal(h.permissionChecks(), 1);
  recorder.listeners.stateChange('released', BACKGROUND);
  await h.controller.retryCleanup();
  assert.deepEqual(h.calls, ['open', 'start', 'release', 'close fd', 'unlink']);
  assert.equal(h.state().phase, 'idle');
  options.startGate.resolve();
  await start;
  assert.deepEqual(h.saved(), []);
});

test('raw recorder error alone vetoes start without claiming that the recorder has entered a terminal state', async () => {
  const options = { startGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  const start = h.controller.record();
  await turn();
  const recorder = h.recorders[0];
  h.controller.setForeground(false);
  recorder.error();
  await turn();
  assert.equal(recorder.state, 'prepared');
  assert.deepEqual(h.calls, ['open', 'start']);
  assert.equal(h.state().phase, 'starting');

  recorder.setState('started');
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  options.startGate.resolve();
  await start;
  assert.equal(h.state().phase, 'idle');
  assert.deepEqual(h.saved(), []);
});

for (const signal of ['I/O error during stop', 'system stopped', 'I/O error during release', 'system released']) {
  test(`native close does not publish nonempty data after ${signal}`, async () => {
    const options = { stopGate: gate(), releaseGate: gate() };
    const h = harness(options);
    h.controller.initialize();
    h.show();
    await h.controller.record();
    const recorder = h.recorders[0];
    const close = h.controller.stop();
    assert.equal(h.state().phase, 'closing');
    if (signal === 'I/O error during stop') recorder.error();
    if (signal === 'system stopped') recorder.setState('stopped', BACKGROUND);
    options.stopGate.resolve();
    await turn();
    assert.ok(h.calls.includes('release'));
    if (signal === 'I/O error during release') recorder.error();
    if (signal === 'system released') recorder.setState('released', BACKGROUND);
    options.releaseGate.resolve();
    await close;
    assert.equal(h.state().phase, 'idle');
    assert.match(h.state().message, /could not be saved/);
    assert.deepEqual(h.pending(), []);
    assert.deepEqual(h.saved(), []);
    assert.ok(!h.calls.includes('publish'));
  });
}

test('stop rejection still issues release and discards the pending file', async () => {
  const options = { stopGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const close = h.controller.stop();
  options.stopGate.reject(new Error('Native stop I/O error'));
  await close;
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  assert.match(h.state().message, /could not be saved/);
});

test('USER stop and release notification and promise each permit publication only after fd close', async () => {
  const options = { manualStopEvent: true, manualReleaseEvent: true };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const recorder = h.recorders[0];
  const close = h.controller.stop();
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop']);
  recorder.setState('stopped');
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release']);
  assert.deepEqual(h.saved(), []);
  recorder.setState('released');
  await close;
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'sync fd', 'close fd', 'publish']);
  assert.equal(h.saved().length, 1);
});

test('I/O error after release promise but before release notification still wins', async () => {
  const h = harness({ manualReleaseEvent: true });
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const close = h.controller.stop();
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release']);
  h.recorders[0].error();
  h.recorders[0].setState('released');
  await close;
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  assert.match(h.state().message, /could not be saved/);
});

for (const options of [{ manualStopEvent: true }, { manualReleaseEvent: true }]) {
  test(`missing USER ${options.manualStopEvent ? 'stop' : 'release'} notification times out without publishing`, async () => {
    const h = harness(options);
    h.controller.initialize();
    h.show();
    await h.controller.record();
    const close = h.controller.stop();
    await turn();
    h.expireTimers();
    await close;
    assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
    assert.match(h.state().message, /could not be saved/);
  });
}

test('release failure blocks and cleanup retry discards even after successful stop', async () => {
  const options = { releaseFails: true };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  await h.controller.stop();
  assert.equal(h.state().phase, 'blocked');
  assert.equal(h.pending().length, 1);
  await h.controller.record();
  assert.equal(h.permissionChecks(), 1);
  options.releaseFails = false;
  await h.controller.retryCleanup();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'release', 'close fd', 'unlink']);
  assert.equal(h.state().phase, 'idle');
  assert.deepEqual(h.saved(), []);
});

for (const failure of ['unlinkFails', 'listFails']) {
  test(`cold-start cleanup blocks new sessions if ${failure}, then retries without starting audio`, async () => {
    const options = { [failure]: true };
    const h = harness(options);
    h.createPending();
    h.controller.initialize();
    h.show();
    assert.equal(h.state().phase, 'blocked');
    assert.equal(h.pending().length, 1);
    h.controller.refresh();
    assert.match(h.state().message, /Retry cleanup/);
    await h.controller.record();
    assert.equal(h.permissionChecks(), 0);
    await h.controller.retryCleanup();
    assert.equal(h.state().phase, 'blocked');
    options[failure] = false;
    await h.controller.retryCleanup();
    assert.equal(h.state().phase, 'idle');
    assert.deepEqual(h.pending(), []);
    assert.equal(h.permissionChecks(), 0);
    await h.controller.record();
    assert.equal(h.state().phase, 'recording');
    await h.controller.stop();
  });
}
