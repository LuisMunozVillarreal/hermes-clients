const { contextBridge, ipcRenderer } = require('electron');

const dev = process.isMainFrame && process.argv.includes('--bridge-dev');
if (dev) ipcRenderer.on('bridge:css', () => {
  for (const link of document.querySelectorAll('link[rel=stylesheet]')) {
    const url = new URL(link.href);
    if (url.protocol !== 'bridge:') continue;
    url.searchParams.set('revision', Date.now());
    link.href = url.href;
  }
});

if (process.isMainFrame && location.href === 'bridge://app/index.html') {
  ipcRenderer.on('bridge:compose', () => window.dispatchEvent(new Event('bridge:compose')));
}

if (process.isMainFrame && location.href.split('#', 1)[0] === 'bridge://app/workspace.html') {
  const listeners = new Set();
  let pendingNew = false;
  function deliver(action) {
    for (const fn of listeners) fn(action);
  }
  ipcRenderer.on('bridge:compose', () => {
    if (listeners.size) deliver({ type: 'new' });
    else pendingNew = true;
  });
  ipcRenderer.on('bridge:action', (_, action) => deliver(action));
  contextBridge.exposeInMainWorld('bridgeHost', {
    ...(dev && {
      resume: () => ipcRenderer.invoke('bridge:resume'),
      remember: credentials => ipcRenderer.send('bridge:remember', credentials),
    }),
    onAction(fn) {
      if (typeof fn !== 'function') throw new TypeError('Expected an action listener');
      listeners.add(fn);
      if (listeners.size === 1) ipcRenderer.send('bridge:ready', true);
      if (pendingNew) {
        pendingNew = false;
        queueMicrotask(() => deliver({ type: 'new' }));
      }
      return () => {
        if (listeners.delete(fn) && listeners.size === 0) ipcRenderer.send('bridge:ready', false);
      };
    },
    update: status => ipcRenderer.send('bridge:status', status),
    notify: notice => ipcRenderer.send('bridge:notify', notice),
    openExternal: url => ipcRenderer.send('bridge:external', url),
  });
}
