// Run in a fresh profile. The test never needs a gateway or an access token.
const assert = require('node:assert/strict');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { spawnSync } = require('node:child_process');
const { quickEntry } = require('./quick-entry.cjs');

// Clean up after Chromium releases its file locks, including on Windows.
if (!process.versions.electron) {
  const profile = mkdtempSync(join(tmpdir(), 'clients-smoke-'));
  try {
    const xvfb = process.argv.includes('--xvfb');
    const args = [require('electron'), `--user-data-dir=${profile}`, '--use-fake-device-for-media-stream', __filename];
    if (process.argv.includes('--titlebar-only')) args.push('--titlebar-only');
    const env = { ...process.env };
    if (xvfb) {
      // Never test clipboard, global chords or display capture on a live desktop.
      delete env.WAYLAND_DISPLAY;
      Object.assign(env, { HOME: profile, XDG_CONFIG_HOME: join(profile, 'conf'), XDG_DATA_HOME: join(profile, 'data'),
        XDG_CACHE_HOME: join(profile, 'cache'), XDG_RUNTIME_DIR: profile, XDG_SESSION_TYPE: 'x11',
        DBUS_SESSION_BUS_ADDRESS: `unix:path=${profile}/no-session`, GIO_USE_VFS: 'local' });
      args.unshift('xvfb-run', '-a');
      args.push('--isolated-x11');
    }
    const child = spawnSync(args.shift(), args, { stdio: 'inherit', timeout: 30000, env });
    if (child.error) throw child.error;
    assert.equal(child.status, 0);
  } finally {
    rmSync(profile, { recursive: true, force: true, maxRetries: 3 });
  }
  return;
}

const { once } = require('node:events');
const { app, globalShortcut, net, Menu } = require('electron');

async function media(evaluate, constraints) {
  return evaluate(`navigator.mediaDevices.getUserMedia(${JSON.stringify(constraints)}).then(stream => {
    stream.getTracks().forEach(track => track.stop());
    return true;
  }, () => false)`);
}

function click(id, window) {
  const { appItems, groups } = commands();
  const item = Menu.buildFromTemplate([...appItems, ...groups]).getMenuItemById(id);
  assert.ok(item && item.enabled, id);
  item.click({}, window);
}

