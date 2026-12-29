// Real browser workspace, with a small same-origin server for controllable events and permissions.
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { existsSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { after, before, test } from 'node:test';
import { chromium } from './driver.mjs';

let browser;
before(async () => {
  const executablePath = [process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE, process.env.CHROME_BIN,
    '/usr/bin/google-chrome', '/usr/bin/chromium', chromium.executablePath()].find(path => path && existsSync(path));
  browser = await chromium.launch({ executablePath, args:['--use-fake-device-for-media-stream'] });
});
after(() => browser?.close());

async function workspace(t, width = 1200) {
  const root = '/api/plugins/hermes-clients';
  const sessions = ['one','two'].map(id => ({id, title:id, writable:true}));
  let events;
  const server = createServer((req, res) => {
    const {pathname, searchParams} = new URL(req.url, 'http://localhost');
    const name = pathname.slice(root.length);
    if (/^\/ui\/(?:vendor\/)?[a-z]+\.(?:js|html|css)$/.test(name)) {
      const type = {js:'javascript', css:'css', html:'html'}[name.split('.').pop()];
      res.setHeader('Content-Type', `text/${type}`);
      return res.end(readFileSync(new URL('../../web/' + name.slice(4), import.meta.url)));
    }
    if (name === '/v1/events') {
      events = res;
      res.writeHead(200, {'Content-Type':'text/event-stream'});
      return res.write(': connected\n\n');
    }
    const session = searchParams.get('session');
    const reply = {
      '/v1/hello': {identity:'browser', version:1, seq:0}, '/v1/sessions': {sessions},
      '/v1/activity': {sessions:{}, commands:[]}, '/v1/presence': {},
      '/v1/history': {messages:[{id:'m1', role:'assistant', text:`Reply in ${session}`}]},
    }[name];
    res.writeHead(reply ? 200 : 404, {'Content-Type':'application/json'}).end(JSON.stringify(reply));
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const page = await browser.newPage({viewport:{width,height:760}, hasTouch:true, permissions:[]});
  const errors = [];
  page.on('pageerror', err => errors.push(err.message));
  t.after(async () => {
    server.closeAllConnections();
    server.close();
    await page.close();
    assert.deepEqual(errors, []);
  });
  page.setDefaultTimeout(4000);
  const url = `http://127.0.0.1:${server.address().port}${root}/ui/workspace.html`;
  await page.goto(url);
  await page.locator('#navigation .nav-link').first().waitFor();
  assert.equal(await page.evaluate(() => 'bridgeHost' in window), false);
  assert.equal(await page.locator('#desktop-titlebar, #archive:visible, #edit-server:visible').count(), 0);
  return {page, url, emit:event => events.write(`data: ${JSON.stringify(event)}\n\n`)};
}

test('a transient failure keeps the masked retry token only for the same address', async t => {
  const {page} = await workspace(t);
  await page.click('#settings');
  await page.click('#disconnect');
  await page.route('**/v1/hello', route => route.fulfill({status:503}));
  await page.fill('#key', 'temporary-retry');
  await page.click('#join');
  await page.locator('#problem').filter({hasText:'503'}).waitFor();
  assert.equal(await page.inputValue('#key'), 'temporary-retry');
  assert.equal(await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]).includes('temporary-retry')), false);
  await page.fill('#origin', 'https://other.invalid');
  assert.equal(await page.inputValue('#key'), '');
});

