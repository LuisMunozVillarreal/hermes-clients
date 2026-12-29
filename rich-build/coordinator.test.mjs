import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { existsSync } from 'node:fs';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

const { chromium } = createRequire(import.meta.url)('playwright-core');
const web = name => fileURLToPath(new URL(`../web/${name}`, import.meta.url));
let browser;
before(async () => {
  const executablePath = [process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE, process.env.CHROME_BIN,
    '/usr/bin/google-chrome', '/usr/bin/chromium', chromium.executablePath()].find(path => path && existsSync(path));
  browser = await chromium.launch({ executablePath });
});
after(() => browser?.close());

async function fixture(t) {
  const page = await browser.newPage({ viewport: { width: 1024, height: 650 } });
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  page.setDefaultTimeout(2000);
  await page.route('https://test.invalid/**', route => route.request().url().endsWith('/')
    ? route.fulfill({ contentType: 'text/html', body: '<!doctype html><div id="root" style="height:100vh"></div>' })
    : route.fulfill({ path: web('coordinator.js') }));
  await page.goto('https://test.invalid/');
  for (const name of ['workspace.css', 'coordinator.css']) await page.addStyleTag({ path: web(name) });
  await page.clock.install();
  await page.evaluate(async () => {
    const { mountCoordinator } = await import('/coordinator.js');
    window.calls = [];
    window.data = { topics: [{ id: 7, title: 'Check build', status: 'running', task_id: 't1', worker: 'Ada',
      version: 3, state: 'unread', text: '<img> pending', updates: [], history: [{ version: 2, text: 'Queued' }] }],
      messages: [{ id: 11, topic: null, role: 'system', text: 'Check access' }] };
    window.api = {
      get: async path => { calls.push(path); return structuredClone(data); },
      post: async (path, body) => {
        calls.push([path, body]);
        if (['reading', 'read'].includes(body.action)) data.topics[0].state = body.action;
        return structuredClone(data);
      },
      upload: async (file, audio) => { calls.push([file.name, audio]); return { id: 'clip' }; },
    };
    window.cleanup = mountCoordinator({ root: document.querySelector('#root'), api, voice(callbacks) {
      window.callbacks = callbacks;
      return { start() { callbacks.onState('Listening'); }, stop() { calls.push('stop'); } };
    } });
  });
  await page.locator('article').first().waitFor();
  return page;
}

const button = (page, name) => page.getByRole('button', { name, exact: true });

