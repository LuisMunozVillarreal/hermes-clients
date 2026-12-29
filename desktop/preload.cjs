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

if (process.isMainFrame && location.href.split('#', 1)[0] === 'bridge://app/workspace.html') {
  // Do not expose a command API or accept IDs supplied by the page.
  document.addEventListener('DOMContentLoaded', () => {
    if (process.platform === 'linux') {
      for (const id of ['minimize', 'maximize', 'close']) {
        document.getElementById(`desktop-${id}`)?.addEventListener('click', event => {
          if (event.isTrusted) ipcRenderer.send('bridge:window', id);
        });
      }
      ipcRenderer.on('bridge:maximized', (_, maximized) => {
        const button = document.getElementById('desktop-maximize');
        button.title = button.ariaLabel = maximized ? 'Restore' : 'Maximize';
        button.toggleAttribute('data-maximized', maximized);
      });
    }
    for (const id of ['settings', 'activity', 'pin', 'quit']) {
      document.getElementById(`desktop-${id}`)?.addEventListener('click', event => {
        if (event.isTrusted && event.currentTarget.closest('#desktop-actions:popover-open')) {
          ipcRenderer.send('bridge:menu', id);
        }
      });
    }
  });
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
    customWindowControls: process.platform === 'linux',
    ...(dev && {
      resume: () => ipcRenderer.invoke('bridge:resume'),
      remember: credentials => ipcRenderer.send('bridge:remember', credentials),
    }),
    certificate: (operation, server) => ipcRenderer.invoke('bridge:certificate', operation, server),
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