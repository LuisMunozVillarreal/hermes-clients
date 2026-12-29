import assert from 'node:assert/strict';
import { chromium } from './driver.mjs';
import { test, before, after } from 'node:test';
import { fileURLToPath } from 'node:url';
import { existsSync, readFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';

let browser;
before(async () => {
  const chrome = execFileSync('sh', ['-c', 'command -v google-chrome || command -v chromium || true'], { encoding: 'utf8' }).trim();
  browser = await chromium.launch({
    executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE || chrome || chromium.executablePath(),
    args: ['--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream'],
  });
});
after(() => browser?.close());

async function fixture(t) {
  const page = await browser.newPage({ viewport: { width: 320, height: 560 } });
  page.setDefaultTimeout(5000);
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  await page.route('**/*', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/') return route.fulfill({ contentType: 'text/html', body: '<main id="compose"></main>' });
    if (!['/composer.css', '/composer.js', '/outbox.js', '/activity.js'].includes(path)) return route.abort();
    const asset = fileURLToPath(new URL(`../../web${path}`, import.meta.url));
    return existsSync(asset) ? route.fulfill({ path: asset }) : route.abort();
  });
  await page.goto('https://clients.test/');
  return page;
}

test('draft and staged File survive reopening, isolated by identity and session', async t => {
  const page = await fixture(t);
  const result = await page.evaluate(async () => {
    const { openOutbox } = await import('/outbox.js');
    let box = await openOutbox('first');
    const file = new File(['bytes'], 'test.txt');
    await box.save(null, { text: 'new chat', files: [{ file, voice: false }] });
    await box.save('null', { text: 'existing chat', files: [] });
    box.close();
    box = await openOutbox('first');
    const draft = await box.load(null);
    const other = await openOutbox('second');
    return [draft.text, draft.files[0].file.name, await draft.files[0].file.text(),
      (await box.load('null')).text, await other.load(null)];
  });
  assert.deepEqual(result, ['new chat', 'test.txt', 'bytes', 'existing chat', undefined]);
});
test('an uncertain send blocks its chat across reload and only explicit retry reuses uploads', async t => {
  const page = await fixture(t);
  const result = await page.evaluate(async () => {
    const { openOutbox } = await import('/outbox.js');
    let box = await openOutbox('me');
    const calls = [];
    const ctx = {
      state: { online: false },
      api: { upload: async (file, voice) => {
        calls.push([file.name, voice]);
        return { id: 'uploaded' };
      } },
      send: async payload => {
        calls.push(payload);
        if (calls.length === 2) throw { uncertain: true, offline: true };
        return { status: 'accepted' };
      },
    };
    const draft = { text: 'first', files: [{ file: new File(['data'], 'mic.webm'), voice: true }], replyTo: '7' };
    await box.save('a', draft);
    await box.enqueue('a', draft, 'steer');
    for (const session of ['a', 'b']) await box.enqueue(session, { text: 'next', files: [] }, 'queue');
    await box.flush(ctx);
    const offline = [calls.length, await box.load('a'), (await box.list()).length];
    await Promise.all([box.flush(Object.assign(ctx, { state: { online: true } })), box.flush(ctx)]);
    box.close();
    box = await openOutbox('me');
    await box.flush(ctx);
    const held = await box.list();
    const before = calls.length;
    await box.resolve(held[0], 'retry');
    await box.flush(ctx);
    return { offline, status: held.map(item => item.status), before, calls, left: await box.list() };
  });
  assert.deepEqual(result.offline, [0, undefined, 3]);
  assert.deepEqual(result.status, ['uncertain', 'queued']);
  assert.equal(result.before, 3);
  const [upload, first, other, retry, next] = result.calls;
  assert.deepEqual(upload, ['mic.webm', true]);
  assert.deepEqual(first, { requestId: first.requestId, session: 'a', text: 'first', mode: 'steer', replyTo: '7', files: ['uploaded'] });
  assert.equal(other.session, 'b');
  assert.notEqual(first.requestId, retry.requestId);
  assert.deepEqual(retry, { ...first, requestId: retry.requestId });
  assert.equal(next.text, 'next');
  assert.deepEqual(result.left, []);
});
test('missed schedule needs approval, known offline preserves ID, stale controls cannot delete retries', async t => {
  const page = await fixture(t);
  const result = await page.evaluate(async () => {
    const { openOutbox } = await import('/outbox.js');
    const box = await openOutbox('me');
    const calls = [];
    const ctx = { state: { online: true }, send: async payload => {
      calls.push(payload);
      if (calls.length === 1) throw { offline: true };
      return { status: 'accepted' };
    } };
    await box.enqueue(null, { text: 'late', files: [] }, 'queue', 1);
    await box.flush(ctx);
    const [item] = await box.list();
    await box.resolve(item, 'retry');
    await box.resolve(item, 'discard');
    await box.flush(ctx);
    await box.flush(ctx);
    return [item.status, calls, await box.list()];
  });
  const [status, calls, left] = result;
  assert.equal(status, 'expired');
  assert.equal(calls.length, 2);
  assert.equal('at' in calls[0], false);
  assert.deepEqual(calls[0], calls[1]);
  assert.deepEqual(left, []);
});
async function mounted(t) {
  const page = await fixture(t);
  return mountFixture(page);
}

