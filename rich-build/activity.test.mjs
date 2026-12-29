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

async function fixture(t, width = 360) {
  const page = await browser.newPage({ viewport: { width, height: 700 } });
  const errors = [];
  page.on('pageerror', error => errors.push(error.name));
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  page.setDefaultTimeout(4000);
  await page.route('**/*', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/') return route.fulfill({ contentType: 'text/html', body: `
      <!doctype html><link rel="stylesheet" href="/workspace.css"><link rel="stylesheet" href="/activity.css">
      <div id="activity"></div><div id="compose"><textarea></textarea></div>` });
    if (['/activity.js', '/activity.css', '/workspace.css'].includes(path)) {
      return route.fulfill({ path: new URL('../web' + path, import.meta.url).pathname });
    }
    return route.abort();
  });
  await page.goto('https://clients.test/');
  await page.evaluate(async () => {
    const { mountActivity } = await import('/activity.js');
    const current = { id: 'one', title: 'First', writable: true };
    window.calls = [];
    window.ctx = {
      identity: 'fixture',
      state: {
        online: true, current, sessions: [current, { id: 'two', title: 'Second', writable: true }],
        activity: { sessions: {
          one: { running: true, tool: 'Search', tokens: 0, contextTokens: 25, contextLimit: 100,
            model: 'example', processes: [{ id: 'p', title: 'Build', status: 'running' }], agents: [] },
          two: { running: false, requests: [{ id: 'r', kind: 'approval', text: '<img>Deploy?' }] },
        }, commands: [{ name: 'help', description: 'Instructions' }, { name: '/cron', description: 'Schedule tasks' }] },
      },
      subscribe(fn) { window.update = reason => fn(this.state, reason); return () => { delete window.update; }; },
      async action(body) { calls.push(body); return { text: 'Result <code>' }; },
      async open(id) { calls.push(['open', id]); },
      compose(text) { calls.push(['compose', text]); },
      notify(text) { calls.push(['notify', text]); },
    };
    window.unmount = mountActivity(document.querySelector('#activity'), ctx);
  });
  return page;
}

function button(page, name) {
  return page.getByRole('button', { name, exact: typeof name === 'string' });
}

test('activity groups the last observed turn and lists tool names', async t => {
  const page = await fixture(t);
  await page.evaluate(() => {
    ctx.state.activity.sessions.one = { running: false, outcome: 'completed', recentTools: ['terminal'] };
    ctx.showActivity();
  });
  const dialog = page.getByRole('dialog');
  assert.match(await dialog.innerText(), /Recently completed/);
  await dialog.getByRole('button', {name:/First/}).click();
  assert.match(await dialog.innerText(), /Recent tools\s+terminal/);
});

test('desktop keeps thread controls without a persistent status row', async t => {
  const page = await fixture(t, 1024);
  const activity = page.locator('#activity');
  assert.equal((await activity.boundingBox()).height, 0);
  await page.keyboard.press('Control+k');
  await button(page, 'Thread details').click();
  assert.ok(await button(page, 'Stop turn').isVisible());
  await button(page, 'Close').click();
  await page.evaluate(() => {
    ctx.state.activity.sessions.one = { running: false, outcome: 'completed' };
    update('activity');
  });
  assert.equal((await activity.boundingBox()).height, 0);
  await page.locator('textarea').fill('/he');
  assert.ok(await button(page, /help.*Instructions/).isVisible());
  await page.evaluate(() => { delete ctx.state.activity.sessions.one; update('activity'); ctx.showActivity(); });
  await button(page, /First/).click();
  assert.ok(await button(page, 'Compress').isVisible());
});

test('thread summary distinguishes zero, unknown and stale data on a phone', async t => {
  const page = await fixture(t);
  const summary = button(page, /Running.*Search/);
  assert.match(await summary.innerText(), /25%/);
  await summary.click();
  const dialog = page.getByRole('dialog');
  const text = await dialog.innerText();
  assert.match(text, /Tokens\s+0/);
  assert.match(text, /Compressions\s+Unknown/);
  assert.match(text, /Context\s+25 \/ 100/);
  assert.equal(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth), true);
  await page.keyboard.press('Escape');
  assert.equal(await summary.evaluate(el => el === document.activeElement), true);
  await page.evaluate(() => { ctx.state.online = false; update('connection'); });
  assert.match(await page.locator('#activity').innerText(), /Offline/);
  await page.evaluate(() => { unmount(); });
  assert.equal(await page.locator('#activity').innerText(), '');
});
test('global attention opens the right thread and approval is explicit, scoped and single-flight', async t => {
  const page = await fixture(t, 1024);
  await page.evaluate(() => {
    ctx.action = body => { calls.push(body); return new Promise(resolve => { window.finish = resolve; }); };
    ctx.showActivity();
  });
  const dialog = page.getByRole('dialog');
  assert.match(await dialog.innerText(), /Needs attention[\s\S]*Second[\s\S]*Running[\s\S]*First/);
  await button(page, /Second/).click();
  assert.match(await dialog.innerText(), /<img>Deploy/);
  assert.equal(await dialog.locator('img').count(), 0);
  await button(page, 'Allow once').dblclick();
  assert.equal(await button(page, 'Deny').isDisabled(), true);
  await page.evaluate(() => { ctx.state.activity.sessions.two.requests = []; update('activity'); finish({}); });
  assert.equal(await button(page, 'Deny').count(), 0);
  await button(page, 'Open thread').click();
  assert.deepEqual(await page.evaluate(() => calls), [
    { session: 'two', action: 'approve', id: 'r', decision: 'once' }, ['open', 'two'],
  ]);
});

test('clarification retains edits on live refresh and submits one answer per question', async t => {
  const page = await fixture(t);
  await page.evaluate(() => {
    ctx.state.activity.sessions.one.requests = [{ id: 'ask', kind: 'clarify', text: 'Plan', questions: [
      { question: 'Where?', choices: ['Home', 'Away'], multi_select: true }, { question: 'When?' },
    ] }];
    update('activity');
  });
  await button(page, /Needs attention.*Running/).click();
  await button(page, 'Submit answers').click();
  assert.deepEqual(await page.evaluate(() => calls), []);
  await page.getByLabel('Home').check();
  await page.getByLabel('Away').check();
  await page.getByLabel('When?').fill('Today');
  await page.evaluate(() => { ctx.state.activity.sessions.one.tokens++; update('activity'); });
  await button(page, 'Submit answers').click();
  assert.deepEqual(await page.evaluate(() => calls), [
    { session: 'one', action: 'clarify', id: 'ask', answers: ['Home, Away', 'Today'] },
  ]);
});
test('controls target the selected session and resource, not chat, and errors stay private', async t => {
  const page = await fixture(t);
  await page.evaluate(() => {
    ctx.state.activity.sessions.one.agents.push({ id: 'a', title: 'Check', status: 'running' });
    update('activity');
  });
  await button(page, /Running.*Search/).click();
  await button(page, 'Output').click();
  assert.equal(await page.getByRole('status').innerText(), 'Result <code>');
  await button(page, 'Stop process').click();
  await button(page, 'Stop subagent').click();
  await button(page, 'Stop turn').click();
  await page.getByLabel('Model ID').fill('provider/model');
  await button(page, 'Set model').click();
  await page.getByLabel('Reasoning level').selectOption('medium');
  await button(page, 'Set reasoning').click();
  await page.evaluate(() => { ctx.action = async body => { calls.push(body); throw Error('private'); }; });
  await button(page, 'Compress').click();
  assert.match(await page.getByRole('status').innerText(), /failed/);
  assert.doesNotMatch(await page.getByRole('dialog').innerText(), /private/);
  assert.deepEqual(await page.evaluate(() => calls), [
    { action: 'processOutput', id: 'p' }, { action: 'stopProcess', id: 'p' },
    { action: 'stopAgent', id: 'a' }, { action: 'stop' }, { action: 'model', model: 'provider/model' },
    { action: 'reasoning', level: 'medium' }, { action: 'compress' },
  ].map(body => ({ session: 'one', ...body })));
  await page.evaluate(() => { ctx.state.online = false; update('connection'); });
  assert.equal(await button(page, 'Set model').isDisabled(), true);
});
test('Ctrl+K autocomplete is not execution, favorites and history store only names', async t => {
  const page = await fixture(t, 1024);
  await page.keyboard.press('Control+k');
  const query = page.getByLabel('Command or search');
  assert.equal(await query.evaluate(el => document.activeElement === el), true);
  await query.fill('instr');
  await query.press('Enter');
  assert.equal(await query.inputValue(), '/help ');
  await button(page, 'Favorite /help').click();
  assert.deepEqual(await page.evaluate(() => calls), []);
  await query.fill('/help private-argument');
  await button(page, 'Run').click();
  assert.deepEqual(await page.evaluate(() => calls), [{ session: 'one', action: 'command', text: '/help private-argument' }]);
  assert.equal(await page.evaluate(() => JSON.stringify(localStorage).includes('private-argument')), false);
  await page.reload();
  assert.equal(await page.evaluate(() => JSON.stringify(localStorage).includes('/help')), true);
});

test('palette returns to favorites and history and stages new chat commands for review', async t => {
  const page = await fixture(t);
  await page.evaluate(() => ctx.palette());
  await button(page, 'Favorite /cron').click();
  await page.getByLabel('Command or search').fill('/help');
  await button(page, 'Run').click();
  await page.evaluate(() => { ctx.state.current = null; update('new'); ctx.palette(); });
  await button(page, 'Favorites').click();
  assert.equal(await button(page, 'Unfavorite /cron').count(), 1);
  assert.equal(await button(page, 'Favorite /help').count(), 0);
  await button(page, 'History').click();
  assert.equal(await button(page, 'Unfavorite /cron').count(), 0);
  await button(page, /help.*Instructions/).click();
  await button(page, 'Insert').click();
  assert.deepEqual(await page.evaluate(() => calls), [
    { session: 'one', action: 'command', text: '/help' }, ['compose', '/help '],
  ]);
  await page.evaluate(() => unmount());
  await page.keyboard.press('Control+k');
  assert.equal(await page.getByRole('dialog').count(), 0);
});
test('templates save locally, render as text, and only insert on request', async t => {
  const page = await fixture(t);
  await page.evaluate(() => ctx.palette());
  await button(page, 'Templates').click();
  await page.getByLabel('Template name').fill('Review');
  await page.getByLabel('Prompt', { exact: true }).fill('Review <img>\ncarefully');
  await button(page, 'Save template').click();
  await page.keyboard.press('Escape');
  await page.evaluate(() => ctx.palette());
  await button(page, 'Templates').click();
  assert.equal(await page.locator('img').count(), 0);
  assert.deepEqual(await page.evaluate(() => calls), []);
  await button(page, 'Use prompt').click();
  assert.deepEqual(await page.evaluate(() => calls), [['compose', 'Review <img>\ncarefully']]);
  await page.evaluate(() => ctx.palette());
  await button(page, 'Templates').click();
  await button(page, 'Delete').click();
  assert.equal(await button(page, 'Use prompt').count(), 0);
});

test('schedule changes require review and never bypass a denied command', async t => {
  const page = await fixture(t);
  await page.evaluate(() => ctx.palette());
  await button(page, 'Schedules').click();
  await button(page, 'List schedules').click();
  await page.getByLabel('Schedule action').selectOption('add');
  await page.getByLabel('Schedule expression').fill('every 2h');
  await page.getByLabel('Scheduled prompt').fill('Report "updates"');
  await button(page, 'Review command').click();
  const create = String.raw`/cron add "every 2h" --prompt "Report \"updates\""`;
  assert.equal(await page.getByLabel('Command or search').inputValue(), create);
  assert.deepEqual(await page.evaluate(() => calls), [{ session: 'one', action: 'command', text: '/cron list --all' }]);
  await page.evaluate(() => { ctx.action = async body => { calls.push(body); throw { status: 403 }; }; });
  await button(page, 'Run').click();
  assert.match(await page.getByRole('status').innerText(), /not permit/);
  await button(page, 'Schedules').click();
  await page.getByLabel('Schedule action').selectOption('pause');
  await page.getByLabel('Job ID').fill('task-2');
  await button(page, 'Review command').click();
  await button(page, 'Run').click();
  assert.deepEqual(await page.evaluate(() => calls), ['/cron list --all', create, '/cron pause task-2']
    .map(text => ({ session: 'one', action: 'command', text })));
});
test('mobile global activity can open while the thread is hidden', async t => {
  const page = await fixture(t, 320);
  await page.evaluate(() => { document.querySelector('#activity').hidden = true; ctx.showActivity(); });
  assert.equal(await page.getByRole('dialog').isVisible(), true);
  await button(page, /Second/).click();
  await button(page, 'Deny').click();
  assert.deepEqual(await page.evaluate(() => calls), [{ session: 'two', action: 'approve', id: 'r', decision: 'deny' }]);
  await page.evaluate(() => unmount());
  assert.equal(await page.locator('dialog').count(), 0);
});
test('composer slash completion never sends, handles keyboard and pointer, and leaves other input alone', async t => {
  const page = await fixture(t);
  const editor = page.locator('#compose textarea');
  await page.evaluate(() => {
    const editor = document.querySelector('#compose textarea');
    editor.addEventListener('keydown', event => { if (event.key === 'Enter') calls.push('send'); });
    editor.oninput = () => { window.draft = editor.value; };
  });
  await editor.fill('/');
  assert.equal(await page.locator('.act-selected').getAttribute('data-name'), '/schedule');
  await editor.press('ArrowDown');
  await editor.press('Enter');
  assert.equal(await page.evaluate(() => window.draft), '/quickvoice ');
  await editor.fill('/cr');
  await editor.press('Enter');
  assert.equal(await page.evaluate(() => window.draft), '/cron ');
  assert.deepEqual(await page.evaluate(() => calls), []);
  await editor.fill('/he');
  await button(page, /help.*Instructions/).click();
  assert.equal(await editor.inputValue(), '/help ');
  await editor.fill('/he');
  await editor.press('Escape');
  assert.equal(await button(page, /help.*Instructions/).count(), 0);
  await editor.fill('ordinary /he');
  await editor.press('Enter');
  assert.deepEqual(await page.evaluate(() => calls), ['send']);
  await page.evaluate(() => unmount());
  await editor.fill('/he');
  await editor.press('Enter');
  assert.deepEqual(await page.evaluate(() => calls), ['send', 'send']);
});
test('only granted decisions are offered and completed tasks are not counted as running', async t => {
  const page = await fixture(t);
  await page.evaluate(() => {
    const work = ctx.state.activity.sessions;
    work.two.requests[0].choices = ['deny'];
    work.one.running = false;
    work.one.processes[0].status = 'exited';
    ctx.showActivity();
  });
  assert.equal(await page.getByRole('heading', { name: 'Running' }).count(), 0);
  await button(page, /Second/).click();
  assert.equal(await button(page, 'Allow once').count(), 0);
  assert.equal(await button(page, 'Deny').count(), 1);
});

test('templates do not silently replace an unfinished draft', async t => {
  const page = await fixture(t);
  await page.locator('#compose textarea').fill('original');
  await page.evaluate(() => ctx.palette());
  await button(page, 'Templates').click();
  await page.getByLabel('Template name').fill('One');
  await page.getByLabel('Prompt', { exact: true }).fill('New prompt');
  await button(page, 'Save template').click();
  await button(page, 'Use prompt').click();
  assert.deepEqual(await page.evaluate(() => calls), []);
  await button(page, 'Replace draft').click();
  assert.deepEqual(await page.evaluate(() => calls), [['compose', 'New prompt']]);
});
test('long thread names leave controls visible at 320px and missing activity is labeled', async t => {
  const page = await fixture(t, 320);
  await page.evaluate(() => { ctx.state.current.title = 'long'.repeat(200); update('sessions'); });
  await button(page, /Running.*Search/).click();
  const header = page.getByRole('heading', { level: 2 });
  assert.ok((await header.boundingBox()).height < 120);
  await button(page, 'Close').click();
  await page.evaluate(() => { ctx.state.current = { id: 'unknown' }; update('open'); });
  assert.match(await page.locator('#activity').innerText(), /Activity unknown/);
});