async function checkX11(window, evaluate) {
  const { clipboard, ClipboardItem, nativeImage } = require('electron');
  function chord(key, down) {
    const result = spawnSync('/usr/bin/python3', ['-I', '-S', '-c', `
import ctypes as c
x = c.CDLL('libX11.so.6')
test = c.CDLL('libXtst.so.6')
x.XOpenDisplay.restype = c.c_void_p
d = c.c_void_p(x.XOpenDisplay(None))
codes = [0xffe3, 0xffe9, ord('${key}')]
for code in codes[::${down ? 1 : -1}]:
    test.XTestFakeKeyEvent(d, x.XKeysymToKeycode(d, code), ${down ? 1 : 0}, 0)
x.XSync(d, 0)
`]);
    assert.equal(result.status, 0);
  }
  const { dialog } = require('electron');
  // A cold Send To launch must not read files until the user has a destination.
  let prompts = 0;
  const original = dialog.showMessageBox;
  dialog.showMessageBox = async (_win, options) => {
    assert.equal(options.title, 'Send to Hermes Clients');
    assert.equal(options.defaultId, 0);
    prompts++;
    return { response: 1 };
  };
  await evaluate(`window.received = []; bridgeHost.onAction(a => received.push(a)); void 0`);
  app.emit('second-instance', {}, [], '', { files: [join(__dirname, 'icon.png')] });
  assert.equal(prompts, 0);
  await evaluate(`
    bridgeHost.update({connected: true, unread: 3, running: 1});
    void 0`);
  async function next(type) {
    const action = await evaluate(`new Promise((resolve, reject) => {
      const deadline = Date.now() + 3000;
      function check() {
        if (received.length) resolve(received.shift());
        else if (Date.now() > deadline) reject(new Error('No ${type} event'));
        else setTimeout(check, 20);
      }
      check();
    })`);
    assert.equal(action.type, type);
    return action;
  }
  assert.equal((await next('file')).name, 'icon.png');
  assert.equal(prompts, 1);
  dialog.showMessageBox = original;
  window.hide();
  assert.ok(globalShortcut.isRegistered('Control+Alt+V'));
  chord('v', true);
  await next('voiceStart');
  assert.ok(window.isVisible());
  chord('v', false);
  await next('voiceStop');
  click('voice-M', window);
  assert.ok(!globalShortcut.isRegistered('Control+Alt+V'));
  assert.ok(globalShortcut.isRegistered('Control+Alt+M'));
  chord('m', true);
  await next('voiceStart');
  chord('m', false);
  await next('voiceStop');
  click('voice-Off', window);
  assert.ok(!globalShortcut.isRegistered('Control+Alt+M'));
  assert.equal(require('node:fs').readFileSync(join(app.getPath('userData'), 'voice-key'), 'utf8'), 'Off');
  await clipboard.writeText('draft fixture');
  assert.equal(await clipboard.readText(), 'draft fixture');
  assert.ok(globalShortcut.isRegistered('Control+Alt+T'));
  chord('t', true);
  chord('t', false);
  assert.equal((await next('text')).text, 'draft fixture');
  const png = nativeImage.createFromPath(join(__dirname, 'icon.png')).toPNG();
  await clipboard.write([new ClipboardItem({ 'image/png': new Blob([png], { type: 'image/png' }) })]);
  for (const [key, name] of [['i', 'clipboard.png'], ['s', 'screenshot.png']]) {
    chord(key, true);
    chord(key, false);
    const action = await next('file');
    assert.equal(action.name, name);
    assert.ok(!nativeImage.createFromBuffer(Buffer.from(action.base64, 'base64')).isEmpty());
  }
  const created = once(app, 'browser-window-created');
  assert.ok(globalShortcut.isRegistered('Control+Alt+R'));
  chord('r', true);
  chord('r', false);
  const [, picker] = await created;
  const page = picker.webContents;
  await once(page, 'did-finish-load');
  const [x, y] = await page.executeJavaScript(`new Promise(resolve => {
    function loaded() {
      const img = document.querySelector('img');
      if (!img?.naturalWidth) return requestAnimationFrame(loaded);
      const r = img.getBoundingClientRect();
      resolve([Math.ceil(r.left), Math.ceil(r.top)]);
    }
    loaded();
  })`);
  assert.equal(await page.executeJavaScript('typeof bridgeHost + typeof require'), 'undefinedundefined');
  page.sendInputEvent({ type: 'mouseDown', x: x + 10, y: y + 12, button: 'left', clickCount: 1 });
  page.sendInputEvent({ type: 'mouseMove', x: x + 120, y: y + 100, modifiers: ['leftButtonDown'] });
  page.sendInputEvent({ type: 'mouseUp', x: x + 120, y: y + 100, button: 'left', clickCount: 1 });
  const region = await next('file');
  assert.equal(region.name, 'region.png');
  const { width, height } = nativeImage.createFromBuffer(Buffer.from(region.base64, 'base64')).getSize();
  assert.ok(width > 0 && height > 0 && width < 600 && height < 600);
  assert.ok(picker.isDestroyed());
  const canceled = once(app, 'browser-window-created');
  chord('r', true);
  chord('r', false);
  const [, cancelPanel] = await canceled;
  const closed = once(cancelPanel, 'closed');
  await once(cancelPanel, 'show');
  cancelPanel.webContents.sendInputEvent({ type: 'keyDown', keyCode: 'Escape' });
  await closed;
  assert.equal(await evaluate('received.length'), 0);
  await checkDownload(window, evaluate);
}

async function checkDownload(window, evaluate) {
  const file = join(app.getPath('userData'), 'saved-fixture.txt');
  const session = window.webContents.session;
  const saved = new Promise(resolve => session.once('will-download', (_, item) => {
    item.setSavePath(file);
    item.once('done', (_, result) => resolve(result));
  }));
  await evaluate(`{
    const link = document.createElement('a');
    link.download = 'fixture.txt';
    link.href = URL.createObjectURL(new Blob(['smoke fixture']));
    link.click();
  }`);
  assert.equal(await saved, 'completed');
  assert.equal(require('node:fs').readFileSync(file, 'utf8'), 'smoke fixture');
}