async function mountFixture(page) {
  await page.addStyleTag({ url: '/composer.css' });
  await page.evaluate(async () => {
    const { mountComposer } = await import('/composer.js');
    window.calls = [];
    window.uploads = [];
    window.actions = [];
    window.notices = [];
    window.ctx = {
      identity: 'fixture',
      state: { online: false, current: { id: 'a', writable: true }, sessions: [],
        activity: { sessions: { a: { running: true } } } },
      notify: text => notices.push(text),
      subscribe(fn) { window.emit = reason => fn(this.state, reason); return () => {}; },
      send: async payload => { calls.push(payload); return { status: 'accepted' }; },
      action: async payload => { actions.push(payload); return {}; },
      api: { upload: async (file, voice) => {
        uploads.push([file.name, file.size, voice]);
        return { id: file.name };
      } },
      onVoiceSent() { window.voiceSent = true; },
    };
    window.mount = () => { window.cleanup = mountComposer(document.querySelector('#compose'), ctx); };
    window.chat = id => { ctx.state.current = { id, writable: true }; emit('open'); };
    mount();
  });
  await page.waitForSelector('textarea:enabled');
  return page;
}

test('desktop chat aligns the title, controls and footer as the draft grows', async t => {
  const page = await mounted(t);
  const asset = name => readFileSync(new URL(`../../web/${name}`, import.meta.url), 'utf8');
  for (const name of ['workspace', 'navigation', 'transcript', 'titlebar']) {
    await page.addStyleTag({ content: asset(`${name}.css`) });
  }
  // The same assets must not mount native controls in an ordinary browser.
  await page.addScriptTag({ content: asset('titlebar.js') });
  assert.equal(await page.locator('#desktop-titlebar').count(), 0);
  await page.evaluate(html => {
    window.bridgeHost = { customWindowControls: true };
    const desk = new DOMParser().parseFromString(html, 'text/html').getElementById('desk');
    window.bridgeHost = { customWindowControls: false };
    desk.hidden = false;
    document.body.append(desk);
    desk.querySelector('#compose').replaceWith(document.querySelector('#compose'));
    desk.querySelector('.top').hidden = true;
    desk.querySelector('#connection').textContent = 'Connected';
    desk.querySelector('#transcript').innerHTML = '<div class="turn">Text</div>';
    ctx.state.online = true;
    emit('connection');
  }, asset('workspace.html'));
  await page.addScriptTag({ content: asset('titlebar.js').replace("location.protocol === 'bridge:' && window.bridgeHost", 'true') });
  const input = page.locator('textarea');
  for (const width of [900, 1440]) {
    await page.setViewportSize({ width, height: 720 });
    await input.fill(width === 900 ? 'short' : 'one\ntwo\nthree');
    const offsets = await page.evaluate(() => {
      const rect = selector => document.querySelector(selector).getBoundingClientRect();
      const dock = rect('.composer-dock'), footer = rect('.lower'), input = rect('textarea');
      return {
        top: footer.top - dock.top, bottom: footer.bottom - dock.bottom,
        padding: (input.top - dock.top) - (dock.bottom - input.bottom),
        margin: (dock.top - rect('#transcript').bottom) - (innerHeight - dock.bottom),
        title: rect('#desktop-title').left - dock.left,
        ...Object.fromEntries([...document.querySelectorAll('.compose-main > button')].map(button => {
          const box = button.getBoundingClientRect();
          return [button.title, box.top + box.height / 2 - input.top - input.height / 2];
        })),
      };
    });
    for (const [name, delta] of Object.entries(offsets)) assert.ok(Math.abs(delta) < 0.1, `${name}: ${delta}px`);
  }
  assert.equal(await page.locator('#transcript').evaluate(el => getComputedStyle(el).scrollbarWidth), 'thin');
  await selectMode(page, 'Steer');
  await page.locator('.compose-primary').click();
  await page.waitForFunction(() => calls.length === 1);
  assert.equal(await page.evaluate(() => calls[0].mode), 'steer');
  const border = () => page.locator('.composer-dock').evaluate(el => getComputedStyle(el).borderColor);
  await input.evaluate(el => el.blur());
  const idleBorder = await border();
  await input.click();
  assert.equal(await border(), idleBorder);
  assert.equal(await input.evaluate(el => getComputedStyle(el).outlineStyle), 'none');
  await page.keyboard.press('Tab');
  assert.equal(await page.locator('.compose-mic').evaluate(el => el.matches(':focus-visible') && getComputedStyle(el).outlineStyle), 'solid');
});

