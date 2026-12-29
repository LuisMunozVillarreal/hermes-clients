const { join } = require('node:path');
const { pathToFileURL } = require('node:url');
const { readFileSync, renameSync, writeFileSync } = require('node:fs');
const { execFile } = require('node:child_process');
const {
  app, BrowserWindow, clipboard, desktopCapturer, dialog, globalShortcut, Menu,
  net, Notification, protocol, screen, session, shell, Tray,
} = require('electron');
const { quickEntry } = require('./quick-entry.cjs');
const { assets, audio, external, isWorkspace, workspace, origin } = require('./policy.cjs');
const { integrations } = require('./integration.cjs');
const { launch, text, image, stage, clipboardPNG, cropBounds, savedDownload } = require('./share.cjs');
const { holdVoice, voiceKeys, voiceShortcut } = require('./voice.cjs');

const linux = process.platform === 'linux';
const wayland = linux && Boolean(process.env.WAYLAND_DISPLAY);
const x11 = linux && !wayland && Boolean(process.env.DISPLAY);
const icon = join(__dirname, 'icon.png');
const panelURL = 'bridge://tools/panel.html';
const windows = new Map();
const dev = !app.isPackaged && process.env.BRIDGE_DEV === '1' && process.send
  ? require('./dev-host.cjs') : null;
const voice = holdVoice();
const binding = (x11 || process.platform === 'win32') && voiceShortcut(globalShortcut, startVoice, voice.stop);
const initial = launch(process.argv);
let tray, active, recording, settings;
let quitting = false;
let background = initial.background;
let notifications = true;

function show(win) {
  if (win.isMinimized()) win.restore();
  win.show();
  win.focus();
}

function message(win, message) {
  if (!win.isDestroyed()) dialog.showMessageBox(win, { title: 'Hermes Clients', message, type: 'info' });
}

function target() {
  const focused = BrowserWindow.getFocusedWindow();
  return windows.has(focused) ? focused : active || windows.keys().next().value || createWindow();
}

function ready(win) {
  return windows.get(win)?.ready && isWorkspace(win.webContents.getURL());
}

function action(win, data) {
  if (ready(win)) win.webContents.send('bridge:action', data);
}

// Do not capture anything if the receiving workspace is unavailable. Async
// captures are tied to one subscription, not whichever window gains focus.
async function draft(capture, win = target()) {
  if (windows.get(win)?.panel) return;
  if (!ready(win)) {
    show(win);
    message(win, 'Connect to a Hermes server first, then try again.');
    return;
  }
  const subscription = windows.get(win).ready;
  try {
    const actions = await capture(win);
    if (!actions?.length || windows.get(win)?.ready !== subscription) return;
    show(win);
    for (const item of actions) action(win, item);
  } catch {
    message(win, 'Could not stage this item. Check clipboard contents, capture permissions or file size (10 local files, 16 MiB total).');
  }
}

// The preview has its own origin and no workspace or filesystem API.
function openPanel(parent, data, downloads) {
  const state = windows.get(parent);
  if (!state?.ready || state.panel) return null;
  show(parent);
  const panel = new BrowserWindow({
    parent, modal: true, show: false, width: downloads ? 480 : 1000, height: downloads ? 420 : 740,
    minWidth: 380, minHeight: 250, icon,
    webPreferences: { sandbox: true, contextIsolation: true, nodeIntegration: false, webSecurity: true,
      devTools: false, preload: join(__dirname, 'panel-preload.cjs') },
  });
  state.panel = panel;
  panel.setMenu(null);
  const page = panel.webContents;
  page.setWindowOpenHandler(() => ({ action: 'deny' }));
  page.on('will-frame-navigate', event => event.preventDefault());
  page.on('will-redirect', event => event.preventDefault());
  return new Promise((resolve, reject) => {
    function close() { if (!panel.isDestroyed()) panel.destroy(); }
    panel.once('closed', () => {
      state.panel = null;
      resolve(null);
      offer(parent);
    });
    page.once('render-process-gone', close);
    page.ipc.on('panel:close', close);
    page.ipc.on('panel:select', (event, value) => {
      if (!state.ready || !event.senderFrame || event.senderFrame !== page.mainFrame ||
          page.getURL() !== panelURL || !panel.isFocused()) return;
      if (downloads) {
        if (!Number.isInteger(value) || value < 0 || value >= downloads.length) return;
        const file = downloads[value].resolve();
        try {
          if (file) return page.startDrag({ file, icon });
        } catch { /* Report the same error without disclosing the path. */ }
        message(panel, 'Cannot drag this file. Check that it still exists and has not changed.');
        return;
      }
      resolve(value);
      close();
    });
    panel.loadURL(panelURL).then(() => {
      if (panel.isDestroyed() || page.getURL() !== panelURL) return close();
      page.send('panel:show', data);
      show(panel);
    }).catch(error => { reject(error); close(); });
  });
}

