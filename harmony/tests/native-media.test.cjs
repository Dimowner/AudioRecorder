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
  const players = [];
  let permissionChecks = 0;
  const timers = new Map();
  let timerId = 0;
  const dirEntries = () => [...names.keys()].map(name => name.slice(root.length + 1));
  const fileIo = {
    OpenMode: { CREATE: 1, READ_WRITE: 2, READ_ONLY: 4 },
    accessSync: name => name === root || names.has(name),
    listFileSync: () => {
      if (options.listFails) throw new Error('Folder unavailable');
      return dirEntries();
    },
    openSync(name, mode) {
      if (mode === 4) {
        assert.ok(name.endsWith('.m4a') && names.has(name));
        calls.push('open input');
        return { fd: 5 };
      }
      assert.ok(name.endsWith('.pending'));
      names.set(name, Buffer.alloc(256)); // Zero bytes, never captured or encoded audio.
      calls.push('open');
      return { fd: 4 };
    },
    statSync: name => ({ size: name === 5 ? 128 : names.get(name).length, isFile: () => true }),
    closeSync: file => calls.push(file.fd === 5 ? 'close input' : 'close fd'),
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

  class FakePlayer {
    state = 'idle';
    listeners = {};
    on(type, callback) { this.listeners[type] = callback; }
    setState(state) {
      this.state = state;
      this.listeners.stateChange?.(state, USER);
    }
    set fdSrc(source) {
      assert.equal(source.fd, 5);
      assert.equal(source.offset, 0);
      assert.equal(source.length, 128);
      calls.push('source');
      if (!options.holdSource) this.setState('initialized');
    }
    async prepare() {
      assert.equal(this.state, 'initialized');
      calls.push('prepare player');
      if (options.preparePlayerGate) return options.preparePlayerGate.promise;
      this.setState('prepared');
    }
    async play() {
      assert.equal(this.state, 'prepared');
      calls.push('play');
      if (options.playGate) return options.playGate.promise;
      this.setState('playing');
    }
    async release() {
      calls.push('release player');
      assert.notEqual(this.state, 'released');
      if (options.releasePlayerGate) await options.releasePlayerGate.promise;
      if (options.releasePlayerFails) throw new Error('Cannot release player');
      this.setState('released');
    }
    error() { this.listeners.error({ code: 5400102 }); }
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
      },
      async createAVPlayer() {
        calls.push('create player');
        if (options.createPlayerGate) await options.createPlayerGate.promise;
        const player = new FakePlayer();
        players.push(player);
        return player;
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
  return { names, calls, recorders, players, controller, show, state: () => state,
    pending: () => dirEntries().filter(name => name.endsWith('.pending')),
    saved: () => dirEntries().filter(name => name.endsWith('.m4a')),
    createPending: () => names.set(`${root}/.1721000000000-000001.pending`, Buffer.alloc(1)),
    addFixture() {
      names.set(`${root}/1721000000000-000001__fixture.m4a`, Buffer.alloc(128));
      controller.refresh();
      return state.records[0].id;
    },
    permissionChecks: () => permissionChecks,
    timerCount: () => timers.size,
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

const playCalls = ['create player', 'open input', 'source', 'prepare player', 'play'];
const playClose = ['release player', 'close input'];

for (const trigger of ['hide before event', 'stop after event', 'hide before callback', 'playing not delivered']) {
  test(`hide or stop releases a held native play command: ${trigger}`, async () => {
    const options = { playGate: gate(), releasePlayerGate: gate() };
    const h = harness(options);
    h.controller.initialize();
    const id = h.addFixture();
    h.show();
    const play = h.controller.play(id);
    await turn();
    const player = h.players[0];
    assert.deepEqual(h.calls, playCalls);
    if (trigger === 'stop after event') {
      player.setState('playing');
      assert.equal(h.state().phase, 'playing');
    }
    if (trigger === 'hide before callback') player.state = 'playing';
    const stop = trigger === 'stop after event' ? h.controller.stop() : h.controller.setForeground(false);
    if (trigger === 'hide before event') player.setState('playing');
    assert.equal(h.state().phase, 'closing');
    assert.deepEqual(h.calls, [...playCalls, 'release player']);
    h.show();
    await h.controller.play(id);
    await h.controller.record();
    assert.equal(h.players.length, 1);
    assert.equal(h.permissionChecks(), 0);
    options.releasePlayerGate.resolve();
    await turn();
    await stop;
    assert.equal(h.state().phase, 'idle');
    assert.deepEqual(h.calls, [...playCalls, ...playClose]);
    assert.deepEqual(h.saved(), ['1721000000000-000001__fixture.m4a']);

    const old = options.playGate;
    options.playGate = undefined;
    await h.controller.play(id);
    player.setState('completed');
    player.error();
    old.reject(new Error('late play failure'));
    await play;
    assert.equal(h.state().phase, 'playing');
    await h.controller.stop();
    assert.deepEqual(h.calls, [...playCalls, ...playClose, ...playCalls, ...playClose]);
  });
}

for (const event of ['error', 'paused', 'completed', 'stopped', 'released', 'raw error']) {
  test(`held playback reacts to ${event} without waiting for play()`, async () => {
    const options = { playGate: gate(), releasePlayerGate: gate() };
    const h = harness(options);
    h.controller.initialize();
    const id = h.addFixture();
    h.show();
    const play = h.controller.play(id);
    await turn();
    const player = h.players[0];
    if (event === 'raw error') player.error();
    else player.setState(event);
    if (event === 'released') {
      assert.deepEqual(h.calls, [...playCalls, 'close input']);
    } else {
      assert.deepEqual(h.calls, [...playCalls, 'release player']);
      options.releasePlayerGate.resolve();
    }
    await turn();
    assert.equal(h.state().phase, 'idle');
    assert.equal(h.calls.filter(x => x === 'close input').length, 1);
    options.playGate.resolve();
    await play;
    assert.equal(h.state().phase, 'idle');
    assert.equal(h.permissionChecks(), 0);
  });
}

test('in-flight create stays cancelled, waits for ownership, and never opens a source', async () => {
  const options = { createPlayerGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  const id = h.addFixture();
  h.show();
  const play = h.controller.play(id);
  h.controller.setForeground(false);
  h.show();
  await h.controller.play(id);
  assert.deepEqual(h.calls, ['create player']);
  assert.equal(h.state().phase, 'playLoading');
  options.createPlayerGate.resolve();
  await play;
  assert.deepEqual(h.calls, ['create player', 'release player']);
  assert.equal(h.state().phase, 'idle');
});

for (const trigger of ['stop during source init', 'source timeout', 'hide during prepare', 'error during prepare']) {
  test(`playback setup cleans up without starting audio: ${trigger}`, async () => {
    const duringPrepare = trigger.endsWith('prepare');
    const options = duringPrepare ? { preparePlayerGate: gate() } : { holdSource: true };
    const h = harness(options);
    h.controller.initialize();
    const id = h.addFixture();
    h.show();
    const play = h.controller.play(id);
    await turn();
    const expected = playCalls.slice(0, duringPrepare ? 4 : 3);
    assert.deepEqual(h.calls, expected);
    if (trigger === 'hide during prepare') h.controller.setPageVisible(false);
    if (trigger === 'error during prepare') h.players[0].setState('error');
    if (trigger === 'stop during source init') await h.controller.stop();
    if (trigger === 'source timeout') h.expireTimers();
    await turn();
    assert.deepEqual(h.calls, [...expected, ...playClose]);
    assert.equal(h.timerCount(), 0);
    assert.equal(h.state().phase, 'idle');
    if (duringPrepare) options.preparePlayerGate.resolve();
    else h.players[0].listeners.stateChange('initialized', USER);
    await play;
    assert.deepEqual(h.calls, [...expected, ...playClose]);
  });
}

for (const alreadyReleased of [false, true]) {
  test(`failed playback release blocks until Retry cleanup; previously released=${alreadyReleased}`, async () => {
    const options = { releasePlayerFails: true };
    const h = harness(options);
    h.controller.initialize();
    const id = h.addFixture();
    h.show();
    await h.controller.play(id);
    await h.controller.stop();
    assert.equal(h.state().phase, 'blocked');
    await h.controller.play(id);
    assert.deepEqual(h.calls, [...playCalls, 'release player']);
    options.releasePlayerFails = false;
    if (alreadyReleased) h.players[0].listeners.stateChange('released', USER);
    await h.controller.retryCleanup();
    assert.deepEqual(h.calls, [...playCalls, 'release player', ...(alreadyReleased ? [] : ['release player']), 'close input']);
    assert.equal(h.state().phase, 'idle');
  });
}

test('authoritative player release closes the input even if release() still awaits its result', async () => {
  const options = { releasePlayerGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  const id = h.addFixture();
  h.show();
  await h.controller.play(id);
  const close = h.controller.stop();
  const player = h.players[0];
  player.error();
  await turn();
  assert.deepEqual(h.calls, [...playCalls, 'release player']);
  player.setState('released');
  await close;
  options.releasePlayerGate.reject(new Error('late player release rejection'));
  await turn();
  assert.deepEqual(h.calls, [...playCalls, ...playClose]);
  assert.equal(h.state().phase, 'idle');
});

for (const state of ['error', 'stopped', 'released']) {
  test(`unexpected recorder ${state} while stop is held releases or discards without waiting`, async () => {
    const options = { stopGate: gate(), releaseGate: gate() };
    const h = harness(options);
    h.controller.initialize();
    h.show();
    await h.controller.record();
    const recorder = h.recorders[0];
    h.controller.setForeground(false);
    assert.deepEqual(h.calls, ['open', 'start', 'stop']);
    recorder.setState(state, BACKGROUND);
    await turn();
    const expected = state === 'released' ? ['open', 'start', 'stop'] : ['open', 'start', 'stop', 'release'];
    assert.deepEqual(h.calls, state === 'released' ? [...expected, 'close fd', 'unlink'] : expected);
    if (state !== 'released') {
      assert.equal(h.pending().length, 1);
      options.releaseGate.resolve();
      await turn();
    }
    assert.equal(h.state().phase, 'idle');
    assert.deepEqual(h.pending(), []);
    assert.deepEqual(h.saved(), []);
    recorder.listeners.stateChange(state, BACKGROUND);
    options.stopGate.reject(new Error('late stop rejection'));
    await turn();
    assert.deepEqual(h.calls, [...expected, 'close fd', 'unlink']);
  });
}

test('a raw error while the recorder is still started cannot bypass the held stop command', async () => {
  const options = { stopGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const close = h.controller.stop();
  const recorder = h.recorders[0];
  recorder.error();
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop']);
  assert.equal(h.state().phase, 'closing');
  options.stopGate.resolve();
  await close;
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  assert.deepEqual(h.saved(), []);
});

for (const state of ['error', 'stopped', 'released']) {
  for (const ordering of ['raw callback sees property', 'later state callback follows raw error']) {
    test(`recorder discards during held stop: ${state}, ${ordering}`, async () => {
      const options = { stopGate: gate(), releaseGate: gate() };
      const h = harness(options);
      h.controller.initialize();
      h.show();
      await h.controller.record();
      const recorder = h.recorders[0];
      h.controller.setForeground(false);
      assert.deepEqual(h.calls, ['open', 'start', 'stop']);
      if (ordering === 'raw callback sees property') {
        recorder.state = state;
        await turn();
        assert.deepEqual(h.calls, ['open', 'start', 'stop'], 'property alone emits no signal');
      }
      recorder.error();
      if (ordering === 'later state callback follows raw error') {
        await turn();
        assert.deepEqual(h.calls, ['open', 'start', 'stop']);
        recorder.setState(state, state === 'stopped' ? USER : BACKGROUND);
      }
      await turn();
      const expected = state === 'released' ? ['open', 'start', 'stop'] : ['open', 'start', 'stop', 'release'];
      assert.deepEqual(h.calls, state === 'released' ? [...expected, 'close fd', 'unlink'] : expected);
      if (state !== 'released') {
        assert.equal(h.pending().length, 1);
        options.releaseGate.resolve();
        await turn();
      }
      assert.equal(h.state().phase, 'idle');
      assert.deepEqual(h.saved(), []);
      assert.deepEqual(h.pending(), []);
      recorder.listeners.stateChange(state, BACKGROUND);
      recorder.error();
      options.stopGate.reject(new Error('late stop failure'));
      await turn();
      assert.deepEqual(h.calls, [...expected, 'close fd', 'unlink']);
    });
  }
}

test('USER stopped before an error still proves discard is safe while stop is held', async () => {
  const options = { stopGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const recorder = h.recorders[0];
  const close = h.controller.stop();
  recorder.listeners.stateChange('stopped', USER); // Getter still shows started.
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop']);
  recorder.error();
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  options.stopGate.reject(new Error('late stop failure'));
  await close;
  assert.deepEqual(h.saved(), []);
});

test('raw error with released property alone discards during a held release', async () => {
  const options = { releaseGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const close = h.controller.stop();
  await turn();
  const recorder = h.recorders[0];
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release']);
  recorder.state = 'released';
  recorder.error();
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  options.releaseGate.reject(new Error('late release failure'));
  await close;
  assert.deepEqual(h.saved(), []);
});

test('raw error with error property alone releases during a held start', async () => {
  const options = { startGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  const start = h.controller.record();
  await turn();
  const recorder = h.recorders[0];
  h.controller.setForeground(false);
  recorder.state = 'error';
  recorder.error();
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'release', 'close fd', 'unlink']);
  options.startGate.reject(new Error('late start failure'));
  await start;
  assert.deepEqual(h.saved(), []);
});

test('unexpected released during a held recorder release proves cleanup, never publication', async () => {
  const options = { releaseGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const close = h.controller.stop();
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release']);
  h.recorders[0].setState('error', BACKGROUND);
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release']);
  assert.equal(h.pending().length, 1);
  h.recorders[0].setState('released', BACKGROUND);
  await turn();
  assert.equal(h.state().phase, 'idle');
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  options.releaseGate.reject(new Error('late release rejection'));
  await close;
  assert.deepEqual(h.saved(), []);
});

test('recorder discards an error visible before release even if fault callbacks arrive late', async () => {
  const options = { stopGate: gate(), manualStopEvent: true };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const close = h.controller.stop();
  const recorder = h.recorders[0];
  recorder.setState('stopped', USER);
  recorder.state = 'error'; // The getter updates before either fault callback is dispatched.
  options.stopGate.resolve();
  await close;
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  assert.deepEqual(h.saved(), []);
  assert.deepEqual(h.pending(), []);
  recorder.error();
  recorder.listeners.stateChange('error', BACKGROUND);
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
});

test('matching USER confirmations do not publish before both recorder command promises succeed', async () => {
  const options = { stopGate: gate(), releaseGate: gate(), manualStopEvent: true, manualReleaseEvent: true };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const close = h.controller.stop();
  const recorder = h.recorders[0];
  recorder.setState('stopped', USER);
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop']);
  options.stopGate.resolve();
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release']);
  recorder.setState('released', USER);
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release']);
  assert.deepEqual(h.saved(), []);
  options.releaseGate.resolve();
  await close;
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'sync fd', 'close fd', 'publish']);
  assert.equal(h.saved().length, 1);
});

test('known USER release can bypass a held release result only after a capture error cancels saving', async () => {
  const options = { releaseGate: gate() };
  const h = harness(options);
  h.controller.initialize();
  h.show();
  await h.controller.record();
  const close = h.controller.stop();
  await turn();
  h.recorders[0].setState('released', USER);
  await turn();
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release']);
  h.recorders[0].error();
  await close;
  assert.deepEqual(h.calls, ['open', 'start', 'stop', 'release', 'close fd', 'unlink']);
  options.releaseGate.reject(new Error('late release rejection'));
  await turn();
  assert.deepEqual(h.saved(), []);
});