test('polls append updates without replacing the pinned card or closing history', async t => {
  const page = await fixture(t);
  assert.match(await page.locator('aside').innerText(), /Ada/);
  assert.match(await page.locator('aside').innerText(), /Check access/);
  assert.match(await page.locator('article').innerText(), /#7.*Check build/s);
  assert.equal(await page.locator('img').count(), 0);
  await button(page, 'Pin for reading').click();
  await page.locator('summary').click();
  await page.evaluate(() => {
    window.card = document.querySelector('article');
    data.topics[0].updates.push({ id: 4, text: 'New result' });
  });
  await page.clock.fastForward(6000);
  await page.getByText('New result', { exact: true }).waitFor();
  assert.ok(await page.evaluate(() => card.isConnected && card.querySelector('details').open));
  assert.match(await page.locator('article').innerText(), /<img> pending/);
  await button(page, 'Mark read').click();
  assert.deepEqual(await page.evaluate(() => calls.filter(Array.isArray).map(([path, b]) => [path,b.action,b.topic,b.version])),
    [['/coordinator','reading',7,3], ['/coordinator','read',7,3]]);
});

test('sends numbered topic steering, general messages and new work with explicit run intent', async t => {
  const page = await fixture(t);
  assert.match(await page.getByRole('log').innerText(), /#11 system/);
  const input = page.getByRole('textbox');
  await button(page, 'Steer').click();
  await input.fill('Check logs');
  await button(page, 'Send').click();
  const target = page.getByLabel('Destination');
  await target.selectOption('global');
  await input.fill('Status?');
  await input.press('Enter');
  await target.selectOption('create');
  await input.fill('Test deployment');
  await page.getByLabel('Start immediately').check();
  await button(page, 'Create topic').click();
  assert.deepEqual(await page.evaluate(() => calls.filter(Array.isArray).map(([, b]) => b)), [
    { action: 'message', topic: 7, version: 3, text: 'Check logs', run: false },
    { action: 'message', topic: null, version: 0, text: 'Status?', run: false },
    { action: 'create', topic: null, version: 0, text: 'Test deployment', run: true },
  ]);
});

test('sends voice segments to the selected topic and stops polling and recording on cleanup', async t => {
  const page = await fixture(t);
  await button(page, 'Steer').click();
  await button(page, 'Send as I speak').click();
  await page.getByText('Listening', { exact: true }).waitFor();
  await page.evaluate(async () => {
    await callbacks.onSegment(new File(['sample'], 'voice.webm'));
    cleanup();
  });
  await page.clock.fastForward(12000);
  assert.deepEqual(await page.evaluate(() => calls), ['/coordinator', ['voice.webm', true],
    ['/coordinator', { action: 'message', topic: 7, version: 3, text: '', run: false, audio: 'clip' }], 'stop']);
  assert.equal(await page.locator('#root > *').count(), 0);
});

test('keeps the visible topic in place when earlier cards grow and starts an unassigned topic', async t => {
  const page = await fixture(t);
  await page.evaluate(() => {
    for (let id = 8; id <= 14; id++) data.topics.push({ ...data.topics[0], id, title: `Plan ${id}`, task_id: `t${id}`, status: 'triage' });
  });
  await page.clock.fastForward(5000);
  const card = page.locator('article').filter({ hasText: 'Plan 10' });
  const before = await card.evaluate(el => {
    el.scrollIntoView({ block: 'start' });
    return el.getBoundingClientRect().top;
  });
  await page.evaluate(() => { data.topics[0].text = 'New report\n'.repeat(30); });
  await page.clock.fastForward(5000);
  await page.getByText(/New report/).waitFor();
  const after = await card.evaluate(el => el.getBoundingClientRect().top);
  assert.ok(Math.abs(after - before) < 1, `Topic moved from ${before} to ${after}`);
  await button(card, 'Start').click();
  assert.deepEqual(await page.evaluate(() => calls.at(-1)),
    ['/coordinator', { action: 'start', topic: 10, version: 3, text: '', run: false }]);
});

test('a late poll cannot undo a read, and failed posts retain the draft', async t => {
  const page = await fixture(t);
  await page.evaluate(() => {
    const old = structuredClone(data);
    api.get = () => new Promise(resolve => { window.reply = () => resolve(old); });
  });
  await page.clock.fastForward(5000);
  await button(page, 'Mark read').click();
  await page.evaluate(() => { reply(); api.post = async () => { throw Error('Offline'); }; });
  assert.match(await page.locator('article').innerText(), /v3 · Read/);
  const input = page.getByRole('textbox');
  await input.fill('Keep me');
  await button(page, 'Send').click();
  await page.getByText('Offline').waitFor();
  assert.equal(await input.inputValue(), 'Keep me');
});

async function workers(t) {
  const page = await fixture(t);
  await page.evaluate(() => {
    data.topics[0].sessions = [{ id: 'opaque-A', active: true }, { id: 'opaque-B', active: false }];
    data.topics[0].delivery = 'Waiting for worker <img>';
    const post = api.post;
    api.post = async (path, body) => {
      if (body.action !== 'session') return post(path, body);
      calls.push([path, body]);
      if (body.before) return { messages: [{ role: 'user', text: 'Earlier question' }], before: null };
      return { messages: Array.from({ length: 50 }, (_, i) => ({ role: 'assistant', text: `Result ${i} <img>` })), before: 'cursor/1' };
    };
  });
  await page.clock.fastForward(5000);
  return page;
}

test('worker history opens on demand and keeps the reading position when paging', async t => {
  const page = await workers(t);
  assert.equal(await page.evaluate(() => calls.filter(Array.isArray).length), 0);
  assert.match(await page.locator('article').innerText(), /Waiting for worker <img>/);
  await page.getByLabel('Message or topic').fill('Coordinator draft');
  await button(page, 'Run 1 · Active').click();
  const dialog = page.getByRole('dialog');
  const log = dialog.getByRole('log');
  assert.match(await log.innerText(), /assistant.*Result 49 <img>/s);
  assert.equal(await page.locator('img').count(), 0);
  assert.ok(await log.evaluate(el => el.scrollTop > 0));
  await log.evaluate(el => { el.scrollTop = 30; });
  const top = () => dialog.getByText('Result 1 <img>', { exact: true }).evaluate(el => el.getBoundingClientRect().top);
  const before = await top();
  await button(dialog, 'Earlier messages').click();
  await page.clock.fastForward(5000);
  assert.match(await log.innerText(), /Earlier question.*Result 0/s);
  assert.ok(Math.abs(await top() - before) < 1);
  assert.equal(await button(dialog, 'Earlier messages').count(), 0);
  await page.keyboard.press('Escape');
  await page.locator('dialog').waitFor({ state: 'detached' });
  assert.equal(await page.getByLabel('Message or topic').inputValue(), 'Coordinator draft');
  const request = { action: 'session', topic: 7, session: 'opaque-A' };
  assert.deepEqual(await page.evaluate(() => calls.filter(Array.isArray)), [
    ['/coordinator', request], ['/coordinator', { ...request, before: 'cursor/1' }],
  ]);
});

test('worker steering and follow-ups show actual delivery and keep uncertain drafts', async t => {
  const page = await workers(t);
  await page.evaluate(() => {
    const post = api.post;
    api.post = async (path, body) => {
      if (body.action !== 'steer') return post(path, body);
      calls.push([path, body]);
      if (body.text === 'Retry later') throw Error('private transport details');
      return { delivery: 'queued', detail: 'Awaiting pickup <img>' };
    };
  });
  const dialog = page.getByRole('dialog');
  const draft = dialog.getByRole('textbox');
  await button(page, 'Run 1 · Active').click();
  await draft.fill('Check failures');
  await button(dialog, 'Steer worker').click();
  assert.match(await dialog.innerText(), /queued.*Awaiting pickup <img>/);
  assert.equal(await draft.inputValue(), '');
  await button(dialog, 'Close').click();
  await button(page, 'Run 2 · Inactive').click();
  assert.doesNotMatch(await dialog.innerText(), /Awaiting pickup/);
  await draft.fill('Retry later');
  await button(dialog, 'Send follow-up').click();
  assert.match(await dialog.innerText(), /Delivery unconfirmed/);
  assert.doesNotMatch(await dialog.innerText(), /private transport/);
  assert.equal(await draft.inputValue(), 'Retry later');
  await draft.fill('Recheck');
  await draft.press('Enter');
  assert.match(await dialog.innerText(), /queued.*Awaiting pickup <img>/);
  assert.equal(await page.locator('img').count(), 0);
  assert.deepEqual(await page.evaluate(() => calls.filter(c => c[1]?.action === 'steer')), [
    ['/coordinator', { action: 'steer', topic: 7, session: 'opaque-A', text: 'Check failures' }],
    ['/coordinator', { action: 'steer', topic: 7, session: 'opaque-B', text: 'Retry later' }],
    ['/coordinator', { action: 'steer', topic: 7, session: 'opaque-B', text: 'Recheck' }],
  ]);
});

test('worker dialog follows run state and discards revoked history even if a refresh arrives late', async t => {
  const page = await workers(t);
  await button(page, 'Run 1 · Active').click();
  const dialog = page.getByRole('dialog');
  await dialog.getByRole('textbox').fill('Private draft');
  await page.evaluate(() => {
    data.topics[0].sessions[0].active = false;
    api.post = () => new Promise(resolve => { window.finish = resolve; });
  });
  await page.clock.fastForward(5000);
  assert.ok(await button(dialog, 'Send follow-up').isVisible());
  assert.equal(await dialog.getByRole('textbox').inputValue(), 'Private draft');
  await button(dialog, 'Latest messages').click();
  await page.evaluate(() => { data.topics[0].sessions.shift(); });
  await page.clock.fastForward(5000);
  await page.evaluate(() => finish({ messages: [{ role: 'assistant', text: 'Private reply' }], before: null }));
  await page.locator('dialog').waitFor({ state: 'detached' });
  assert.doesNotMatch(await page.locator('body').textContent(), /Private reply|Result 49/);
  assert.equal(await page.evaluate(() => localStorage.length + sessionStorage.length), 0);
});