test('phone browser Back, Forward and reload restore the list, chat, message and new draft', async t => {
  const {page, url} = await workspace(t, 375);
  await page.locator('.nav-link[title=one]').tap();
  await page.getByText('Reply in one').waitFor();
  await page.fill('#compose textarea', 'first draft');
  await page.goto(url + '#session=two&message=m1');
  await page.locator('.turn[aria-current=true]').waitFor();
  assert.equal(page.url(), url + '#session=two&message=m1');
  await page.reload();
  await page.locator('.turn[aria-current=true]').waitFor();
  await page.goBack();
  await page.getByText('Reply in one').waitFor();
  await page.waitForFunction(() => document.querySelector('#compose textarea')?.value === 'first draft');
  await page.goBack();
  await page.locator('#rail').waitFor();
  await page.goForward();
  await page.getByText('Reply in one').waitFor();
  await page.tap('#back');
  await page.tap('#start');
  await page.fill('#compose textarea', 'new draft');
  await page.reload();
  await page.waitForFunction(() => document.querySelector('#compose textarea')?.value === 'new draft');
  assert.ok(await page.isVisible('#compose textarea'));
  await page.goBack();
  await page.locator('#rail').waitFor();
});

test('browser permission denial preserves the draft and revoking alerts clears the opt-in', async t => {
  const {page} = await workspace(t);
  await page.fill('#compose textarea', 'keep me');
  await page.click('.compose-mic');
  await page.locator('#notice.error').filter({hasText:/microphone permission/}).waitFor();
  assert.equal(await page.inputValue('#compose textarea'), 'keep me');
  await page.click('#settings');
  await page.click('#alerts');
  await page.locator('#alerts:enabled:not(:checked)').waitFor();
  assert.match(await page.innerText('#alert-detail'), /blocked/i);
  await page.context().grantPermissions(['notifications']);
  await page.click('#alerts');
  await page.locator('#alerts:enabled:checked').waitFor();
  await page.reload();
  await page.click('#settings');
  assert.ok(await page.isChecked('#alerts'));
  await page.context().clearPermissions();
  await page.context().grantPermissions([]);
  assert.equal(await page.evaluate(() => Notification.permission), 'denied');
  await page.reload();
  await page.click('#settings');
  assert.equal(await page.isChecked('#alerts'), false);
});

test('a browser without notification banners still plays the request cue and keeps streaming', async t => {
  const {page, emit} = await workspace(t);
  await page.context().grantPermissions(['notifications']);
  await page.evaluate(() => {
    // Some mobile browsers grant permission but require a service worker for banners.
    window.Notification = class extends Notification { constructor() { throw new TypeError('Unsupported'); } };
    window.notes = [];
    const start = OscillatorNode.prototype.start;
    OscillatorNode.prototype.start = function(...args) {
      window.notes.push(this.frequency.value);
      return start.apply(this, args);
    };
  });
  await page.click('#settings');
  await page.check('#alerts');
  await page.locator('#alerts:enabled:checked').waitFor();
  await page.keyboard.press('Escape');
  await page.click('.nav-link[title=one]');
  await page.getByText('Reply in one').waitFor();
  emit({seq:1, type:'attention', session:'one', request:true});
  emit({seq:2, type:'attention', session:'two', request:true});
  emit({seq:3, type:'delta', session:'one', text:'Still connected'});
  await page.getByText('Still connected').waitFor();
  assert.deepEqual(await page.evaluate(() => window.notes), [523, 659, 880]);
  assert.equal(await page.innerText('#connection'), 'Connected');
});

test('keyboard settings and command palette work without a native menu', async t => {
  const {page} = await workspace(t);
  await page.keyboard.press('Control+,');
  await page.locator('#preferences[open]').waitFor();
  await page.keyboard.press('Escape');
  await page.keyboard.press('Control+k');
  await page.getByRole('heading', {name:'Commands'}).waitFor();
});

test('returning to the list stops capture even in a new chat and stages the clip', async t => {
  const {page} = await workspace(t, 375);
  await page.context().grantPermissions(['microphone']);
  await page.tap('#start');
  await page.tap('.compose-mic');
  await page.locator('.compose-recording time').filter({hasText:/[1-9]/}).waitFor();
  await page.goBack();
  await page.locator('#rail').waitFor();
  await page.waitForFunction(() => document.querySelector('.compose-recording').hidden);
  await page.goForward();
  await page.locator('.compose-chip').filter({hasText:/voice-/}).waitFor();
});