test('the activity picker stays beside the mic across composer remounts', async t => {
  const page = await mounted(t);
  await page.addStyleTag({ path: fileURLToPath(new URL('../../web/activity.css', import.meta.url)) });
  await page.evaluate(async () => {
    cleanup();
    document.body.insertAdjacentHTML('afterbegin', '<button id="model-effort" hidden></button><div id="activity"></div>');
    window.originalPicker = document.querySelector('#model-effort');
    const { mountActivity } = await import('/activity.js');
    ctx.state.online = true;
    ctx.state.sessions = [ctx.state.current];
    Object.assign(ctx.state.activity.sessions.a, { model: 'long-model-name-'.repeat(10), reasoningEffortWire: 'high' });
    window.connect = () => {
      mount();
      window.removeActivity = mountActivity(document.querySelector('#activity'), ctx);
    };
    connect();
  });
  const picker = page.locator('.compose-main #model-effort:has(+ .compose-mic)');
  assert.ok(await picker.isVisible());
  for (const width of [320, 390, 900]) {
    await page.setViewportSize({ width, height: 560 });
    assert.ok((await page.locator('textarea').boundingBox()).width >= 90);
    assert.ok(await page.locator('#compose').evaluate(el => el.scrollWidth <= el.clientWidth));
    assert.match(await picker.getAttribute('aria-label'), /Reasoning: high/);
    assert.equal(await picker.locator('span').first().isVisible(), width === 900);
    assert.ok(await picker.locator('span').last().evaluate(el => el.scrollWidth <= el.clientWidth));
  }
  assert.match(await picker.innerText(), /high/);
  await page.evaluate(() => { removeActivity(); cleanup(); });
  assert.ok(await page.evaluate(() => originalPicker.isConnected && originalPicker.hidden));
  await page.evaluate(() => connect());
  assert.ok(await picker.evaluate(el => el === originalPicker));
  await picker.click();
  assert.equal(await page.getByLabel('Reasoning level').inputValue(), 'high');
});

const modeButton = page => page.getByRole('button', { name: /When busy/ });
async function selectMode(page, name) {
  await modeButton(page).click();
  assert.equal(await modeButton(page).getAttribute('aria-expanded'), 'true');
  await page.getByRole('menuitemradio', { name, exact: true }).click();
  assert.equal(await modeButton(page).getAttribute('aria-expanded'), 'false');
}

test('busy composer offers an icon menu after Attach and local help on slash', async t => {
  const page = await mounted(t);
  await page.evaluate(() => { ctx.state.online = true; emit('connection'); });
  const mode = modeButton(page);
  assert.ok(await mode.isVisible());
  assert.deepEqual(await page.locator('#compose :is(button,textarea):visible').evaluateAll(
    els => els.map(el => el.placeholder || el.getAttribute('aria-label'))),
  ['Attach files', 'When busy: Queue', 'Message', 'Record voice message', 'Send']);
  assert.equal(await mode.innerText(), '');
  assert.equal(await mode.locator('svg:visible').count(), 1);
  assert.ok((await mode.boundingBox()).width <= 44);
  await mode.press('ArrowDown');
  const menu = page.getByRole('menu', { name: 'When busy' });
  const options = menu.getByRole('menuitemradio');
  assert.deepEqual(await options.allInnerTexts(), ['Queue', 'Steer', 'Interrupt']);
  assert.equal(await options.locator('svg:visible').count(), 3);
  assert.equal(await menu.getByRole('menuitemradio', { checked: true }).innerText(), 'Queue');
  await page.keyboard.press('ArrowUp');
  assert.equal(await page.locator(':focus').innerText(), 'Interrupt');
  await page.keyboard.press('Escape');
  assert.ok(await mode.evaluate(el => el === document.activeElement));
  assert.ok(await menu.isHidden());
  await page.getByPlaceholder('Message').fill('/');
  const help = await page.locator('#compose').innerText();
  for (const name of ['/schedule', '/quickvoice', '/queue', '/steer', '/interrupt']) assert.ok(help.includes(name));
});

