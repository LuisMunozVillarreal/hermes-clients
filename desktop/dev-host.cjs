// Loaded only by the development supervisor. No credentials on disk, in URLs,
// command lines or environment variables. Each window has its own handoff.
const { app } = require('electron');
const { workspace, isWorkspace } = require('./policy.cjs');
const sessions = new WeakMap();

function bind(page, resume) {
  const trusted = event => event.senderFrame && event.senderFrame === page.mainFrame && isWorkspace(page.getURL());
  if (resume) sessions.set(page, resume);
  page.ipc.handle('bridge:resume', event => {
    if (!trusted(event)) return null;
    const saved = sessions.get(page);
    sessions.delete(page);
    return saved;
  });
  page.ipc.on('bridge:remember', (event, saved) => {
    if (!trusted(event)) return;
    if (saved) sessions.set(page, { origin: saved.origin, token: saved.token });
    else sessions.delete(page);
  });
  page.on('did-start-navigation', event => {
    if (event.isMainFrame && !isWorkspace(event.url)) sessions.delete(page);
  });
}

function start(windows, createWindow, refreshAssets) {
  process.on('disconnect', () => app.quit());
  process.on('message', message => {
    if (message.type === 'open') {
      if (!message.windows.length) createWindow();
      for (const { url, floating, saved } of message.windows) {
        if (isWorkspace(url)) createWindow(floating, false, url, saved);
        else createWindow(floating, false, workspace);
      }
      return;
    }
    if (message.type === 'restart') {
      const snapshot = Array.from(windows.keys(), win => ({
        url: win.webContents.getURL(), floating: win.isAlwaysOnTop(), saved: sessions.get(win.webContents),
      }));
      process.send({ type: 'restart', windows: snapshot }, () => app.quit());
      return;
    }
    if (message.type === 'reload') refreshAssets();
    for (const win of windows.keys()) {
      if (message.type === 'css') win.webContents.send('bridge:css');
      if (message.type === 'reload') win.webContents.reloadIgnoringCache();
    }
  });
  process.send({ type: 'ready' });
}

module.exports = { start, bind };
