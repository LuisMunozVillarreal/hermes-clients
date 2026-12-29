import { spawn } from 'node:child_process';
import { relative, resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';
import electron from 'electron';
import { RendererConfigFactory } from 'electron-vite';
import { createServer } from 'vite';

const desktop = import.meta.dirname;
const web = resolve(desktop, '../web');

// Keep bridge://app, including its permission checks and gateway CORS policy.
// Vite watches both trees in middleware mode. IPC replaces the HTTP/HMR socket.
export async function startDev({ entry = '.', args = [] } = {}) {
  const config = await new RendererConfigFactory({
    root: web, appType: 'custom', publicDir: false,
    build: { rolldownOptions: { input: resolve(web, 'workspace.html') } },
    cacheDir: resolve(desktop, 'node_modules/.vite'), optimizeDeps: { noDiscovery: true },
    server: { middlewareMode: true, hmr: false },
  }, { configFile: false, envDir: false }, { root: desktop }).build();
  const server = await createServer(config);
  const { watcher } = server;
  let child, timer, pending = 0, ready = false, stopping = false;
  function flush() {
    if (!ready || !pending || !child.connected) return;
    const type = ['', 'css', 'reload', 'restart'][pending];
    pending = 0;
    if (type === 'restart') ready = false;
    console.log(`[hermes-clients] ${type}`);
    child.send({ type });
  }
  watcher.add(desktop);
  watcher.on('all', (event, file) => {
    if (!['add', 'unlink', 'change'].includes(event)) return;
    const local = relative(desktop, file);
    const renderer = relative(web, file);
    let update;
    if (!local.includes(sep) && /\.(cjs|html|png)$/.test(local) && !/^(dev-fixture|smoke)\.|\.test\./.test(local)) update = 3;
    else if (!renderer.startsWith('..') && !renderer.startsWith(`build${sep}`) && !/\.test\.|^\./.test(renderer)) update = event === 'change' && file.endsWith('.css') ? 1 : 2;
    else return;
    pending = Math.max(pending, update);
    clearTimeout(timer);
    timer = setTimeout(flush, 220);
  });
  function launch(windows = []) {
    let restart;
    child = spawn(electron, [entry, ...args], { cwd: desktop, stdio: ['inherit', 'inherit', 'inherit', 'ipc'],
      env: { ...process.env, BRIDGE_DEV: '1' } });
    child.on('message', message => {
      if (message.type === 'ready') {
        child.send({ type: 'open', windows });
        windows = [];
        ready = true;
        flush();
      } else if (message.type === 'restart') restart = message.windows;
    });
    child.on('error', error => console.error(error.message));
    child.once('close', async code => {
      ready = false;
      if (!stopping && restart && code === 0) return launch(restart);
      clearTimeout(timer);
      await server.close();
      process.exitCode = stopping ? 0 : code ?? 1;
    });
  }
  for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => {
    stopping = true;
    child.kill();
  });
  launch();
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await startDev();