function trackDownload(_event, item, page, frame) {
  if (!frame || frame !== page?.mainFrame || item.getInitiatorOrigin() !== origin ||
      !item.getURL().startsWith(`blob:${origin}/`)) return;
  const win = BrowserWindow.fromWebContents(page);
  if (!ready(win)) return;
  const state = windows.get(win);
  const subscription = state.ready;
  item.once('done', (_event, result) => {
    if (result !== 'completed' || windows.get(win)?.ready !== subscription || !ready(win)) return;
    const entry = savedDownload(item.getSavePath(), item.getReceivedBytes());
    if (entry) {
      state.downloads.unshift(entry);
      state.downloads.splice(10);
    }
  });
}

async function showDownloads() {
  const win = target();
  if (!ready(win)) return message(win, 'Connect to a Hermes server first.');
  const entries = windows.get(win).downloads.filter(entry => entry.resolve());
  if (!entries.length) return message(win, 'Download a file in this workspace first.');
  try { await openPanel(win, { names: entries.map(entry => entry.name) }, entries); }
  catch { message(win, 'Could not open the download list.'); }
}

async function screenshot(win, region = false) {
  const subscription = windows.get(win).ready;
  const display = screen.getDisplayNearestPoint(screen.getCursorScreenPoint());
  const { width, height } = display.size;
  const scale = Math.min(display.scaleFactor, 4096 / Math.max(width, height));
  const sources = await desktopCapturer.getSources({
    types: ['screen'], thumbnailSize: { width: Math.round(width * scale), height: Math.round(height * scale) },
  });
  const source = sources.length === 1 ? sources[0] : sources.find(s => s.display_id === String(display.id));
  const capture = source?.thumbnail;
  if (!region) return [image('screenshot.png', capture)];
  if (windows.get(win)?.ready !== subscription) return [];
  if (!capture || capture.isEmpty()) throw new Error('No screen image');
  const points = await openPanel(win, { preview: capture.toDataURL() });
  const rect = cropBounds(capture.getSize(), points);
  return rect ? [image('region.png', capture.crop(rect))] : [];
}

async function choose(win) {
  const { filePaths } = await dialog.showOpenDialog(win, { properties: ['openFile', 'multiSelections'] });
  return stage(filePaths);
}

function receive(files) {
  const win = target();
  show(win);
  if (!files.length) return;
  const state = windows.get(win);
  if (state.pending.length + files.length > 10) {
    message(win, 'Choose up to 10 files at a time.');
    return;
  }
  state.pending.push(...files);
  offer(win);
}

function offer(win) {
  const state = windows.get(win);
  if (!ready(win) || !state.pending.length || state.prompting || state.panel) return;
  state.prompting = true;
  const paths = state.pending.splice(0);
  draft(async () => {
    const { response } = await dialog.showMessageBox(win, {
      title: 'Send to Hermes Clients', message: 'Add these files to your current draft?',
      detail: paths.join('\n'), buttons: ['Cancel', 'Add to draft'], defaultId: 0, cancelId: 0,
    });
    return response === 1 ? stage(paths) : [];
  }, win).finally(() => {
    state.prompting = false;
    offer(win);
  });
}