test('mobile dock restores per-chat reply and files, then flushes the chosen mode and schedule', async t => {
  const page = await mounted(t);
  const input = page.locator('textarea');
  await input.fill('original');
  await page.evaluate(async () => {
    ctx.reply({ id: 'm1', text: 'reply target' });
    for (const type of ['paste', 'drop']) {
      const data = new DataTransfer();
      data.items.add(new File(['bytes'], type + '.txt'));
      const options = { bubbles: true, cancelable: true, clipboardData: data, dataTransfer: data };
      const event = type === 'paste' ? new ClipboardEvent(type, options) : new DragEvent(type, options);
      document.querySelector('textarea').dispatchEvent(event);
    }
  });
  await page.getByText('drop.txt', { exact: false }).first().waitFor();
  await page.evaluate(() => chat('b'));
  await input.fill('different');
  await page.evaluate(() => chat('a'));
  await page.waitForFunction(() => document.querySelector('textarea').value === 'original');
  await page.getByText('paste.txt', { exact: false }).first().waitFor();
  const delivery = page.locator('[type=datetime-local]');
  await input.fill('/schedule original');
  await input.press('Enter');
  assert.equal(await input.inputValue(), 'original');
  assert.equal(await delivery.evaluate(el => el === document.activeElement), true);
  await delivery.fill('2099-04-01T08:20');
  await page.getByRole('button', { name: 'Clear time' }).click();
  await delivery.waitFor({ state: 'hidden' });
  await input.fill('/schedule');
  await input.press('Enter');
  await delivery.fill('2099-04-01T08:20');
  await input.fill('/interrupt original');
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await input.press('Enter');
  await page.getByText(/Outbox/).first().waitFor();
  assert.equal(await page.evaluate(() => calls.length), 0);
  await page.evaluate(async () => { cleanup(); ctx.state.online = true; mount(); await ctx.flush(); });
  const [calls, uploads, when] = await page.evaluate(() => [window.calls, window.uploads, new Date('2099-04-01T08:20').getTime() / 1000]);
  assert.deepEqual(uploads, [['paste.txt', 5, false], ['drop.txt', 5, false]]);
  assert.deepEqual(calls, [{ requestId: calls[0].requestId, session: 'a', mode: 'interrupt',
    replyTo: 'm1', text: 'original', files: ['paste.txt', 'drop.txt'], at: when }]);
});
test('slash actions never enter the chat queue, even offline', async t => {
  const page = await mounted(t);
  const input = page.locator('textarea');
  await input.fill('/model something');
  await input.press('Enter');
  await page.waitForFunction(() => notices.length || !document.querySelector('textarea').value);
  assert.equal(await input.inputValue(), '/model something');
  await page.evaluate(() => { ctx.state.online = true; emit('connection'); });
  await input.press('Enter');
  await page.waitForFunction(() => !document.querySelector('textarea').value);
  assert.deepEqual(await page.evaluate(() => [actions, calls]), [[{ session: 'a', action: 'command', text: '/model something' }], []]);
});
test('global shortcut stages on release, Cancel discards, and Send now sends only the new recording', async t => {
  const page = await mounted(t);
  await page.locator('textarea').fill('private draft');
  await page.evaluate(() => { ctx.state.online = true; emit('connection'); });
  await page.evaluate(() => ctx.record(true));
  await page.waitForFunction(() => document.querySelector('time')?.textContent === '00:01');
  await page.evaluate(() => ctx.record(false));
  await page.getByText(/voice-.*webm/).first().waitFor();
  assert.deepEqual(await page.evaluate(() => uploads), []);
  await page.evaluate(() => ctx.record(true));
  await page.getByRole('button', { name: 'Cancel' }).click();
  await page.getByRole('button', { name: 'Cancel' }).waitFor({ state: 'hidden' });
  await page.evaluate(() => ctx.record(true));
  await page.waitForFunction(() => document.querySelector('time')?.textContent === '00:01');
  await page.getByRole('button', { name: 'Send now', exact: true }).click();
  await page.waitForFunction(() => window.voiceSent);
  const [sent, files] = await page.evaluate(() => [calls, uploads]);
  assert.equal(files.length, 1);
  assert.ok(files[0][1] > 100 && files[0][2]);
  assert.equal(sent[0].text, '');
  assert.equal(await page.locator('textarea').inputValue(), 'private draft');
  assert.equal(await page.getByText(/voice-.*webm/).count(), 1);
});
test('mic clicks record then send one voice note without touching the draft', async t => {
  const page = await mounted(t);
  await page.evaluate(async () => {
    ctx.state.online = true;
    emit('connection');
    await ctx.compose('personal draft');
    await ctx.reply({ id: 'private' });
    await ctx.attach(new File(['draft'], 'local.txt'));
  });
  const mode = modeButton(page);
  await selectMode(page, 'Interrupt');
  const mic = page.locator('.compose-mic');
  await mic.click();
  await page.waitForSelector('.compose-pause:enabled');
  await page.evaluate(() => ctx.record(false)); // A stray shortcut release must not stage this note.
  await page.waitForFunction(() => document.querySelector('time').textContent === '00:01');
  assert.deepEqual(await page.evaluate(() => [calls, uploads]), [[], []]);
  await page.getByRole('button', { name: 'Send voice message' }).click();
  await page.waitForFunction(() => window.voiceSent);
  await page.evaluate(() => ctx.flush());
  const [sent, files] = await page.evaluate(() => [calls, uploads]);
  assert.equal(files.length, 1);
  assert.ok(files[0][1] > 100 && files[0][2]);
  assert.deepEqual(sent, [{ requestId: sent[0].requestId, session: 'a', mode: 'interrupt', text: '', files: [files[0][0]] }]);
  assert.match(await mode.getAttribute('aria-label'), /Interrupt/);
  await page.evaluate(() => { cleanup(); mount(); });
  await page.getByText('local.txt').waitFor();
  assert.equal(await page.locator('textarea').inputValue(), 'personal draft');
  assert.equal(await page.getByText('Reply to private').count(), 1);
});
test('a turn ending during voice upload downgrades that send to queue', async t => {
  const page = await mounted(t);
  await page.evaluate(() => {
    ctx.state.online = true;
    emit('connection');
    const upload = ctx.api.upload;
    ctx.api.upload = async (...args) => {
      const file = await upload(...args);
      ctx.state.activity.sessions.a.running = false;
      emit('activity');
      return file;
    };
  });
  await selectMode(page, 'Interrupt');
  const mic = page.locator('.compose-mic');
  await mic.click();
  await page.waitForFunction(() => document.querySelector('time').textContent === '00:01');
  await mic.click();
  await page.waitForFunction(() => window.voiceSent);
  assert.deepEqual(await page.evaluate(() => calls.map(c => c.mode)), ['queue']);
});