async function checkConnections(window, evaluate) {
  const page = window.webContents;
  const reload = async () => {
    const loaded = once(page, 'did-finish-load');
    page.reload();
    await loaded;
  };
  // Exercise the renderer and real storage without contacting a server.
  await evaluate(`
    window.field = id => document.getElementById(id);
    window.fetch = async (url, options) => {
      if (url.origin !== 'http://localhost:8011' || !url.pathname.startsWith('/api/plugins/hermes-clients/v1/') ||
          options.headers.Authorization !== 'Bearer smoke-access-secret') return new Response(null, {status:503});
      switch (url.pathname.split('/').pop()) {
        case 'hello': return Response.json({version:1, identity:'smoke', seq:0});
        case 'sessions': return Response.json({sessions:window.testChats || []});
        case 'activity': return Response.json({sessions:window.testActivity || {}, commands:[]});
        case 'coordinator': return Response.json({topics:[{id:1,task_id:'a',title:'Review estimates',
          state:'unread',status:'ready',text:'Review estimates',version:1,worker:'',updates:[],history:[]}],messages:[]});
        case 'events': return new Response(new ReadableStream({
          start(controller) {
            window.sendEvent = event => controller.enqueue(new TextEncoder().encode('data: ' + JSON.stringify(event) + '\\n\\n'));
            options.signal.onabort = () => controller.close();
          }
        }));
        default: return Response.json({});
      }
    };
    window.joinServer = address => {
      field('origin').value = address;
      field('key').value = 'smoke-access-secret';
      return field('connect').onsubmit(new Event('submit'));
    };
    joinServer('http://LOCALHOST:8011/')`);
  assert.equal(await evaluate(`document.querySelector('#rail h1').innerText`), 'Chats');
  assert.equal(await evaluate(`field('desk').hidden`), false);
  assert.doesNotMatch(await evaluate(`JSON.stringify([localStorage, sessionStorage])`), /smoke-access-secret/);
  await evaluate(`window.chatBar = field('compose').querySelector('.compose-main'); field('mode-coordinator').click()`);
  await evaluate(`new Promise((resolve,reject) => {
    const ready = () => field('coordinator')?.innerText.includes('Review estimates');
    if (ready()) return resolve();
    const watcher = new MutationObserver(() => { if (ready()) { watcher.disconnect(); resolve(); } });
    watcher.observe(document.body, {childList:true,subtree:true,characterData:true});
    setTimeout(() => { watcher.disconnect(); reject(Error('Topic not rendered')); }, 2500);
  })`);
  assert.equal(await evaluate(`field('rail').getClientRects().length`), 0);
  assert.ok(await evaluate(`field('coordinator').contains(chatBar) && chatBar.getBoundingClientRect().height > 0`));
  await evaluate(`field('mode-chats').click()`);
  assert.ok(await evaluate(`field('thread').contains(chatBar)`));
  assert.equal(await evaluate(`field('desk').hidden`), false);
  assert.equal(await evaluate(`field('coordinator')`), null);
  // Wait for the draft to load from IndexedDB before testing quick entry.
  await evaluate(`new Promise(resolve => {
    const input = document.querySelector('#compose textarea');
    if (!input.disabled) return resolve();
    const observer = new MutationObserver(() => {
      if (!input.disabled) { observer.disconnect(); resolve(); }
    });
    observer.observe(input, {attributes:true, attributeFilter:['disabled']});
  })`);
  await evaluate(`field('settings').focus()`);
  window.hide();
  quickEntry(window);
  assert.ok(window.isVisible());
  await evaluate(`new Promise(resolve => {
    const input = document.querySelector('#compose textarea');
    if (document.activeElement === input) return resolve();
    input.addEventListener('focus', () => resolve(), {once:true});
  })`);
  click('connections', window);
  await evaluate(`new Promise(resolve => {
    const dialog = field('preferences');
    if (dialog.open) return resolve();
    const observer = new MutationObserver(() => { observer.disconnect(); resolve(); });
    observer.observe(dialog, {attributes:true, attributeFilter:['open']});
  })`);
  assert.equal(await evaluate(`field('settings').getAttribute('aria-label')`), 'Settings');
  assert.ok(await evaluate(`field('settings').querySelector('svg').getBoundingClientRect().width > 0`));
  const preferences = await evaluate(`field('preferences').innerText`);
  for (const section of ['Settings', 'Quick voice', 'Notifications', 'Connections', 'Connected']) {
    assert.ok(preferences.includes(section), section);
  }
  const ready = () => evaluate(`new Promise(resolve => {
    const input = field('voice-silence');
    if (!input.disabled) return resolve();
    const observer = new MutationObserver(() => {
      if (!input.disabled) { observer.disconnect(); resolve(); }
    });
    observer.observe(input, {attributes:true, attributeFilter:['disabled']});
  })`);
  await ready();
  assert.equal(await evaluate(`field('voice-silence')?.value`), '3');
  await evaluate(`field('voice-silence').value = '5';
    field('voice-silence').dispatchEvent(new Event('change', { bubbles: true }))`);
  await ready();
  assert.doesNotMatch(await evaluate(`field('preferences').innerText`), /browser|Webapp/i);
  assert.equal(await evaluate(`field('edit-server').click(); document.activeElement.id`), 'origin');
  assert.equal(await evaluate(`field('key').value`), '');
  await evaluate(`joinServer('http://localhost:8012')`);
  assert.match(await evaluate(`field('problem').innerText`), /503.*plugin/i);
  assert.equal(await evaluate(`field('key').value`), 'smoke-access-secret', 'retry after server failure');
  assert.doesNotMatch(await evaluate(`JSON.stringify([localStorage, sessionStorage])`), /smoke-access-secret/);
  await evaluate(`field('origin').value = 'http://localhost:8011'; field('origin').dispatchEvent(new Event('input'))`);
  assert.equal(await evaluate(`field('key').value`), '', 'do not transfer the token to another server');
  await evaluate(`joinServer('http://localhost:8011');`);
  assert.equal(await evaluate(`field('key').value`), '');
  await evaluate(`field('settings').click()`);
  await ready();
  assert.equal(await evaluate(`field('voice-silence').value`), '5', 'Quick voice delay after reconnect');
  // Test the real stream -> desktop IPC -> renderer path without posting a system notification.
  const { Notification } = require('electron');
  const supported = Notification.isSupported;
  Notification.isSupported = () => false;
  try {
    assert.deepEqual(await evaluate(`(async () => {
      const seen = [];
      field('alerts').checked = true;
      window.testChats = [{id:'sample', title:'Sample', unread:1, firstUnreadId:'m', lastId:'m'}];
      window.testActivity = {sample:{running:false, status:'idle', agents:[], processes:[], requests:[]}};
      return new Promise(resolve => {
        const off = bridgeHost.onAction(event => {
          if (event.type !== 'chime') return;
          seen.push(event.cue);
          if (seen.length === 1) sendEvent({seq:2, session:'sample', type:'done'});
          else { off(); resolve(seen); }
        });
        sendEvent({seq:1, session:'sample', type:'attention', request:true});
      });
    })()`), ['request', 'done']);
  } finally { Notification.isSupported = supported; }
  await evaluate(`field('disconnect').click()`);
  assert.equal(await evaluate(`field('server-status').innerText`), 'Disconnected');
  await evaluate(`joinServer('http://localhost:8012')`);
  await reload();
  assert.equal(await evaluate(`document.querySelector('#origin').value`), 'http://localhost:8011');
  assert.equal(await evaluate(`document.querySelector('#key').value`), '');
  await evaluate(`document.querySelector('#forget').click()`);
  await reload();
  assert.equal(await evaluate(`document.querySelector('#origin').value`), '');
}