function startVoice(key) {
  const win = target();
  show(win);
  if (!ready(win) || recording || windows.get(win).panel) return;
  voice.start(type => {
    recording = type === 'voiceStart' ? win : null;
    action(win, { type });
  }, () => message(win, 'Voice shortcut unavailable. Use the microphone in the composer.'), key);
}

function voicePreference() { return join(app.getPath('userData'), 'voice-key'); }

function changeVoice(key) {
  if (!binding.set(key)) message(target(), 'That voice shortcut is unavailable. Choose another key.');
  else {
    try {
      const path = voicePreference();
      const temp = `${path}.${process.pid}.tmp`;
      writeFileSync(temp, key, { mode: 0o600, flag: 'wx' });
      renameSync(temp, path);
    } catch { message(target(), 'Could not save the voice shortcut. This change only applies until you quit.'); }
  }
  refreshTray();
}

function opacity(win, percent) {
  if (x11) {
    // Electron's setOpacity is a no-op on Linux. Ask the X11 compositor.
    const id = String(win.getNativeWindowHandle().readUInt32LE());
    execFile('/usr/bin/xprop', ['-id', id, '-f', '_NET_WM_WINDOW_OPACITY', '32c',
      '-set', '_NET_WM_WINDOW_OPACITY', String(Math.round(0xffffffff * percent / 100))], error => {
      if (error) message(win, 'Opacity needs xprop and a compositing X11 desktop.');
    });
  } else win.setOpacity(percent / 100);
}

function report(status = {}) {
  const n = field => Number.isSafeInteger(status[field]) && status[field] > 0 ? status[field] : 0;
  return [status.connected === true ? 'Connected' : 'Offline', `${n('unread')} unread`,
    `${n('running')} running`, `${n('agents')} agents`, `${n('processes')} processes`,
    `${n('approvals')} approvals`, `${n('questions')} questions`].join(' · ');
}

function notify(win, data) {
  if (!notifications || !Notification.isSupported() || typeof data?.session !== 'string' ||
      typeof data.title !== 'string' || typeof data.body !== 'string') return;
  const subscription = windows.get(win).ready;
  const notice = new Notification({ icon, title: data.title.slice(0, 96), body: data.body.slice(0, 240) });
  notice.once('click', () => {
    if (windows.get(win)?.ready !== subscription || !ready(win)) return;
    show(win);
    action(win, { type: 'open', session: data.session });
  });
  notice.show();
}

