import assert from 'node:assert/strict';
import { cpSync, existsSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, join } from 'node:path';
import { pathToFileURL } from 'node:url';

const root = mkdtempSync(join(tmpdir(), 'clients-dev-'));
const desktop = join(root, 'desktop');
const profile = join(root, 'profile');
process.on('exit', code => {
  try {
    if (!code) assert.ok(existsSync(join(root, 'passed')), 'Dev fixture exited before reconnecting');
  } finally {
    rmSync(root, { recursive: true, force: true, maxRetries: 5 });
  }
});

cpSync(import.meta.dirname, desktop, { recursive: true, filter: file => basename(file) !== 'node_modules' });
symlinkSync(join(import.meta.dirname, 'node_modules'), join(desktop, 'node_modules'), 'junction');
cpSync(join(import.meta.dirname, '../web'), join(root, 'web'), { recursive: true, filter: file => basename(file) !== 'build' });
const script = join(root, 'web/workspace.js');
writeFileSync(script, `
window.fetch = async (url, options) => {
  if (url.origin !== 'http://localhost:8011' || !url.pathname.startsWith('/api/plugins/hermes-clients/v1/') ||
      options.headers.Authorization !== 'Bearer smoke-access-secret')
    return new Response(null, { status: 401 });
  switch (url.pathname.split('/').pop()) {
    case 'hello': return Response.json({version:1, identity:'smoke', seq:0});
    case 'sessions': return Response.json({sessions:[{id:'demo',title:'Live reload', writable:true}]});
    case 'history': return Response.json({messages:[]});
    case 'activity': return Response.json({sessions:{}, commands:[]});
    case 'events': return new Response(new ReadableStream({
      start(controller) { options.signal.onabort = () => controller.close(); }
    }));
    default: return Response.json({});
  }
};
` + readFileSync(script, 'utf8'));

if (process.platform === 'linux') {
  delete process.env.WAYLAND_DISPLAY;
  Object.assign(process.env, { HOME: root, XDG_CONFIG_HOME: join(root, 'conf'), XDG_DATA_HOME: join(root, 'data'),
    XDG_CACHE_HOME: join(root, 'cache'), XDG_RUNTIME_DIR: root, XDG_SESSION_TYPE: 'x11',
    DBUS_SESSION_BUS_ADDRESS: `unix:path=${root}/no-session`, GIO_USE_VFS: 'local' });
}
const { startDev } = await import(pathToFileURL(join(desktop, 'dev.mjs')));
await startDev({ entry: 'dev-fixture.cjs', args: [`--user-data-dir=${profile}`] });
