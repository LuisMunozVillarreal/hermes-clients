import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, rmSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const { chromium } = createRequire(import.meta.url)('playwright-core');
const web = name => fileURLToPath(new URL(`../web/${name}`, import.meta.url));

test('continuous voice captures ordered clips during a pending send and flushes on stop', { timeout: 35000 }, async t => {
  const dir = mkdtempSync(join(tmpdir(), 'coordinator-voice-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const wav = join(dir, 'mic.wav');
  // Leave headroom beyond the four-second gate. Stop during the last tone.
  const signal = ['between(t,0.5,1.5)*sin(2*PI*440*t)',
    'between(t,6.5,7.5)*sin(2*PI*660*t)', 'gte(t,12.5)*sin(2*PI*880*t)'].join('+');
  execFileSync('ffmpeg', ['-loglevel', 'error', '-f', 'lavfi', '-i',
    `aevalsrc='0.5*(${signal})':s=48000:d=20`, '-c:a', 'pcm_s16le', wav]);
  const executablePath = [process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE, process.env.CHROME_BIN,
    '/usr/bin/google-chrome', '/usr/bin/chromium', chromium.executablePath()].find(path => path && existsSync(path));
  const browser = await chromium.launch({ executablePath, args: [
    '--use-fake-device-for-media-stream', `--use-file-for-fake-audio-capture=${wav}%noloop`,
  ] });
  t.after(() => browser.close());
  const page = await browser.newPage({ permissions: ['microphone'], offline: true });
  await page.route('**/*', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/') return route.fulfill({ contentType: 'text/html', body: '<!doctype html>' });
    if (['/coordinator-voice.js', '/composer.js', '/outbox.js'].includes(path)) {
      return route.fulfill({ path: web(path.slice(1)) });
    }
    return route.abort();
  });
  await page.goto('https://test.invalid/');
  await page.evaluate(async () => {
    const { voice } = await import('/coordinator-voice.js');
    window.files = [];
    window.states = [];
    window.recorders = [];
    // Observe native chunks without replacing the recorder or advancing its clock.
    const start = MediaRecorder.prototype.start;
    MediaRecorder.prototype.start = function (...args) {
      const entry = { recorder: this, chunks: 0 };
      recorders.push(entry);
      this.addEventListener('dataavailable', () => entry.chunks++);
      return start.apply(this, args);
    };
    const blocked = new Promise(resolve => { window.release = resolve; });
    window.capture = voice({
      onState: state => states.push(state),
      onSegment(file) {
        files.push(file);
        if (files.length === 1) return blocked;
      },
    });
    await capture.start();
  });
  await page.waitForFunction(() => recorders[2]?.chunks >= 2, null, { timeout: 22000 });
  assert.deepEqual(await page.evaluate(() => ({
    sends: files.length, recording: recorders.map(({ recorder }) => recorder.state),
  })), { sends: 1, recording: ['inactive', 'inactive', 'recording'] });
  const stopped = await page.evaluate(async () => {
    const final = recorders.at(-1).recorder;
    const finalized = new Promise(resolve => final.addEventListener('stop', resolve, { once: true }));
    let drainedEarly = false;
    window.drained = capture.stop().then(() => { drainedEarly = true; });
    await finalized;
    const tracks = recorders.flatMap(({ recorder }) => recorder.stream.getAudioTracks());
    return { state: states.at(-1), tracks: tracks.map(track => track.readyState), sends: files.length, drainedEarly };
  });
  assert.deepEqual(stopped, { state: 'Stopped', tracks: ['ended', 'ended', 'ended'], sends: 1, drainedEarly: false });
  const frequencies = await page.evaluate(async () => {
    release();
    await drained;
    const decoder = new OfflineAudioContext(1, 1, 48000);
    return Promise.all(files.map(async file => {
      const audio = await decoder.decodeAudioData(await file.arrayBuffer());
      const samples = audio.getChannelData(0);
      // Count positive crossings over 200 ms of sound, ignoring leading silence.
      const onset = samples.findIndex(sample => Math.abs(sample) > 0.05);
      const end = onset + audio.sampleRate / 5;
      if (onset < 0 || end > samples.length) throw new Error('Missing or truncated tone');
      let cycles = 0;
      for (let i = onset + 1; i < end; i++) {
        if (samples[i - 1] <= 0 && samples[i] > 0) cycles++;
      }
      return cycles * 5;
    }));
  });
  assert.equal(frequencies.length, 3);
  for (const [i, expected] of [440, 660, 880].entries()) {
    assert.ok(Math.abs(frequencies[i] - expected) <= 15, `clip ${i}: ${frequencies[i]} Hz, expected ${expected} Hz`);
  }
});