function bind(win, state) {
  const page = win.webContents;
  function disconnect() {
    if (recording === win) voice.stop();
    state.ready = null;
    state.downloads.length = 0;
    state.panel?.destroy();
  }
  page.on('render-process-gone', disconnect);
  page.setWindowOpenHandler(() => ({ action: 'deny' }));
  page.on('will-frame-navigate', event => {
    if (!event.isMainFrame || event.initiator !== page.mainFrame ||
        event.url !== workspace) event.preventDefault();
  });
  page.on('will-redirect', event => event.preventDefault());
  page.on('did-start-navigation', event => {
    if (!event.isMainFrame || event.isSameDocument) return;
    disconnect();
    state.connected = state.subscribed = false;
    state.status = report();
    refreshTray();
  });
  page.ipc.handle('bridge:certificate', async (event, operation, server) => {
    const valid = () => !page.isDestroyed() && event.senderFrame && event.senderFrame === page.mainFrame && isWorkspace(page.getURL());
    if (!valid()) return { error: 'invalid' };
    return trust.manage(operation, server, async fingerprint => {
      if (!valid()) return false;
      const { response } = await dialog.showMessageBox(win, {
        title: 'Hermes Clients', type: 'warning', message: 'Trust this server certificate?',
        detail: `${server}\n\nUnknown issuer. Verify this SHA-256 fingerprint with the server owner before connecting:\n\n${fingerprint}\n\nOnly Hermes Clients will remember this certificate for this address.`,
        buttons: ['Cancel', 'Trust and connect'], defaultId: 0, cancelId: 0, noLink: true,
      });
      return response === 1 && valid();
    }).catch(() => ({ error: 'unavailable' }));
  });
  function on(channel, fn) {
    page.ipc.on('bridge:' + channel, (event, value) => {
      if (event.senderFrame && event.senderFrame === page.mainFrame && isWorkspace(page.getURL())) fn(value);
    });
  }
  function syncReceiver() {
    if (state.subscribed && state.connected) {
      state.ready ??= Symbol();
      offer(win);
    } else disconnect();
  }
  on('ready', subscribed => {
    state.subscribed = subscribed === true;
    syncReceiver();
  });
  on('status', status => {
    if (!status || typeof status !== 'object') return;
    state.connected = status.connected === true;
    syncReceiver();
    const next = report(status);
    if (next === state.status) return;
    state.status = next;
    refreshTray();
  });
  page.on('before-input-event', (event, input) => {
    if (input.type !== 'keyDown' || input.alt || input.shift || input.isAutoRepeat ||
        !(process.platform === 'darwin' ? input.meta : input.control) ||
        !win.isFocused() || state.panel || !isWorkspace(page.getURL())) return;
    switch (input.key.toLowerCase()) {
      case ',': event.preventDefault(); return page.send('bridge:action', { type: 'connections' });
      case 'w': event.preventDefault(); return win.close();
      case 'q': event.preventDefault(); return app.quit();
    }
  });
  on('menu', id => {
    if (!win.isFocused() || state.panel) return;
    switch (id) {
      case 'settings': return win.webContents.send('bridge:action', { type: 'connections' });
      case 'activity': return draft(() => [{ type: 'activity' }], win);
      case 'downloads': return showDownloads();
      case 'pin': return win.setAlwaysOnTop(!win.isAlwaysOnTop());
      case 'quit': return app.quit();
    }
  });
  on('notify', data => notify(win, data));
  on('external', value => {
    const url = external(value);
    if (url) shell.openExternal(url).catch(() => message(win, 'Could not open this link.'));
  });
}

function createWindow(floating = false, hidden = false, entry = workspace, resume = null) {
  const win = new BrowserWindow({
    title: 'Hermes Clients', icon, titleBarStyle: 'hidden',
    titleBarOverlay: { color: '#121419', symbolColor: '#eceef6', height: 38 },
    width: floating ? 430 : 1080, height: floating ? 610 : 760,
    minWidth: 340, minHeight: 360, alwaysOnTop: floating, resizable: true, show: !hidden,
    webPreferences: {
      sandbox: true, contextIsolation: true, nodeIntegration: false, webSecurity: true,
      spellcheck: false, preload: join(__dirname, 'preload.cjs'),
      additionalArguments: dev ? ['--bridge-dev'] : [],
    },
  });
  const state = { ready: null, pending: [], downloads: [], status: report() };
  windows.set(win, state);
  active = win;
  bind(win, state);
  dev?.bind(win.webContents, resume);
  win.on('focus', () => { active = win; refreshTray(); });
  win.on('close', event => {
    state.panel?.destroy();
    if (recording === win) voice.stop();
    if (!quitting && background && tray && windows.size === 1) {
      event.preventDefault();
      win.hide();
    }
  });
  win.on('closed', () => {
    windows.delete(win);
    if (active === win) active = windows.keys().next().value;
    refreshTray();
  });
  win.loadURL(entry).catch(() => message(win, 'Hermes Clients could not load.'));
  refreshTray();
  return win;
}