test('recording controls share the mic row at phone and desktop widths', async t => {
  const page = await mounted(t);
  await page.addStyleTag({ path: fileURLToPath(new URL('../../web/workspace.css', import.meta.url)) });
  await page.evaluate(() => {
    cleanup();
    document.body.insertAdjacentHTML('afterbegin', '<button id="model-effort">long-model-name · high</button>');
    ctx.state.online = true;
    mount();
  });
  const mic = page.locator('.compose-mic');
  await page.locator('textarea').fill('private draft');
  await mic.click();
  await page.waitForSelector('.compose-pause:enabled');
  for (const width of [320, 390, 900]) {
    await page.setViewportSize({ width, height: 560 });
    const bounds = await mic.boundingBox();
    for (const selector of ['time', 'canvas', '.compose-mode', '.compose-pause', '.compose-cancel']) {
      const box = await page.locator(selector).boundingBox();
      assert.ok(box && box.width >= 32 && box.x >= 0 && box.x + box.width <= width, `${selector} at ${width}`);
      assert.ok(Math.abs(box.y + box.height / 2 - bounds.y - bounds.height / 2) < 1, `${selector} wraps at ${width}`);
    }
    assert.ok(await page.locator('#compose').evaluate(el => el.scrollWidth <= el.clientWidth));
    assert.doesNotMatch(await page.locator('#compose').innerText(), /recording/i);
  }
  await modeButton(page).click();
  await page.keyboard.press('Escape');
  await page.getByRole('button', { name: 'Cancel' }).click();
  await page.getByRole('button', { name: 'Record voice message' }).waitFor();
  assert.equal(await page.locator('textarea').inputValue(), 'private draft');
  assert.ok(await page.locator('#model-effort').isVisible());
  assert.deepEqual(await page.evaluate(() => [calls, uploads]), [[], []]);
});

test('live bars track current sound, clear on silence and pause, then recover on resume', async t => {
  const page = await mounted(t);
  await page.setViewportSize({ width: 900, height: 560 });
  await page.evaluate(() => {
    ctx.state.online = true;
    emit('connection');
    const audio = new AudioContext(), sink = audio.createMediaStreamDestination();
    const tone = audio.createOscillator(), gain = audio.createGain();
    window.volume = level => { gain.gain.value = level; };
    volume(0);
    tone.connect(gain).connect(sink);
    tone.start();
    navigator.mediaDevices.getUserMedia = async () => sink.stream;
    const canvas = document.querySelector('.compose-recording canvas');
    const pen = canvas.getContext('2d');
    window.pixels = () => {
      const image = pen.getImageData(0, 0, canvas.width, canvas.height);
      return image.data.filter((v, i) => i % 4 === 3 && v).length;
    };
  });
  const mic = page.locator('.compose-mic');
  await mic.click();
  await page.waitForSelector('.compose-pause:enabled');
  await selectMode(page, 'Steer');
  await page.evaluate(() => volume(.04));
  await page.waitForFunction(() => pixels() > 300, null, { timeout: 1000 });
  const quiet = await page.evaluate(() => pixels());
  await page.evaluate(() => volume(.5));
  await page.waitForFunction(low => pixels() > low * 2, quiet, { timeout: 1000 });
  await page.evaluate(() => volume(0));
  await page.waitForFunction(() => pixels() === 0, null, { timeout: 1000 });
  await page.evaluate(() => volume(.5));
  await page.waitForFunction(low => pixels() > low * 2, quiet);
  await page.getByRole('button', { name: 'Pause' }).click();
  await page.waitForFunction(() => pixels() === 0, null, { timeout: 1000 });
  await page.getByRole('button', { name: 'Resume' }).click();
  await page.waitForFunction(low => pixels() > low * 2, quiet);
  await mic.click();
  await page.waitForFunction(() => window.voiceSent);
  assert.deepEqual(await page.evaluate(() => [calls.map(c => c.mode), uploads.length]), [['steer'], 1]);
});

