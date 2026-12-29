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
