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
    : route.fulfill({ contentType: 'text/html', body: '<div id="activity"></div>' }));
  await page.goto('https://bridge.test/');
  await page.evaluate(async () => {
    const { mountActivity } = await import('/activity.js');
    const current = { id: 'one' };
    const work = { model: 'example', reasoningEffort: 'xhigh', reasoningEffortWire: 'high' };
    const state = { current, sessions: [current], online: true, activity: { sessions: { one: work } } };
    mountActivity(document.querySelector('#activity'), { state, subscribe(fn) {
      window.refresh = fields => { Object.assign(work, fields); fn(state, 'activity'); };
    } });
  });
  const summary = page.locator('.act-summary');
  assert.match(await summary.innerText(), /example · Reasoning: high/);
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
});