test('keyboard controls pause, resume and cancel the live recorder', async t => {
  const page = await mounted(t);
  await page.evaluate(() => {
    const start = MediaRecorder.prototype.start;
    MediaRecorder.prototype.start = function (...args) {
      window.recorder = this;
      return start.apply(this, args);
    };
    ctx.state.online = true;
    emit('connection');
  });
  await page.getByRole('button', { name: 'Record voice message' }).press('Space');
  await page.waitForSelector('.compose-pause:enabled');
  const pause = page.getByRole('button', { name: 'Pause', exact: true });
  assert.ok(await pause.isVisible());
  await pause.press('Enter');
  assert.equal(await page.evaluate(() => recorder.state), 'paused');
  await page.getByRole('button', { name: 'Resume' }).press('Space');
  assert.equal(await page.evaluate(() => recorder.state), 'recording');
  await page.waitForFunction(() => document.querySelector('time').textContent === '00:01');
  await pause.press('Space');
  await page.getByRole('button', { name: 'Cancel' }).press('Enter');
  await page.getByRole('button', { name: 'Record voice message' }).waitFor();
  assert.deepEqual(await page.evaluate(() => [recorder.state, recorder.stream.getTracks()[0].readyState, calls, uploads]),
    ['inactive', 'ended', [], []]);
  assert.equal(await page.locator('.compose-chip').count(), 0);
});
test('idle delivery selection survives reload and stays local to the account', async t => {
  const page = await mounted(t);
  await page.evaluate(() => { ctx.state.activity.sessions.a.running = false; emit('activity'); });
  await selectMode(page, 'Interrupt');
  assert.match(await modeButton(page).getAttribute('aria-label'), /Interrupt/);
  await page.reload();
  await mountFixture(page);
  assert.match(await modeButton(page).getAttribute('aria-label'), /Interrupt/);
  await page.evaluate(() => { cleanup(); ctx.identity = 'second'; mount(); });
  assert.match(await modeButton(page).getAttribute('aria-label'), /Queue/);
  await selectMode(page, 'Steer');
  await page.evaluate(() => { cleanup(); ctx.identity = 'fixture'; mount(); });
  assert.match(await modeButton(page).getAttribute('aria-label'), /Interrupt/);
});