async function check(window) {
  const page = window.webContents;
  const evaluate = source => page.executeJavaScript(source);
  assert.equal(await evaluate('location.origin'), 'bridge://app');
  assert.equal(await evaluate('isSecureContext'), true);
  assert.equal(await evaluate('typeof require'), 'undefined');
  assert.equal(page.getURL(), 'bridge://app/workspace.html');
  assert.equal(await evaluate(`document.querySelector('#login h1').innerText`), 'Connections');
  assert.equal(await evaluate(`document.querySelector('#join').innerText`), 'Connect');
  assert.deepEqual(await evaluate(`Array.from(document.querySelectorAll('#connect label'), l => l.innerText)`),
    ['Server address', 'Access token']);
  assert.match(await evaluate(`document.querySelector('#connect').innerText`), /Hermes server/);
  assert.equal(await evaluate('!!navigator.windowControlsOverlay?.visible'), process.platform !== 'linux');
  assert.equal(await evaluate(`document.querySelectorAll('#window-controls button svg').length`),
    process.platform === 'linux' ? 3 : 0);
  assert.equal(await evaluate(`getComputedStyle(document.querySelector('#desktop-titlebar')).webkitAppRegion`), 'drag');
  assert.equal(await evaluate(`getComputedStyle(document.querySelector('#desktop-menu')).webkitAppRegion`), 'no-drag');
  assert.equal(await evaluate(`document.querySelector('#desktop-menu').getAttribute('aria-expanded')`), 'false');
  window.focus();
  await evaluate(`new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve())))`);
  const point = await evaluate(`(() => {
    const { x, y, width, height } = document.querySelector('#desktop-menu').getBoundingClientRect();
    return { x: Math.round(x + width / 2), y: Math.round(y + height / 2) };
  })()`);
  for (const type of ['mouseDown', 'mouseUp']) {
    page.sendInputEvent({ type, ...point, button: 'left', clickCount: 1 });
  }
  await evaluate(`new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve())))`);
  assert.equal(await evaluate(`document.activeElement.getAttribute('role')`), 'menuitem');
  const labels = await evaluate(`document.querySelector('#desktop-actions').innerText`);
  assert.match(labels, /Settings/);
  assert.doesNotMatch(labels, /Draft|Show Hermes Clients|New window|New floating assistant|Inbox|Drag downloaded files/i);
  const { appItems, groups } = commands();
  assert.ok(!Menu.buildFromTemplate([...appItems, ...groups]).getMenuItemById('downloads'));
  const press = async keyCode => {
    await evaluate(`window.keyReleased = new Promise(resolve =>
      window.addEventListener('keyup', () => resolve(), {capture:true, once:true})); void 0`);
    for (const type of ['keyDown', 'keyUp']) page.sendInputEvent({type, keyCode});
    await evaluate('keyReleased');
  };
  await press('End');
  assert.equal(await evaluate(`document.activeElement.innerText`), 'Quit');
  await press('Down');
  assert.equal(await evaluate(`document.activeElement.innerText`), 'Settings…');
  await press('Escape');
  assert.equal(await evaluate(`document.activeElement.id`), 'desktop-menu');
  assert.equal(await evaluate(`document.querySelector('#desktop-actions').matches(':popover-open')`), false);
  await press('Up');
  await press('Up');
  assert.equal(await evaluate(`document.activeElement.id`), 'desktop-pin');
  await evaluate(`document.activeElement.click()`);
  assert.equal(window.isAlwaysOnTop(), false, 'synthetic clicks cannot run desktop commands');
  await press('Up');
  await press('Up');
  const activated = once(page.ipc, 'bridge:menu');
  await press('Space');
  assert.equal((await activated)[1], 'pin');
  assert.equal(await evaluate(`document.activeElement.id`), 'desktop-menu');
  assert.equal(window.isAlwaysOnTop(), true, 'trusted keyboard activation');
  window.setAlwaysOnTop(false);
  assert.equal(await evaluate(`document.querySelector('#title-tools')?.childElementCount`), 0);
  assert.equal(await evaluate(`document.querySelector('#desktop-title').textContent`), 'Hermes Clients');
  await evaluate(`window.originalTitle = document.querySelector('#title').textContent;
    document.querySelector('#desk').hidden = false;
    document.querySelector('#title').textContent = '<Chat>'`);
  assert.equal(await evaluate(`document.querySelector('#desktop-title').innerHTML`), '&lt;Chat&gt;');
  await evaluate(`document.querySelector('#desk').hidden = true;
    document.querySelector('#title').textContent = originalTitle`);
  assert.equal(await evaluate(`document.querySelector('#desktop-title').textContent`), 'Hermes Clients');
  if (process.platform !== 'darwin') assert.equal(Menu.getApplicationMenu(), null);
  if (process.argv.includes('--titlebar-only')) {
    if (process.platform === 'linux') {
      assert.equal(window.isResizable(), true);
      assert.equal(await evaluate(`getComputedStyle(document.querySelector('#window-controls')).webkitAppRegion`), 'no-drag');
      await evaluate(`document.querySelector('#desktop-close').click()`);
      assert.ok(window.isVisible());
      async function activate(id, event) {
        const point = await evaluate(`new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => {
          const rect = document.querySelector('#desktop-${id}').getBoundingClientRect();
          resolve({ x: Math.round(rect.x + rect.width / 2), y: Math.round(rect.y + rect.height / 2) });
        })))`);
        const done = once(window, event);
        for (const type of ['mouseDown', 'mouseUp']) page.sendInputEvent({ type, ...point, button: 'left', clickCount: 1 });
        await done;
      }
      // Bare Xvfb has no window manager to acknowledge state changes.
      if (process.argv.includes('--with-wm')) {
        await activate('maximize', 'maximize');
        assert.equal(await evaluate(`document.querySelector('#desktop-maximize').ariaLabel`), 'Restore');
        await activate('maximize', 'unmaximize');
        assert.equal(await evaluate(`document.querySelector('#desktop-maximize').ariaLabel`), 'Maximize');
        const blurred = once(window, 'blur');
        await activate('minimize', 'minimize');
        await blurred;
        const focused = once(window, 'focus');
        window.restore();
        await focused;
      }
      click('background', window);
      await activate('close', 'hide');
      assert.ok(!window.isDestroyed() && !window.isVisible());
    }
    return;
  }
  assert.equal(await evaluate(`document.querySelector('#connect a[href]') === null`), true);
  assert.equal(await evaluate(`typeof document.getElementById('connect').onsubmit`), 'function');
  assert.deepEqual(await evaluate('Object.keys(bridgeHost).sort()'), ['certificate', 'customWindowControls', 'notify', 'onAction', 'openExternal', 'update']);
  assert.equal(await evaluate('typeof ipcRenderer'), 'undefined');
  assert.ok((await net.fetch('bridge://app/vendor/markdown.js')).ok);
  assert.equal((await net.fetch('bridge://app/package.json')).status, 404);
  // Stop the browser's preflight before it leaves Chromium. No HTTP listener needed.
  let preflight;
  page.session.webRequest.onBeforeSendHeaders((request, done) => {
    preflight = [request.method, request.requestHeaders.Origin];
    done({ cancel: true });
  });
  await evaluate(`fetch('http://127.0.0.1:8080/api/plugins/hermes-clients/v1/sessions', {
    headers: { Authorization: 'test' },
  }).catch(() => {})`);
  assert.deepEqual(preflight, ['OPTIONS', 'bridge://app']);
  page.session.webRequest.onBeforeSendHeaders(null);

  await checkConnections(window, evaluate);
  await evaluate(`history.replaceState(null, '', '#session=smoke')`);
  assert.ok(await media(evaluate, { audio: true }));
  assert.ok(!await media(evaluate, { video: true }));
  assert.ok(!await media(evaluate, { audio: true, video: true }));
  await evaluate(`window.action = new Promise(resolve => {
    window.unsubscribe = bridgeHost.onAction(resolve);
  }); void 0`);
  quickEntry(window);
  assert.deepEqual(await evaluate('window.action'), { type: 'new' });
  await evaluate('unsubscribe()');
  if (process.argv.includes('--isolated-x11')) await checkX11(window, evaluate);

  click('opacity-75', window);
  if (process.platform === 'win32') assert.ok(Math.abs(window.getOpacity() - 0.75) < 0.01);
  if (process.argv.includes('--isolated-x11')) {
    const id = String(window.getNativeWindowHandle().readUInt32LE());
    const { execFile } = require('node:child_process');
    const xprop = require('node:util').promisify(execFile);
    const deadline = Date.now() + 2000;
    let value;
    do {
      value = (await xprop('/usr/bin/xprop', ['-id', id, '_NET_WM_WINDOW_OPACITY'])).stdout;
    } while (!value.includes('CARDINAL') && Date.now() < deadline);
    assert.ok(value.includes(String(Math.round(0xffffffff * 0.75))), value);
  }

  assert.equal(await evaluate('document.title'), 'Hermes Clients');
  assert.equal(await evaluate('document.styleSheets.length > 0'), true);
  assert.ok(globalShortcut.isRegistered('Control+Alt+Space'));
  for (const asset of ['index.html', 'api.js', 'app.js', 'styles.css', 'client.test.mjs']) {
    assert.equal((await net.fetch('bridge://app/' + asset)).status, 404, asset);
  }

  assert.equal(await evaluate(`window.open('client.js') === null`), true);
  const blocked = new Promise(resolve => {
    page.once('will-frame-navigate', event => resolve(event.defaultPrevented));
  });
  await evaluate(`location.href = 'index.html'`);
  assert.equal(await blocked, true);

  click('background', window);
  window.close();
  assert.ok(!window.isDestroyed() && !window.isVisible());
  quickEntry(window);
  assert.ok(window.isVisible());
}

function fail(error) {
  console.error(error);
  app.exit(1);
}

setTimeout(() => fail(new Error('Desktop smoke test timed out')), 15000);
app.once('browser-window-created', (_, window) => {
  window.webContents.once('did-finish-load', () => {
    setImmediate(() => check(window).then(() => app.quit(), fail));
  });
});
const { commands } = require('./main.cjs');
