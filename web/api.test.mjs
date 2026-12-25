import assert from 'node:assert/strict';
import { test } from 'node:test';
import { ConversationApi } from './api.js';

const origin = 'https://hermes.example';
const token = 'test-only-token';

// Intercept fetch before any API call. No test needs a server or a live token.
function client(t, respond) {
  const requests = [];
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    requests.push(new Request(url, options));
    return respond();
  });
  return { api: new ConversationApi(`${origin}/`, token), requests };
}

test('lists a bounded first page with bearer auth, without cookies or redirects', async t => {
  const { api, requests } = client(t, () => Response.json({ object: 'list', data: [
    { id: 'a', title: 'Hello', source: 'api_server', user_id: 'private' },
    { id: 'b', title: null, preview: 'First turn', source: 'bot_room' },
    { id: 'c', title: ' ', source: 'discord' },
    { id: 'd' },
  ], has_more: true }));
  assert.deepEqual(await api.sessions(), [
    { id: 'a', title: 'Hello', writable: true }, { id: 'b', title: 'First turn', writable: true },
    { id: 'c', title: 'c', writable: false }, { id: 'd', title: 'd', writable: false },
  ]);
  assert.equal(requests.length, 1);
  const [request] = requests;
  assert.equal(request.url, `${origin}/api/sessions?limit=50`);
  assert.equal(request.method, 'GET');
  assert.equal(request.headers.get('authorization'), `Bearer ${token}`);
  assert.equal(request.credentials, 'omit');
  assert.equal(request.redirect, 'error');
  assert.equal(request.cache, 'no-store');
  assert.equal(request.referrerPolicy, 'no-referrer');
  assert.ok(!JSON.stringify(api).includes(token));
});

test('requires a bare HTTPS or loopback HTTP origin and a nonempty header-safe token', () => {
  for (const url of [origin, 'https://example.org:9443/', 'http://localhost:8642',
    'http://127.0.0.1', 'http://127.1.2.3', 'http://[::1]:8642']) {
    assert.doesNotThrow(() => new ConversationApi(url, token));
  }
  for (const url of ['bad', 'file:///tmp', 'http://example.org', 'http://localhost.example',
    'http://127.0.0.1.example', 'http://0.0.0.0', 'http://[::]', 'http://192.168.1.1',
    'https://user:***@example.org', `${origin}/api`, `${origin}/../`, `${origin}?private`,
    `${origin}#private`, 'https://***@evil', 'https://bad\nname']) {
    assert.throws(() => new ConversationApi(url, token), { message: /HTTPS.*loopback/ });
  }
  for (const value of [undefined, '', ' ', 'private\r\nX: bad']) {
    assert.throws(() => new ConversationApi(origin, value), { message: /token/ });
  }
});

test('reads the latest display page in server order without exposing tools or reasoning', async t => {
  const { api, requests } = client(t, () => Response.json({ object: 'list', session_id: 'resolved', data: [
    { role: 'system', content: 'private' },
    { role: 'user', content: ['first', { type: 'input_text', text: 'second' },
      { type: 'image_url', image_url: { url: 'data:image/png;base64,private' } }] },
    { role: 'assistant', content: null, tool_calls: [{}], reasoning: 'private' },
    { role: 'tool', content: 'private' },
    { role: 'assistant', display_kind: 'hidden', content: 'private' },
    { role: 'assistant', content: [{ type: 'thinking', text: 'private' }, null,
      { type: 'text', text: 'Hi' }, { type: 'output_text', text: 'there' }] },
    { role: 'user', content: [{ type: 'input_audio', input_audio: { data: 'private' } }] },
    { role: 'assistant', display_kind: 'final', content: '  answer\n' },
  ], pagination: { has_more: true } }));
  assert.deepEqual(await api.messages('chat:1 ?#'), [
    { role: 'user', text: 'first\nsecond\n[Image]' }, { role: 'assistant', text: 'Hi\nthere' },
    { role: 'user', text: '[Audio]' }, { role: 'assistant', text: '  answer\n' },
  ]);
  assert.equal(requests.length, 1);
  const url = new URL(requests[0].url);
  assert.equal(url.pathname, '/api/sessions/chat%3A1%20%3F%23/messages');
  assert.equal(url.searchParams.get('order'), 'latest');
  assert.equal(url.searchParams.get('limit'), '100');
  assert.equal(url.searchParams.get('include_compacted'), 'true');
  assert.equal(url.searchParams.get('tool_preview_chars'), '1');
});

test('creates a writable API session with a server-assigned ID', async t => {
  const { api, requests } = client(t, () => Response.json({
    object: 'hermes.session', session: { id: 'api_1', source: 'api_server', title: null },
  }, { status: 201 }));
  assert.deepEqual(await api.create(), { id: 'api_1', title: 'api_1', writable: true });
  const [request] = requests;
  assert.equal(request.url, `${origin}/api/sessions`);
  assert.equal(request.method, 'POST');
  assert.equal(request.headers.get('content-type'), 'application/json');
  assert.deepEqual(await request.json(), {});
});

