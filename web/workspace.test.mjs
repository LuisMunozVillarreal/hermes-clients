import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { once } from 'node:events';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { promisify } from 'node:util';
import { runInNewContext } from 'node:vm';

test('selecting Conversations goes straight to the full client in the current tab', () => {
  const asset = name => readFileSync(new URL('../plugin/dashboard/' + name, import.meta.url), 'utf8');
  const manifest = JSON.parse(asset('manifest.json'));
  const opened = [];
  const window = {
    location: {replace: path => opened.push(path)},
    __HERMES_PLUGIN_SDK__: {React:{createElement: () => null, useEffect: effect => effect()}},
    __HERMES_PLUGINS__: {register(name, render) { assert.equal(name, manifest.name); render(); }},
  };
  runInNewContext(asset(manifest.entry), {window});
  assert.deepEqual(opened, ['/api/plugins/hermes-clients/ui/workspace.html']);
  assert.equal(manifest.label, 'Conversations');
});

test('plugin workspace loads nested assets and the browser sends its Webapp cookie and Origin', async t => {
  const plugin = '/api/plugins/hermes-clients';
  const ui = plugin + '/ui/';
  const profile = mkdtempSync(join(tmpdir(), 'clients-login-'));
  t.after(() => rmSync(profile, {recursive:true, force:true}));
  const requests = [];
  const server = createServer((req, res) => {
    if (req.url.startsWith(plugin + '/v1/')) {
      requests.push([req.url, req.headers]);
      res.writeHead(401).end();
      return;
    }
    const name = req.url.startsWith(ui) && req.url.slice(ui.length);
    if (name === 'workspace.html') {
      res.setHeader('Set-Cookie', 'test=browser; Path=/; HttpOnly; SameSite=Lax');
      res.setHeader('Content-Type', 'text/html');
      res.end(readFileSync(new URL(name, import.meta.url), 'utf8') + '<script type="module" src="./probe.js"></script>');
    } else if (name === 'probe.js') {
      res.setHeader('Content-Type', 'text/javascript');
      res.end(`import {WorkspaceClient} from './client.js';
        import {mountComposer} from './composer.js';
        import {playCue} from './alerts.js';
        const field = id => document.getElementById(id);
        const origin = field('origin');
        const key = field('key');
        const check = (ok, message) => { if (!ok) throw Error(message); };
        try {
          check(field('rail').querySelector('h1').textContent === 'Chats', 'chat heading');
          check(field('start').previousElementSibling?.matches('h1') && !field('rail').querySelector('.sunset'), 'new chat beside Chats without logo');
          check(field('settings').closest('.lower') && field('settings').querySelector('svg') &&
            field('settings').previousElementSibling === field('inbox'), 'activity beside settings gear');
          check(field('inbox').querySelector('svg') && !field('inbox').textContent.trim(), 'pulse icon');
          check(getComputedStyle(field('inbox').closest('.lower')).borderTopWidth === '0px', 'unboxed footer');
          check(field('title').textContent === 'New chat', 'new chat');
          check(field('model-effort').hidden && field('typing').hidden, 'inactive chat');
          check(!field('model-effort').closest('.top'), 'model picker is not a title action');
          check(field('settings').textContent === 'Settings', 'settings entry');
          check([...field('preferences').querySelectorAll('h3')].map(h => h.textContent).join() === 'Notifications,Connections', 'settings sections');
          const composer = field('compose');
          const dispose = mountComposer(composer, {
            identity: 'probe', state: {activity: {sessions: {}}}, subscribe: () => () => {},
          });
          check(composer.querySelector('.compose-help').textContent === '/schedule', 'idle composer commands');
          check(composer.querySelector('.compose-mic').title === 'Record voice message', 'manual microphone');
          dispose();
          check(field('preferences').contains(field('disconnect')), 'connections belong in settings');
          check(origin.value === location.origin && !key.required, 'same-origin session');
          check(!field('connect').querySelector('a[href]'), 'Connections must only offer the plugin');
          origin.value = 'https://other.invalid';
          origin.dispatchEvent(new Event('input'));
          check(key.required, 'cross-origin token');
          origin.value = location.origin;
          origin.dispatchEvent(new Event('input'));
          check(field('connect').checkValidity(), 'token optional again');
          check(field('join').disabled || field('problem').textContent, 'automatic Webapp sign-in');
          if (field('join').disabled) await new Promise(resolve => {
            const observer = new MutationObserver(() => { observer.disconnect(); resolve(); });
            observer.observe(field('join'), {attributes:true, attributeFilter:['disabled']});
          });
          check(!field('login').hidden && !field('join').disabled, 'manual plugin sign-in');
          check(field('problem').textContent.includes('Sign in'), 'Webapp sign-in prompt');
          await new WorkspaceClient(location.origin).post('/presence', {}).catch(() => {});
          for (const cue of ['done', 'request']) {
            const audio = new OfflineAudioContext(1, 24000, 40000);
            playCue(audio, cue);
            const samples = (await audio.startRendering()).getChannelData(0);
            const audible = offset => samples.slice(offset, offset+1500).some(value => Math.abs(value) > 0.02);
            check(audible(0) && audible(5400) && audible(10800) === (cue === 'request'), 'distinct tones: ' + cue);
            check(!audible(21000), 'chime ends');
          }
          document.body.textContent = 'passed';
        } catch (error) { document.body.textContent = error.message; }`);
    } else if (/^(?:[a-z]+|vendor\/markdown)\.(?:js|css)$/.test(name)) {
      res.setHeader('Content-Type', name.endsWith('.js') ? 'text/javascript' : 'text/css');
      res.end(readFileSync(new URL(name, import.meta.url)));
    } else res.writeHead(404).end();
  });
  server.listen(0, '127.0.0.1');
  t.after(() => server.close());
  await once(server, 'listening');
  const origin = 'http://127.0.0.1:' + server.address().port;
  const {stdout} = await promisify(execFile)(process.env.CHROME_BIN || 'google-chrome', [
    '--headless', '--disable-background-networking', '--user-data-dir=' + profile,
    '--dump-dom', '--virtual-time-budget=5000', origin + ui + 'workspace.html',
  ], {timeout:20000});
  assert.equal(stdout.match(/<body>([^<]*)/)?.[1], 'passed');
  assert.deepEqual(requests.map(([path]) => path), [plugin + '/v1/hello', plugin + '/v1/presence']);
  for (const [, headers] of requests) {
    assert.equal(headers.cookie, 'test=browser');
    assert.equal(headers.authorization, undefined);
  }
  assert.equal(requests[1][1].origin, origin);
  assert.equal(requests[1][1]['sec-fetch-site'], 'same-origin');
});
