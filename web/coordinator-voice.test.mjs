import assert from 'node:assert/strict';
import { test } from 'node:test';
import { setImmediate } from 'node:timers/promises';
import { voice } from './coordinator-voice.js';

function microphone(t, send, permission) {
  const files = [], states = [], recorders = [], contexts = [];
  const track = { stop: t.mock.fn() };
  const stream = { getTracks: () => [track] };
  const getUserMedia = t.mock.fn(async () => { await permission; return stream; });
  let now = 0, level = 0, tick;
  function advance(ms, rms = 0) {
    level = rms;
    for (let i = 0; i < ms; i += 50) { now += 50; tick?.(); }
  }
  class AudioContext {
    state = 'running';
    constructor() { contexts.push(this); }
    async resume() {}
    async close() { this.state = 'closed'; }
    createAnalyser() { return { getFloatTimeDomainData: samples => samples.fill(level) }; }
    createMediaStreamSource() { return { connect() {}, disconnect() {} }; }
  }
  class MediaRecorder {
    mimeType = 'audio/ogg;codecs=opus';
    id = recorders.push(this);
    start() { this.state = 'recording'; }
    stop() {
      this.state = 'inactive';
      queueMicrotask(() => {
        this.ondataavailable?.({ data: new Blob([String(this.id)]) });
        this.onstop?.();
      });
    }
  }
  const globals = {
    navigator: { mediaDevices: { getUserMedia } }, AudioContext, MediaRecorder,
    performance: { now: () => now },
    setInterval(fn, ms) { assert.equal(ms, 50); tick = fn; return fn; },
    clearInterval(fn) { if (fn === tick) tick = undefined; },
  };
  for (const [key, value] of Object.entries(globals)) {
    const original = Object.getOwnPropertyDescriptor(globalThis, key);
    Object.defineProperty(globalThis, key, { value, configurable: true });
    t.after(() => original ? Object.defineProperty(globalThis, key, original) : delete globalThis[key]);
  }
  const mic = voice({
    onSegment: async file => { files.push(file); await send?.(file); },
    onState: text => states.push(text),
  });
  function released() {
    assert.equal(tick, undefined);
    assert.equal(track.stop.mock.callCount(), 1);
    assert.ok(contexts.every(c => c.state === 'closed'));
    assert.ok(recorders.every(r => r.state === 'inactive'));
  }
  return { ...mic, advance, states, files, recorders, getUserMedia, released, track };
}

test('opt-in recording ignores silence and clicks, then waits four seconds after the last sound', async t => {
  const mic = microphone(t);
  assert.equal(mic.getUserMedia.mock.callCount(), 0);
  await mic.start();
  mic.advance(50, 0.5);
  mic.advance(8000);
  mic.advance(250, 0.2);
  mic.advance(3000);
  mic.advance(50, 0.1);
  mic.advance(3950);
  await setImmediate();
  assert.equal(mic.files.length, 0);
  mic.advance(50);
  await setImmediate();
  assert.equal(mic.files.length, 1);
  assert.match(mic.files[0].name, /[.]ogg$/);
  assert.equal(mic.files[0].type, 'audio/ogg;codecs=opus');
  mic.advance(30000);
  await mic.stop();
  mic.released();
  assert.equal(mic.files.length, 1);
});

test('captures during a slow send and drains speech in order on explicit stop', async t => {
  const first = Promise.withResolvers();
  const mic = microphone(t, () => mic.files.length === 1 ? first.promise : undefined);
  await mic.start();
  for (let i = 0; i < 2; i++) {
    mic.advance(250, 0.2);
    mic.advance(4000);
    await setImmediate();
    assert.equal(mic.files.length, 1);
    assert.equal(mic.recorders.at(-1).state, 'recording');
  }
  mic.advance(250, 0.2);
  const done = mic.stop();
  mic.released();
  first.reject(new Error('offline'));
  await done;
  assert.deepEqual(await Promise.all(mic.files.map(file => file.text())), ['1', '2', '3']);
});

test('stop during permission acquisition releases the late stream without recording', async t => {
  const permission = Promise.withResolvers();
  const mic = microphone(t, undefined, permission.promise);
  const starting = mic.start();
  await setImmediate();
  await mic.start();
  assert.equal(mic.getUserMedia.mock.callCount(), 1);
  await mic.stop();
  permission.resolve();
  await starting;
  assert.equal(mic.recorders.length, 0);
  mic.released();
  assert.equal(mic.states.at(-1), 'Stopped');
});

test('idle capture bounds leading silence and releases resources on device loss', async t => {
  const mic = microphone(t);
  await mic.start();
  mic.advance(30000);
  assert.ok(mic.recorders.length > 1);
  mic.track.onended();
  await mic.stop();
  mic.released();
  assert.equal(mic.files.length, 0);
  assert.match(mic.states.at(-1), /microphone/i);
});

test('recorder failure stops capture without uploading a damaged segment', async t => {
  const mic = microphone(t);
  await mic.start();
  mic.advance(250, 0.2);
  mic.recorders[0].onerror();
  mic.released();
  await mic.stop();
  assert.equal(mic.files.length, 0);
  assert.match(mic.states.at(-1), /failed/i);
});