const quick = () => quickEntry(target());
const clipboardText = () => draft(async () => [text(await clipboard.readText())]);
const clipboardImage = () => draft(async () => [await clipboardPNG(await clipboard.read())]);
const file = () => draft(choose);
const shot = () => draft(screenshot);
const keys = new Map([
  ['Space', quick], ['T', clipboardText], ['I', clipboardImage], ['O', file], ['S', shot],
  ['R', () => draft(win => screenshot(win, true))],
]);

function commands() {
  function shortcut(label, key) {
    const combo = `Control+Alt+${key}`;
    const available = globalShortcut.isRegistered(combo);
    return { label: `${label} (${combo}${available ? '' : ', unavailable'})`, click: keys.get(key) };
  }
  const appItems = [
    { label: 'Show Hermes Clients', click: () => show(target()) },
    { label: 'Chat activity and requests', click: () => draft(() => [{ type: 'activity' }]) },
    { type: 'separator' },
    { label: 'Settings…', accelerator: 'CmdOrCtrl+,', id: 'connections', click: () => {
      const win = target();
      if (!isWorkspace(win.webContents.getURL())) return createWindow();
      show(win);
      // Connection settings must remain reachable when the stream is offline.
      win.webContents.send('bridge:action', { type: 'connections' });
    } },
  ];
  const draftItems = [
    shortcut('New draft', 'Space'),
    { type: 'separator' },
    shortcut('Draft clipboard text', 'T'),
    ...(x11 ? [{ label: 'Draft selected text', click: () => draft(async () => [text(await clipboard.selection.readText())]) }] : []),
    shortcut('Attach clipboard image', 'I'),
    shortcut('Attach files…', 'O'),
    shortcut('Attach screenshot of current display', 'S'),
    shortcut('Select screen region…', 'R'),
    { type: 'separator' },
    { label: !binding ? 'Voice hold unavailable: use the composer' : binding.key === 'Off'
      ? 'Voice hold off: choose a shortcut in Desktop' : `Hold Control+Alt+${binding.key} for a voice draft`, enabled: false },
    { label: 'Stop voice hold', click: () => voice.stop() },
  ];
  const windowItems = [
    { label: 'Toggle always on top', click: () => target().setAlwaysOnTop(!target().isAlwaysOnTop()) },
    { label: 'Window opacity', enabled: !wayland, submenu: [100, 90, 75, 60, 45].map(percent => ({
      label: `${percent}%`, id: `opacity-${percent}`, click: () => opacity(target(), percent),
    })) },
    { type: 'separator' },
    { label: 'Drag downloaded files…', id: 'downloads', click: showDownloads },
  ];
  return {
    appItems,
    groups: [
      { label: 'Capture', submenu: draftItems },
      { label: 'Window', submenu: windowItems },
      { label: 'Desktop', submenu: options() },
    ],
  };
}

function options() {
  const items = [
    { id: 'background', label: 'Keep running when the last window closes', type: 'checkbox', checked: background,
      enabled: Boolean(tray), click: item => { background = item.checked; refreshTray(); } },
    { label: 'Desktop notifications', type: 'checkbox', checked: notifications,
      enabled: Notification.isSupported(), click: item => { notifications = item.checked; refreshTray(); } },
  ];
  if (binding) items.push({ label: 'Voice hold shortcut', submenu: ['Off', ...voiceKeys].map(key => ({
    label: key === 'Off' ? key : `Control+Alt+${key}`, type: 'radio', id: `voice-${key}`,
    checked: key === binding.key, click: () => changeVoice(key),
  })) });
  for (const [name, label] of [['login', 'Start in tray at login'], ['send', 'Add Send to Hermes Clients to file manager']]) {
    const option = settings[name];
    if (!option) continue;
    items.push({ label, type: 'checkbox', checked: option.enabled(), click: item => {
      try { option.set(item.checked); }
      catch { message(target(), 'Could not change this integration. Check file permissions and conflicting shortcuts.'); }
      refreshTray();
    } });
  }
  return items;
}

