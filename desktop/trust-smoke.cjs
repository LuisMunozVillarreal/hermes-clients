// xvfb-run -a ./node_modules/.bin/electron trust-smoke.cjs
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { once } = require('node:events');
const { mkdtempSync, readFileSync, rmSync } = require('node:fs');
const https = require('node:https');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { app, dialog } = require('electron');

const profile = mkdtempSync(join(tmpdir(), 'clients-trust-'));
app.setPath('userData', profile);
app.setPath('sessionData', profile);
app.once('quit', () => rmSync(profile, { recursive: true, force: true, maxRetries: 3 }));

function certificate(name) {
  const key = join(profile, `${name}.key`);
  const cert = join(profile, `${name}.crt`);
  execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
    '-subj', '/CN=127.0.0.1', '-addext', 'subjectAltName=IP:127.0.0.1',
    '-keyout', key, '-out', cert], { stdio: 'pipe' });
  return { key: readFileSync(key), cert: readFileSync(cert) };
}

const token = 'trust-smoke-fake-token';
const credentials = [];
async function listen(name, port = 0) {
  const server = https.createServer(certificate(name), (req, res) => {
    if (req.headers.authorization || req.url.includes(token)) {
      credentials.push({ name, path: req.url, auth: req.headers.authorization });
    }
    res.setHeader('Access-Control-Allow-Origin', 'bridge://app');
    res.setHeader('Access-Control-Allow-Headers', 'Authorization, Content-Type');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
    res.setHeader('Cache-Control', 'no-store');
    if (req.method === 'OPTIONS') return res.writeHead(204).end();
    const endpoint = req.url.split('?')[0].split('/').pop();
    if (endpoint === 'echo') {
      res.setHeader('Content-Type', 'application/json');
      return req.pipe(res);
    }
    if (endpoint === 'events') {
      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      return res.flushHeaders();
    }
    const replies = {
      hello: { version: 1, identity: 'trust-smoke', seq: 0 },
      sessions: { sessions: [] }, activity: { sessions: {}, commands: [] },
    };
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify(replies[endpoint] || {}));
  });
  server.listen(port, '127.0.0.1');
  await once(server, 'listening');
  return server;
}

async function check(page) {
  const first = await listen('first');
  const { port } = first.address();
  const origin = `https://127.0.0.1:${port}`;
  const evaluate = source => page.executeJavaScript(source, true);
  await evaluate(`window.field = id => document.getElementById(id); void 0`);
  const prompts = [];
  dialog.showMessageBox = (...args) => new Promise(resolve => {
    prompts.push({ options: args.at(-1), answer: response => resolve({ response }) });
  });

  async function connect(response) {
    const before = credentials.length;
    const count = prompts.length;
    await evaluate(`
      field('origin').value = '${origin}';
      field('key').value = '${token}';
      field('join').click()`);
    let answered = false;
    for (;;) {
      const state = await evaluate(`({ busy: field('join').disabled,
        connected: !field('desk').hidden, problem: field('problem').innerText })`);
      if (prompts.length > count) {
        assert.notEqual(response, undefined, 'Unexpected certificate prompt');
        assert.equal(prompts.length, count + 1, 'Duplicate certificate prompt');
        if (!answered) {
          const { options, answer } = prompts[count];
          assert.ok(options.detail.includes(origin));
          assert.match(options.detail, /(?:[A-F0-9]{2}:){31}[A-F0-9]{2}/);
          assert.deepEqual(options.buttons, ['Cancel', 'Trust and connect']);
          assert.equal(credentials.length, before, 'Credentials sent before trust decision');
          answer(response);
          answered = true;
        }
      }
      if (!state.busy) {
        if (response !== undefined) assert.ok(answered, `Missing certificate prompt: ${state.problem}`);
        return state;
      }
      await delay(20);
    }
  }

  async function signInAndDisconnect(response) {
    const before = credentials.length;
    const state = await connect(response);
    assert.ok(state.connected, state.problem || 'Sign-in failed');
    assert.ok(credentials.slice(before).some(req => req.name === 'first' &&
      req.path.endsWith('/hello') && req.auth === `Bearer ${token}`), 'Missing authenticated hello');
    const echo = await evaluate(`(async () => {
      const { pin } = await bridgeHost.certificate('prepare', '${origin}');
      const response = await fetch('bridge://app/api/plugins/hermes-clients/v1/echo', {
        method: 'POST', headers: { 'X-Bridge-Origin': '${origin}', 'X-Bridge-Pin': pin,
          'Content-Type': 'application/json', Authorization: 'Bearer ${token}' }, body: JSON.stringify({ sent: true }),
      });
      return response.json();
    })()`);
    assert.equal(echo.sent, true);
    await evaluate(`field('settings').click(); field('disconnect').click()`);
    assert.ok(await evaluate(`field('desk').hidden && !field('login').hidden`));
    await page.session.closeAllConnections();
  }

  assert.equal((await connect(0)).connected, false);
  assert.deepEqual(credentials, [], 'Cancel sent credentials');
  await signInAndDisconnect(1);
  await signInAndDisconnect();

  // A new listener also drops the old TLS session ticket keys and any open streams.
  const closed = once(first, 'close');
  first.close();
  first.closeAllConnections();
  await closed;
  await listen('replacement', port);
  const changed = await connect();
  assert.equal(changed.connected, false);
  assert.match(changed.problem, /certificate changed/i);
  assert.ok(await evaluate(`!field('forget').hidden && !field('forget').disabled`));
  await evaluate(`field('forget').click()`);
  while (!await evaluate(`field('origin').value === '' && !field('join').disabled`)) await delay(20);
  assert.equal((await connect(0)).connected, false);
  assert.ok(!credentials.some(req => req.name === 'replacement'), 'Replacement received credentials');
}

function fail(error) {
  console.error(error);
  app.exit(1);
}
setTimeout(() => fail(new Error('TLS sign-in smoke timed out')), 20000);
app.once('browser-window-created', (_, win) => {
  win.webContents.once('did-finish-load', () => check(win.webContents).then(() => app.quit(), fail));
});
require('./main.cjs');
