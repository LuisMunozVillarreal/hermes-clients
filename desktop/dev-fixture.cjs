const assert = require('node:assert/strict');
const { once } = require('node:events');
const { appendFileSync, writeFileSync } = require('node:fs');
const { join } = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { app, BrowserWindow } = require('electron');

const root = join(__dirname, '..');
assert.equal(app.getPath('userData'), join(root, 'profile'));
assert.equal(process.env.BRIDGE_DEV, '1');

async function check(page) {
  const evaluate = source => page.executeJavaScript(source);
  async function until(condition) {
    const deadline = Date.now() + 5000;
    while (!await evaluate(condition)) {
      assert.ok(Date.now() < deadline, `Timed out waiting for ${condition}`);
      await delay(30);
    }
  }
  async function connected() {
    await until(`!document.querySelector('#desk').hidden && document.querySelector('#login').hidden`);
    await until(`document.querySelector('#title').textContent === 'Live reload'`);
    assert.doesNotMatch(await evaluate('JSON.stringify([localStorage, sessionStorage])'), /smoke-access-secret/);
    assert.equal(BrowserWindow.getAllWindows().length, 1);
  }
  if (global.restartedFrom) {
    assert.notEqual(global.restartedFrom, process.pid);
    await connected();
    await evaluate(`document.querySelector('#settings').click(); document.querySelector('#disconnect').click()`);
    const signedOut = once(page, 'did-finish-load');
    page.reload();
    await signedOut;
    await until(`window.updatedScript`);
    assert.equal(await evaluate(`document.querySelector('#desk').hidden`), true);
    writeFileSync(join(root, 'passed'), '');
    return app.quit();
  }

  await evaluate(`
    window.originalDocument = true;
    history.replaceState(null, '', '#session=demo');
    document.querySelector('#origin').value = 'https://example.invalid';
    document.querySelector('#key').value = 'smoke-access-secret';
    document.querySelector('#connect').onsubmit(new Event('submit'))`);
  await connected();
  appendFileSync(join(root, 'web/workspace.css'), '\n:root { --smoke: changed; }\n');
  await until(`getComputedStyle(document.documentElement).getPropertyValue('--smoke').trim() === 'changed'`);
  assert.equal(await evaluate('window.originalDocument'), true, 'CSS reloaded the document');
  await connected();

  const loaded = once(page, 'did-finish-load');
  appendFileSync(join(root, 'web/workspace.js'), '\nwindow.updatedScript = true;\n');
  await loaded;
  await connected();
  assert.equal(await evaluate('window.updatedScript && !window.originalDocument'), true);
  appendFileSync(join(__dirname, 'main.cjs'), `\nglobal.restartedFrom = ${process.pid};\n`);
}

function fail(error) {
  console.error(error);
  app.exit(1);
}
setTimeout(() => fail(new Error('Dev smoke test timed out')), 20000);
app.once('browser-window-created', (_, win) => {
  win.webContents.once('did-finish-load', () => check(win.webContents).catch(fail));
});
require('./main.cjs');
