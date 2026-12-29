import test from 'node:test';
import assert from 'node:assert/strict';
import { WorkspaceClient } from './client.js';
const origin = 'https://gateway.invalid';
const token = 'test-key';

test('only a bare protected origin may receive credentials', async () => {
  for (const url of ['http://remote.invalid', 'https://name@host', origin + '/route', origin + '/..', origin + '?x', 'file:///tmp']) {
    assert.throws(() => new WorkspaceClient(url, token));
  }
  const c = new WorkspaceClient(origin, token, async (url, opts) => {
    assert.equal(String(url), origin + '/api/plugins/hermes-clients/v1/history?session=a%26b');
    assert.equal(opts.headers.Authorization, 'Bearer ' + token);
    assert.equal(opts.credentials, 'omit');
    assert.equal(opts.redirect, 'error');
    return Response.json({ messages: [] });
  });
  assert.deepEqual(await c.get('/history', { session: 'a&b' }), {messages: []});
  await assert.rejects(c.get('/../bad'));
  assert.ok(!JSON.stringify(c).includes(token));
});

test('same-origin browser sign-in covers reads, writes and events without a bearer', async t => {
  globalThis.location = new URL(origin + '/api/plugins/hermes-clients/ui/workspace.html');
  t.after(() => { delete globalThis.location; });
  const calls = [];
  const c = new WorkspaceClient(origin + '/', '', async (url, opts) => {
    calls.push([url.pathname, opts]);
    return url.pathname.endsWith('/events') ? new Response('') : Response.json({});
  });
  await c.get('/hello');
  await c.post('/send', {text:'hi'});
  await c.events(0, 'web', assert.fail);
  assert.deepEqual(calls.map(([path]) => path), ['hello','send','events'].map(route =>
    '/api/plugins/hermes-clients/v1/' + route));
  for (const [, opts] of calls) {
    assert.equal(opts.credentials, 'same-origin');
    assert.equal(opts.redirect, 'error');
    assert.ok(!new Headers(opts.headers).has('Authorization'));
  }
  // The Webapp rejects a null Origin on a cookie-authenticated write.
  assert.equal(calls[1][1].referrerPolicy, 'strict-origin');
});

test('only an exact browser origin can omit the Webapp token', async t => {
  t.after(() => { delete globalThis.location; });
  globalThis.location = new URL(origin);
  for (const url of [origin + ':8443', 'https://other.gateway.invalid']) {
    assert.throws(() => new WorkspaceClient(url, ''), /access token/);
  }
  for (const bad of [null, ' ', 'a b', 'a\nb']) assert.throws(() => new WorkspaceClient(origin, bad));
  for (const page of [origin, 'bridge://app/workspace.html', 'https://appassets.androidplatform.net/workspace.html']) {
    globalThis.location = new URL(page);
    if (page !== origin) assert.throws(() => new WorkspaceClient(origin, ''), /access token/);
    const c = new WorkspaceClient(origin, token, async (_, opts) => {
      assert.equal(opts.credentials, 'omit');
      assert.equal(opts.headers.Authorization, 'Bearer ' + token);
      return Response.json({});
    });
    await c.get('/hello');
  }
  assert.throws(() => new WorkspaceClient(location.origin, ''), /access token/);
});

test('no auto replay on ambiguous POST, no leaking diagnostics', async () => {
  for (const status of [0, 400, 403, 409, 503, 200]) {
    let calls = 0;
    const c = new WorkspaceClient(origin, token, async () => {
      calls++;
      if (!status) throw new Error(token);
      return new Response(token, {status});
    });
    await assert.rejects(c.post('/send', {text: 'Hello'}), e => {
      assert.ok(!e.message.includes(token));
      assert.equal(Boolean(e.uncertain), ![400, 403].includes(status));
      return true;
    });
    assert.equal(calls, 1);
  }
});

test('connection failures give service-specific advice without exposing the response', async () => {
  for (const [status, advice] of [[401, /access token/], [404, /server address/], [503, /503.*plugin.*restart/i]]) {
    const c = new WorkspaceClient(origin, token, async () => new Response(token, {status}));
    await assert.rejects(c.get('/hello'), error => {
      assert.match(error.message, advice);
      assert.doesNotMatch(error.message, /Webapp|test-key|Hermes Clients/i);
      return error.status === status;
    });
  }
});

test('SSE disconnect keeps the last complete event only', async () => {
  const input = new TextEncoder().encode(': ping\n\ndata: {"seq":42,"text":"¡Sí!"}\n\ndata: {"seq":43');
  const rows = [];
  const c = new WorkspaceClient(origin, token, async url => {
    assert.ok(String(url).endsWith('/events?after=41&device=phone'));
    return new Response(new ReadableStream({ start(controller) {
      for (const b of input) controller.enqueue(Uint8Array.of(b));
      controller.close();
    } }));
  });
  await c.events(41, 'phone', row => rows.push(row));
  assert.deepEqual(rows, [{seq: 42, text: '¡Sí!'}]);
});

test('uploads never put bytes in URLs and downloads stay on this host', async () => {
  const file = new File(['payload'], 'a/b.txt', {type: 'text/plain'});
  const c = new WorkspaceClient('http://127.0.0.1:8879', token, async (url, opts) => {
    if (opts.method === 'POST') {
      assert.equal(opts.body, file);
      assert.ok(String(url).endsWith('/files?name=a%2Fb.txt&voice=0'));
      return Response.json({id:'abc'});
    }
    assert.ok(String(url).endsWith('/files/abc'));
    return new Response('payload');
  });
  assert.equal(await (await c.download((await c.upload(file)).id)).text(), 'payload');
  await assert.rejects(c.download('../secret'));
});