test('sends only the new message and leaves refresh to the caller', async t => {
  const { api, requests } = client(t, () => Response.json({
    object: 'hermes.session.chat.completion', status: 'completed', session_id: 'resumed',
    message: { role: 'assistant', content: 'reply' },
  }));
  assert.equal(await api.send('chat:1', '  hello\n'), undefined);
  assert.equal(requests.length, 1);
  const [request] = requests;
  assert.equal(request.url, `${origin}/api/sessions/chat%3A1/chat`);
  assert.equal(request.method, 'POST');
  assert.equal(request.redirect, 'error');
  assert.equal(request.headers.get('authorization'), `Bearer ${token}`);
  assert.deepEqual(await request.json(), { message: '  hello\n' });
});

test('never requests unsafe IDs or sends blank or silently truncated messages', async t => {
  const { api, requests } = client(t, () => Response.json({ data: [] }));
  for (const id of [null, '', '.', '..', '../abc', 'a/b', 'a\\b', '\n', '\ud800']) {
    await assert.rejects(api.messages(id), /session ID/);
    await assert.rejects(api.send(id, 'hello'), /session ID/);
  }
  for (const message of [null, ' ', 'x'.repeat(65_537)]) {
    await assert.rejects(api.send('abc', message), /message/i);
  }
  assert.equal(requests.length, 0);
});

test('omits internal notifications and assistant tool steps even if they have text', async t => {
  const { api } = client(t, () => Response.json({ object: 'list', data: [
    { role: 'user', display_kind: 'internal_notification', content: 'internal' },
    { role: 'assistant', content: 'internal', tool_calls: [{ id: 'call' }] },
    { role: 'assistant', display_kind: 'reasoning', content: 'internal' },
    { role: 'assistant', display_kind: 'chat', content: 'visible', tool_calls: [] },
  ] }));
  assert.deepEqual(await api.messages('abc'), [{ role: 'assistant', text: 'visible' }]);
});

test('read errors expose neither server output, transport details nor malformed JSON', async t => {
  const failures = [
    () => new Response(token, { status: 401, statusText: token }),
    () => { throw new Error(token); },
    () => new Response(token),
    () => Response.json({ error: token }),
    () => Response.json({ data: [{ title: token }] }),
  ];
  const { api } = client(t, () => failures.shift()());
  await assert.rejects(api.sessions(), { message: 'Hermes request failed (HTTP 401).' });
  await assert.rejects(api.messages('abc'), { message: 'Could not reach Hermes.' });
  for (let i = 0; i < 3; i++) await assert.rejects(api.sessions(), { message: 'Invalid response from Hermes.' });
});

test('never retries an ambiguous POST and warns to refresh before retrying', async t => {
  const failures = [
    () => { throw new Error(token); },
    () => new Response(token, { status: 502 }),
    () => new Response(token),
    () => Response.json({ error: token }),
  ];
  for (const respond of failures) {
    const { api, requests } = client(t, respond);
    const warning = { message: 'Hermes may have processed the request. Refresh before retrying.' };
    await assert.rejects(api.create(), warning);
    await assert.rejects(api.send('abc', 'hello'), warning);
    assert.equal(requests.length, 2);
  }
});

test('distinguishes failed turns on HTTP 200 from settled and queued Bot Chat receipts', async t => {
  const completion = { object: 'hermes.session.chat.completion', session_id: 'abc',
    message: { role: 'assistant', content: 'reply' } };
  const replies = [
    ...['cancelled', 'failed', 'incomplete'].map(status => Response.json({ ...completion, status })),
    Response.json({ ...completion, delivery_id: 'settled' }),
    Response.json({ object: 'hermes.session.chat.queued', status: 'claimed', delivery_id: 'id' }, { status: 202 }),
    Response.json({ error: token }, { status: 409 }),
  ];
  const { api, requests } = client(t, () => replies.shift());
  for (let i = 0; i < 3; i++) await assert.rejects(api.send('abc', 'hi'), /did not complete.*Refresh/);
  await api.send('abc', 'hi');
  await api.send('abc', 'hi');
  await assert.rejects(api.send('abc', 'hi'), { message: 'Hermes request failed (HTTP 409).' });
  assert.equal(requests.length, 6);
});

test('caps list results when Hermes backfills extra pinned sessions past the limit', async t => {
  const data = Array.from({ length: 50 }, (_, i) => ({ id: `session-${i}` }));
  data.push({ id: 'old', pinned: true });
  const { api } = client(t, () => Response.json({ object: 'list', data }));
  assert.deepEqual((await api.sessions()).map(row => row.id), data.slice(0, 50).map(row => row.id));
});
