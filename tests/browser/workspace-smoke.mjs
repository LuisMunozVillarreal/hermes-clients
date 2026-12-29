// Invoked by tools/workspace_smoke.py with an isolated disposable workspace.
import { chromium } from './driver.mjs';
import assert from 'node:assert/strict';
const origin = process.env.WEBAPP;
assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);
const browser = await chromium.launch({ executablePath: process.env.CHROME,
  args:['--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream'] });
const errors = [];
async function client(width) {
  const page = await browser.newPage({viewport:{width,height:800}});
  page.setDefaultTimeout(30000);
  page.on('pageerror', e => errors.push(e.message));
  page.on('response', r => { if (r.status() >= 400 && r.url().includes('/api/plugins/hermes-clients/')) errors.push([new URL(r.url()).pathname, r.status()]); });
  await page.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
  if (width === 375) await page.addInitScript(() => {
    let enabled = true, listener;
    window.bridgeHost = {
      openArchive() { window.archiveOpened = true; },
      onAction(callback) { listener = callback; },
      async alertsEnabled(identity) { return !!identity && enabled; },
      async configureAlerts(config) {
        if (config.enabled) throw Error('Permission denied');
        enabled = false;
      },
      nativeStop() { enabled = false; listener({type:'alertsChanged'}); },
    };
  });
  await page.request.get(origin + '/auth/login?provider=stub');
  await page.goto(origin + '/api/plugins/hermes-clients/ui/workspace.html');
  await page.locator('#navigation').waitFor();
  assert.equal(await page.isVisible('#login'), false);
  assert.equal(await page.locator('#rail h1').textContent(), 'Chats');
  assert.ok(await page.isVisible('#start'));
  assert.equal(await page.isVisible('#archive'), width === 375);
  if (width === 375) {
    await page.click('#archive');
    assert.equal(await page.evaluate(() => window.archiveOpened), true);
  }
  await page.locator('.nav-row a').first().click();
  await page.locator('#transcript strong').filter({hasText:'coastal route'}).first().waitFor();
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  return page;
}
try {
  const desktop = await client(1200);
  assert.ok(await desktop.isVisible('#inbox svg'));
  assert.equal(await desktop.locator('#rail .lower').evaluate(el => getComputedStyle(el).borderTopWidth), '0px');
  for (const trigger of ['#settings', '.nav-row a', '#inbox']) {
    if (trigger.startsWith('.nav-row')) {
      await desktop.locator(trigger).first().click({button:'right',timeout:3000});
      await desktop.getByRole('menuitem', {name:'Rename'}).click({timeout:3000});
    } else await desktop.locator(trigger).first().click({timeout:3000});
    const modal = desktop.locator('dialog[open]');
    await modal.waitFor({timeout:3000});
    assert.equal(await modal.locator('button[aria-label=Close]').first().textContent({timeout:3000}), '×');
    const close = await modal.locator('button[aria-label=Close]').first().boundingBox();
    assert.equal(close.width, close.height, `Square close target in ${trigger}`);
    await modal.locator('h2,h3').first().click({timeout:3000});
    assert.equal(await modal.count(), 1);
    await desktop.mouse.click(3,3);
    assert.equal(await modal.count(), 0, trigger);
  }
  await desktop.fill('#compose textarea', '/schedule');
  assert.equal(await desktop.locator('.act-suggestions button').first().getAttribute('data-name', {timeout:2500}), '/schedule');
  await desktop.press('#compose textarea', 'Enter');
  await desktop.locator('#compose input[type=datetime-local]').waitFor({timeout:2500});
  await desktop.fill('#compose input[type=datetime-local]', '2020-01-01T12:00');
  await desktop.fill('#compose textarea', 'This must not send');
  await desktop.click('#compose .compose-primary');
  const notice = desktop.locator('#notice.error');
  await notice.waitFor({timeout:3000});
  assert.match(await notice.innerText(), /future time/);
  const rect = await notice.boundingBox();
  assert.ok(rect.y + rect.height < (await desktop.locator('#compose').boundingBox()).y,
    'The error should not cover any composer controls');
  await desktop.fill('#compose textarea', '');
  await desktop.getByRole('button', {name:'Clear time'}).click();
  await desktop.click('#settings');
  const silence = desktop.locator('#voice-silence');
  await desktop.waitForFunction(() => !document.getElementById('voice-silence').disabled);
  assert.equal(await silence.inputValue(), '3');
  await silence.fill('31');
  await silence.blur();
  assert.equal(await silence.inputValue(), '3');
  await silence.fill('5');
  await silence.blur();
  await desktop.waitForFunction(() => !document.getElementById('voice-silence').disabled);
  await desktop.reload();
  await desktop.click('#settings');
  await desktop.waitForFunction(() => !document.getElementById('voice-silence').disabled);
  assert.equal(await silence.inputValue(), '5');
  await desktop.click('#preferences button[aria-label=Close]');
  await desktop.locator('.nav-row a').first().click();
  await desktop.locator('#transcript strong').filter({hasText:'coastal route'}).first().waitFor();
  const mobile = await client(375);
  assert.equal(await mobile.isChecked('#alerts'), true);
  await mobile.click('#back');
  await mobile.click('#settings');
  await mobile.evaluate(() => window.bridgeHost.nativeStop());
  await mobile.waitForFunction(() => !document.querySelector('#alerts').checked);
  await mobile.click('#alerts');
  await mobile.waitForFunction(() => !document.querySelector('#alerts').checked && !document.querySelector('#alerts').disabled);
  await mobile.click('#preferences button[aria-label=Close]');
  await mobile.locator('.nav-row a').first().click();
  await desktop.context().setOffline(true);
  await desktop.waitForFunction(() => document.getElementById('connection').textContent.includes('Reconnecting'));
  await desktop.fill('#compose textarea', 'continue here');
  await desktop.click('#compose .compose-primary');
  await desktop.waitForFunction(() => document.querySelector('#compose textarea').value === '');
  await desktop.context().setOffline(false);
  for (const page of [desktop,mobile]) await page.locator('#transcript').getByText('Received continue here', {exact:true}).first().waitFor();
  const peer = await client(1200);
  assert.notEqual(desktop.context(), peer.context());
  for (const page of [desktop, peer]) assert.equal(await page.evaluate(() => 'bridgeHost' in window), false);
  const newChat = page => page.locator('.nav-row').filter({hasText:'new conversation'});
  const reply = page => page.locator('#transcript').getByText('Received new conversation', {exact:true});
  const unread = page => newChat(page).locator('.nav-unread');
  await desktop.bringToFront();
  await desktop.click('#start');
  await desktop.fill('#compose textarea', 'new conversation');
  await desktop.click('#compose .compose-primary');
  const processing = desktop.getByRole('img', {name:'Hermes received your message and is processing it'});
  await processing.waitFor({timeout:8000});
  assert.equal(await processing.textContent(), '👀');
  await newChat(peer).getByRole('button', {name:/Answer question/}).click({timeout:8000});
  const panel = peer.locator('#activity-panel');
  await panel.getByRole('textbox', {name:'Which route?'}).fill('Seaside');
  await panel.getByRole('button', {name:'Submit answers'}).click();
  await panel.getByText('Request accepted.', {exact:true}).waitFor({timeout:8000});
  await panel.getByRole('button', {name:'Close', exact:true}).click();
  await reply(desktop).waitFor({timeout:8000});
  await desktop.getByRole('img', {name:'Hermes completed your request'}).waitFor({timeout:8000});
  assert.equal(await processing.count(), 0);
  for (const page of [desktop, peer]) await newChat(page).locator('.nav-request').waitFor({state:'detached',timeout:8000});
  assert.notEqual(desktop.url(), mobile.url());
  await mobile.click('#back');
  // Opening the marked chat on either client must clear both badges without a reload.
  for (const reader of [peer, mobile]) {
    await newChat(reader).locator('a').waitFor();
    await desktop.bringToFront();
    await unread(desktop).waitFor({state:'detached', timeout:8000});
    await newChat(desktop).locator('a').click({button:'right'});
    await desktop.getByRole('menuitem', {name:'Mark unread', exact:true}).click();
    for (const page of [desktop, reader]) await unread(page).waitFor({state:'attached',timeout:8000});
    await reader.bringToFront();
    await newChat(reader).locator('a').click();
    await reply(reader).waitFor();
    for (const page of [desktop, reader]) await unread(page).waitFor({state:'detached',timeout:8000});
    if (reader === peer) await peer.close();
  }
  await mobile.click('#back');
  await desktop.bringToFront();
  const mic = desktop.locator('.compose-mic');
  await mic.click();
  await desktop.locator('.compose-recording time').filter({hasText:/[1-9]/}).waitFor({timeout:5000});
  const upload = desktop.waitForResponse(r => r.url().includes('/v1/files?') && r.request().method() === 'POST', {timeout:5000});
  await mic.click();
  assert.equal((await upload).status(), 200);
  await desktop.locator('#transcript').getByText('Received voice check', {exact:true}).first().waitFor({timeout:8000});
  const completed = desktop.getByRole('img', {name:'Hermes completed your request'});
  await completed.nth(1).waitFor({timeout:5000});
  assert.deepEqual(await completed.allTextContents(), ['✅', '✅']);
  await desktop.getByRole('button', {name:'Play audio'}).click({timeout:3000});
  await desktop.waitForFunction(() => document.querySelector('#transcript audio')?.readyState >= 1, null, {timeout:3000});
  await desktop.click('#reload');
  await desktop.click('#inbox');
  await desktop.locator('dialog[open]').first().waitFor();
  await mobile.click('#settings');
  await mobile.click('#disconnect');
  await mobile.evaluate(() => { window.archiveOpened = false; });
  await mobile.click('#login-archive');
  assert.equal(await mobile.evaluate(() => window.archiveOpened), true);
  assert.ok(await mobile.isVisible('#join'));
  assert.deepEqual(errors, []);
  console.log('Browser question, processing and shared reads verified alongside mobile reads, rich text, offline send and activity.');
} catch (e) {
  console.error(errors);
  for (const c of browser.contexts()) for (const p of c.pages()) console.error((await p.locator('body').innerText()).slice(-800));
  throw e;
} finally { await browser.close(); }
