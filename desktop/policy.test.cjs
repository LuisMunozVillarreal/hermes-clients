const assert = require('node:assert/strict');
const test = require('node:test');
const { mkdtempSync, mkdirSync, writeFileSync, rmSync, symlinkSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const policy = require('./policy.cjs');
const full = 'bridge://app/workspace.html';

test('serve only enumerated local runtime files, including nested vendor fonts', t => {
  const dir = mkdtempSync(join(tmpdir(), 'clients-www-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const allowed = ['workspace.html', 'workspace.js', 'vendor/rich/dist/a.mjs',
    'vendor/katex/fonts/Math-Italic.woff2', 'vendor/img/a b.png', 'style.css', 'vendor/NOTICES.txt'];
  const denied = ['index.html', 'vendor/other.html', 'client.test.mjs', 'build-rich.js', 'build/build.mjs', 'build/dependency.js', 'node_modules/private.js', 'package-lock.json',
    'tools/build.js', 'tests/demo.js', '.git/file.js', 'vendor/test.js', 'rich.js.map', 'secret.env'];
  for (const file of [...allowed, ...denied]) {
    mkdirSync(join(dir, file, '..'), { recursive: true });
    writeFileSync(join(dir, file), 'fixture');
  }
  if (process.platform !== 'win32') symlinkSync(join(dir,'secret.env'), join(dir,'alias.js'));
  const assets = policy.assets(dir);
  assert.deepEqual([...assets.keys()].sort(), allowed.map(f => new URL(f, full).href).sort());
  assert.match(assets.get('bridge://app/vendor/katex/fonts/Math-Italic.woff2'), /^file:/);
});
test('only a top-level workspace can use audio, never camera or other pages', () => {
  const request = { isMainFrame: true, requestingUrl: full, mediaTypes: ['audio'] };
  assert.ok(policy.audio(full, 'media', request));
  const thread = full + '#session=abc-123';
  assert.ok(policy.audio(thread, 'media', { ...request, requestingUrl: thread }));
  assert.ok(policy.audio(full, 'media', { ...request, mediaTypes: undefined, mediaType: 'audio' }, 'bridge://app/'));
  for (const url of ['bridge://app/index.html', full + '?x', 'bridge://app.evil/workspace.html', 'https://app/workspace.html']) {
    assert.ok(!policy.audio(url, 'media', { ...request, requestingUrl: url }));
    assert.ok(!policy.audio(full, 'media', { ...request, requestingUrl: url }));
  }
  assert.ok(!policy.audio(full, 'media', request, 'https://app'));
  assert.ok(!policy.audio(full, 'clipboard-read', request));
  assert.ok(!policy.audio(full, 'media', { ...request, isMainFrame: false }));
  for (const mediaTypes of [[], undefined, ['audio', 'video'], ['video']]) {
    assert.ok(!policy.audio(full, 'media', { ...request, mediaTypes }));
  }
});

test('external links must be ordinary HTTP(S) URLs without credentials', () => {
  assert.equal(policy.external('https://example.org/a b'), 'https://example.org/a%20b');
  for (const url of [null, {}, 'file:///test', 'javascript:test()', 'bridge://app', 'ftp://example.org',
    'https://user:pw@example.org', 'https://example.org/\n', 'not a URL']) assert.equal(policy.external(url), null);
});
