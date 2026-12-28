import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { existsSync } from 'node:fs';
import { chromium } from 'playwright-core';

let browser;
before(async () => {
  const executablePath = [process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE, process.env.CHROME_BIN,
    '/usr/bin/google-chrome', '/usr/bin/chromium', chromium.executablePath()].find(path => path && existsSync(path));
  browser = await chromium.launch({ executablePath });
});
after(() => browser?.close());

test('model summary, details and picker distinguish current effort from the requested level', async t => {
  const page = await browser.newPage();
  t.after(() => page.close());
  await page.route('https://bridge.test/**', route => route.request().url().endsWith('/activity.js')
    ? route.fulfill({ path: new URL('../web/activity.js', import.meta.url).pathname })
    : route.fulfill({ contentType: 'text/html', body: '<button id="model-effort" hidden></button><div id="activity"></div>' }));
  await page.goto('https://bridge.test/');
  await page.evaluate(async () => {
    const { mountActivity } = await import('/activity.js');
    const current = { id: 'one' };
    const work = { model: 'example', reasoningEffort: 'xhigh', reasoningEffortWire: 'high' };
    const state = { current, sessions: [current], online: true, activity: { sessions: { one: work } } };
    mountActivity(document.querySelector('#activity'), { state, action: request => { window.sent = request; }, subscribe(fn) {
      window.openChat = current => { state.current = current; fn(state, current ? 'open' : 'new'); };
      window.refresh = fields => { Object.assign(work, fields); fn(state, 'activity'); };
    } });
  });
  const summary = page.locator('.act-summary');
  assert.doesNotMatch(await summary.innerText(), /example|Reasoning/);
  const top = page.locator('#model-effort');
  assert.equal(await top.innerText(), 'example · high');
  assert.ok(await top.isVisible());
  await top.click();
  assert.equal(await page.locator('dl').count(), 0);
  assert.match(await page.locator('dialog').innerText(), /example · Reasoning: high \(requested xhigh\)/);
  assert.equal(await page.getByLabel('Reasoning level').inputValue(), 'high');
  await page.evaluate(() => refresh({reasoningEffortWire: 'low'}));
  assert.equal(await page.getByLabel('Reasoning level').inputValue(), 'low');
  await page.getByLabel('Reasoning level').selectOption('medium');
  await page.evaluate(() => refresh({reasoningEffortWire: 'high'}));
  await page.getByRole('button', {name: 'Set reasoning'}).click();
  assert.deepEqual(await page.evaluate(() => sent), {session: 'one', action: 'reasoning', level: 'medium'});
  assert.equal(await top.innerText(), 'example · high');
  await page.getByRole('button', {name: 'Close'}).click();
  await summary.click();
  assert.match(await page.locator('dl').innerText(), /Reasoning effort\s+high \(requested xhigh\)/);
  const settings = page.getByRole('heading', { name: 'Model and reasoning' }).locator('..');
  assert.match(await settings.innerText(), /Current: example · Reasoning: high \(requested xhigh\)/);
  await page.getByLabel('Reasoning level').selectOption('medium');
  await page.evaluate(() => refresh({ reasoningEffort: 'none', reasoningEffortWire: '' }));
  assert.match(await settings.innerText(), /Reasoning: none/);
  assert.equal(await page.getByLabel('Reasoning level').inputValue(), 'medium');
  await page.evaluate(() => refresh({ reasoningEffort: '' }));
  assert.doesNotMatch(await summary.innerText(), /Reasoning/);
  assert.match(await settings.innerText(), /Reasoning: Unknown/);
  assert.equal(await top.innerText(), 'example · Effort unknown');
  await page.evaluate(() => refresh({reasoningEffort: 'low'}));
  assert.equal(await top.innerText(), 'example · requested low');
  await page.evaluate(() => openChat({id: 'two'}));
  assert.equal(await top.innerText(), 'Model unknown · Effort unknown');
  await page.evaluate(() => openChat(null));
  assert.ok(await top.isHidden());
  assert.equal(await top.textContent(), '');
});