test('busy delivery sticks across sends, chats and turns with one-off slash overrides', async t => {
  const page = await mounted(t);
  const mode = modeButton(page);
  assert.ok(await mode.isVisible());
  await page.evaluate(() => {
    ctx.state.online = true;
    ctx.state.activity.sessions.b = { running: true };
    emit('connection');
  });
  const input = page.locator('textarea');
  async function submit(text) {
    await input.fill(text);
    await input.press('Enter');
    await page.waitForSelector('textarea:enabled');
    // The draft unlocks at enqueue. Finish dispatch before changing the simulated turn.
    await page.evaluate(() => ctx.flush());
  }
  await selectMode(page, 'Steer');
  await submit('adjust');
  assert.match(await mode.getAttribute('aria-label'), /Steer/);
  await submit('/interrupt');
  assert.match(await mode.getAttribute('aria-label'), /Interrupt/);
  await page.evaluate(() => chat('b'));
  await submit('other chat');
  await page.evaluate(() => { ctx.state.activity.sessions.b.running = false; emit('activity'); });
  assert.match(await mode.getAttribute('aria-label'), /Interrupt/);
  const path = mode.locator('path');
  const prior = await path.getAttribute('d');
  await mode.click();
  assert.equal(await page.getByRole('menu').innerText(), 'Queue\nSteer\nInterrupt');
  await page.getByRole('menuitemradio', { name: 'Steer' }).click();
  assert.notEqual(await path.getAttribute('d'), prior);
  assert.match(await mode.getAttribute('aria-label'), /Steer/);
  await submit('send while idle');
  const attach = await page.locator('.compose-add').boundingBox();
  const idle = await mode.boundingBox();
  assert.ok(idle.x >= attach.x + attach.width && Math.abs(idle.y - attach.y) < 1);
  await page.evaluate(() => { ctx.state.activity.sessions.b.running = true; emit('activity'); });
  assert.match(await mode.getAttribute('aria-label'), /Steer/);
  await selectMode(page, 'Interrupt');
  await submit('stop');
  await page.evaluate(() => { ctx.state.activity.sessions.b.started = 1; emit('activity'); });
  await page.evaluate(() => { ctx.state.activity.sessions.b.started = 2; emit('activity'); });
  await submit('new turn');
  await submit('/steer refocus');
  assert.match(await mode.getAttribute('aria-label'), /Interrupt/);
  await page.evaluate(() => ctx.flush());
  assert.deepEqual(await page.evaluate(() => calls.map(c => [c.session, c.mode, c.text])), [
    ['a', 'steer', 'adjust'], ['b', 'interrupt', 'other chat'], ['b', 'queue', 'send while idle'],
    ['b', 'interrupt', 'stop'], ['b', 'interrupt', 'new turn'], ['b', 'steer', 'refocus'],
  ]);
});
test('an interrupted recording returns as an unsent draft, never an automatic send', async t => {
  const page = await mounted(t);
  await page.evaluate(() => ctx.quickVoice());
  await page.waitForTimeout(1200);
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide')));
  await page.getByText(/voice-.*webm/).first().waitFor({ timeout: 3000 });
  await page.evaluate(() => { cleanup(); mount(); });
  await page.getByText(/voice-.*webm/).first().waitFor({ timeout: 3000 });
  assert.deepEqual(await page.evaluate(() => [calls, uploads]), [[], []]);
});
test('quick voice waits through silence, detects sound then sends once after the saved delay', async t => {
  const page = await mounted(t);
  assert.equal(await page.locator('#compose input[type=number]').count(), 0);
  await page.evaluate(async () => {
    const { openOutbox } = await import('/outbox.js');
    const settings = await openOutbox(ctx.identity);
    await settings.setSilence(1);
    settings.close();
    ctx.state.online = true;
    window.audio = new AudioContext();
    window.sink = audio.createMediaStreamDestination();
    navigator.mediaDevices.getUserMedia = async () => sink.stream;
    window.haptics = [];
    navigator.vibrate = ms => haptics.push(ms);
  });
  await page.waitForSelector('textarea:enabled');
  await page.locator('textarea').fill('/quickvoice');
  await page.locator('textarea').press('Enter');
  assert.equal(await page.locator('textarea').inputValue(), '');
  assert.deepEqual(await page.evaluate(() => actions), []);
  await page.getByText('Auto-send after 1 s of silence').waitFor();
  await page.waitForFunction(() => document.querySelector('time')?.textContent === '00:02');
  assert.equal(await page.evaluate(() => calls.length), 0);
  await page.evaluate(() => {
    const tone = audio.createOscillator();
    tone.connect(sink);
    tone.start();
    tone.stop(audio.currentTime + 0.5);
  });
  await page.waitForFunction(() => window.voiceSent);
  assert.deepEqual(await page.evaluate(() => [haptics.length, calls.length, uploads.length,
    sink.stream.getTracks()[0].readyState]), [1, 1, 1, 'ended']);
});
test('ordinary receipts are silent and scheduled delivery still notifies unless the session warned', async t => {
  const page = await mounted(t);
  await page.evaluate(() => {
    ctx.state.online = true;
    ctx.send = async payload => {
      calls.push(payload);
      return payload.text === 'warn' ? { status: 'scheduled', warning: 'Already notified' } : { status: payload.text };
    };
    emit('connection');
  });
  const input = page.locator('textarea');
  for (const status of ['queued', 'accepted', 'completed', 'scheduled', 'warn']) {
    await input.fill(status);
    await input.press('Enter');
    await page.waitForSelector('textarea:enabled');
  }
  await page.evaluate(() => ctx.flush());
  assert.deepEqual(await page.evaluate(() => [calls.length, notices]), [5, ['Scheduled']]);
});
test('normal online uploads and sends never reveal the outbox, failures still need review', async t => {
  const page = await mounted(t);
  const input = page.locator('textarea');
  await page.evaluate(async () => {
    ctx.state.online = true;
    await ctx.flush();
    window.revealed = false;
    const details = document.querySelector('#compose details');
    new MutationObserver(() => { if (!details.hidden) window.revealed = true; })
      .observe(details, { attributes: true, attributeFilter: ['hidden'] });
    await ctx.attach(new File(['data'], 'file.txt'));
  });
  await input.fill('ordinary');
  await input.press('Enter');
  await page.waitForSelector('textarea:enabled');
  await page.evaluate(() => ctx.flush());
  assert.deepEqual(await page.evaluate(() => [uploads.length, calls.length, revealed]), [1, 1, false]);
  await page.evaluate(() => { ctx.send = async () => { throw new Error('rejected'); }; });
  await input.fill('failed message');
  await input.press('Enter');
  await page.getByText(/Review needed/).click();
  await page.getByText(/failed · failed message/).waitFor();
});
test('failed storage notifies outside the dock and leaves the draft unsent', async t => {
  const page = await mounted(t);
  await page.locator('textarea').fill('keep me');
  await page.evaluate(() => {
    ctx.notify = (text, error) => notices.push([text, error]);
    IDBObjectStore.prototype.add = () => { throw new DOMException('test', 'QuotaExceededError'); };
    ctx.state.online = true;
    emit('connection');
  });
  await page.locator('textarea').press('Enter');
  await page.waitForSelector('textarea:enabled');
  await page.evaluate(() => emit('activity'));
  assert.deepEqual(await page.evaluate(() => notices), [['Local storage failed. Check the outbox before resending.', true]]);
  assert.doesNotMatch(await page.locator('#compose').innerText(), /storage/i);
  assert.equal(await page.locator('textarea').inputValue(), 'keep me');
  assert.deepEqual(await page.evaluate(() => calls), []);
});
test('a queued message is visible during a slow send and uncertain delivery requires confirmation', async t => {
  const page = await mounted(t);
  const input = page.locator('textarea');
  await page.evaluate(() => {
    ctx.state.online = true;
    ctx.send = async payload => {
      calls.push(payload);
      if (calls.length === 1) await new Promise((_, reject) => {
        window.rejectSend = () => reject({ uncertain: true });
      });
      return { status: 'accepted' };
    };
    emit('connection');
  });
  await input.fill('initial');
  await input.press('Enter');
  await page.waitForFunction(() => !!window.rejectSend);
  await input.fill('later');
  await input.press('Enter');
  await page.waitForSelector('textarea:enabled');
  await page.locator('summary').click();
  await page.getByText(/queued.*later/).waitFor({ timeout: 1500 });
  await page.evaluate(() => rejectSend());
  await page.getByText(/Delivery uncertain/).waitFor();
  await page.evaluate(() => ctx.flush());
  await page.getByRole('button', { name: 'Retry', exact: true }).click();
  assert.equal(await page.evaluate(() => calls.length), 1);
  await page.getByRole('button', { name: 'Send again anyway' }).click();
  await page.waitForFunction(() => calls.length === 3);
  assert.deepEqual(await page.evaluate(() => calls.map(c => c.text)), ['initial', 'initial', 'later']);
});
test('rejects excess attachments before uploads or outbox commitment', async t => {
  const page = await mounted(t);
  await page.evaluate(async () => {
    ctx.state.online = true;
    emit('connection');
    for (let i = 0; i < 17; i++) await ctx.attach(new File(['data'], `${i}.txt`));
  });
  await page.locator('textarea').fill('check files');
  await page.locator('textarea').press('Enter');
  await page.waitForFunction(() => notices.length || !document.querySelector('textarea').value);
  assert.equal(await page.locator('textarea').inputValue(), 'check files');
  assert.deepEqual(await page.evaluate(() => [uploads.length, calls.length]), [0, 0]);
});
test('busy mobile dock leaves room for the transcript and cancels late mic permission on navigation', async t => {
  const page = await mounted(t);
  await page.evaluate(() => {
    ctx.state.online = true;
    emit('connection');
  });
  const bounds = await page.locator('#compose').boundingBox();
  assert.ok(bounds.height <= 120, `Dock height: ${bounds.height}`);
  const textbox = await page.locator('textarea').boundingBox();
  assert.ok(bounds.y + bounds.height - textbox.y - textbox.height >= 12, 'space below textbox');
  await page.evaluate(async () => {
    window.audio = new AudioContext();
    window.sink = audio.createMediaStreamDestination();
    navigator.mediaDevices.getUserMedia = () => new Promise(resolve => { window.allow = () => resolve(sink.stream); });
    const pending = ctx.record(true);
    chat('b');
    allow();
    await pending;
  });
  assert.equal(await page.evaluate(() => sink.stream.getTracks()[0].readyState), 'ended');
  assert.deepEqual(await page.evaluate(() => [calls, uploads]), [[], []]);
});
test('unknown receipts require review, and a host hook failure cannot stall later sends', async t => {
  const page = await mounted(t);
  const input = page.locator('textarea');
  await page.evaluate(() => {
    ctx.send = async payload => { calls.push(payload); return { status: payload.text === 'first' ? 'unknown' : 'accepted' }; };
    ctx.onVoiceSent = () => { throw new Error('host unavailable'); };
  });
  for (const text of ['first', 'second', 'third']) {
    await input.fill(text);
    if (text === 'second') await page.evaluate(() => ctx.attach(new File(['voice'], 'mic.webm'), true));
    await input.press('Enter');
    await page.waitForSelector('textarea:enabled');
  }
  await page.evaluate(async () => { ctx.state.online = true; await ctx.flush(); });
  assert.deepEqual(await page.evaluate(() => calls.map(c => c.text)), ['first']);
  await page.locator('summary').click();
  await page.getByText(/Delivery uncertain/).waitFor();
  await page.getByRole('button', { name: 'Discard' }).first().click();
  await page.waitForFunction(() => calls.length === 3);
  await page.locator('summary').waitFor({ state: 'hidden' });
});