function refreshTray() {
  if (!tray || quitting) return;
  const status = windows.get(active)?.status || report();
  const { appItems, groups } = commands();
  tray.setToolTip(`Hermes Clients · ${status}`);
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: status, enabled: false }, ...appItems, { type: 'separator' }, ...groups,
    { label: 'Switch window', submenu: [...windows].map(([win, state], i) => ({
      label: `Window ${i + 1} · ${state.status}`, click: () => { if (!win.isDestroyed()) show(win); },
    })) },
    { type: 'separator' }, { label: 'Quit', click: () => app.quit() },
  ]));
}

// Keep system integrations and capture commands in the native tray only.
module.exports = { commands };

protocol.registerSchemesAsPrivileged([{
  scheme: 'bridge', privileges: { standard: true, secure: true, supportFetchAPI: true },
}]);
if (wayland) app.commandLine.appendSwitch('enable-features', 'GlobalShortcutsPortal');
if (process.platform === 'win32') app.setAppUserModelId('Hermes.Clients');

let trust;
function start() {
  trust = require('./trust.cjs').certificates(join(app.getPath('userData'), 'server-pins'));
  let files;
  function refreshAssets() {
    files = assets(join(__dirname, '../web'));
    files.set(panelURL, pathToFileURL(join(__dirname, 'panel.html')).href);
  }
  refreshAssets();
  protocol.handle('bridge', request => {
    const url = new URL(request.url);
    if (url.host === 'app' && url.pathname.startsWith('/api/')) return trust.forward(request, url).catch(() => Response.error());
    url.search = url.hash = '';
    const file = files.get(url.href);
    return file && request.method === 'GET' ? net.fetch(file) : new Response(null, { status: 404 });
  });
  session.defaultSession.on('will-download', trackDownload);
  session.defaultSession.setPermissionCheckHandler((page, permission, requester, details) =>
    audio(page?.getURL(), permission, details, requester));
  session.defaultSession.setPermissionRequestHandler((page, permission, respond, details) =>
    respond(audio(page?.getURL(), permission, details)));
  settings = integrations({ platform: process.platform, exe: process.execPath, shell,
    app: app.isPackaged ? null : app.getAppPath(), home: app.getPath('home'), env: process.env });
  for (const [key, callback] of keys) {
    if (!globalShortcut.register(`Control+Alt+${key}`, callback)) {
      console.warn(`Hermes Clients: Control+Alt+${key} is unavailable.`);
    }
  }
  if (binding) {
    let key;
    try { key = readFileSync(voicePreference(), 'utf8'); }
    catch (error) { key = error.code === 'ENOENT' ? 'V' : 'Off'; }
    if (!binding.set(key)) console.warn('Hermes Clients: voice shortcut unavailable. Choose another in Desktop.');
  }
  try {
    tray = new Tray(icon);
    tray.on('click', () => show(target()));
  } catch { background = false; }
  refreshTray();
  // macOS needs a native Edit menu for standard text shortcuts.
  Menu.setApplicationMenu(process.platform === 'darwin' ? Menu.buildFromTemplate([
    { label: 'Hermes Clients', submenu: [{ role: 'close' }, { role: 'quit' }] }, { role: 'editMenu' },
  ]) : null);
  if (dev) dev.start(windows, createWindow, refreshAssets);
  else createWindow(false, background && !initial.files.length);
  if (initial.files.length) receive(initial.files);
}

require('./profile.cjs').selectProfile(app);
if (!app.requestSingleInstanceLock({ files: initial.files })) app.quit();
else {
  app.on('second-instance', (_event, _argv, _cwd, data) => receive(data.files || []));
  app.on('before-quit', () => { quitting = true; voice.stop(); });
  app.on('will-quit', () => { globalShortcut.unregisterAll(); tray?.destroy(); });
  app.on('window-all-closed', () => app.quit());
  app.whenReady().then(start).catch(() => {
    console.error('Unable to start Hermes Clients.');
    app.exit(1);
  });
}
