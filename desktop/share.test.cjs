const assert = require('node:assert/strict');
const test = require('node:test');
const { mkdtempSync, rmSync, writeFileSync, symlinkSync, truncateSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { stage, launch, image, text, cropBounds, savedDownload } = require('./share.cjs');

test('outbound drag is limited to the same unchanged, completed local file', t => {
  const dir = mkdtempSync(join(tmpdir(), 'clients-drag-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const path = join(dir, 'saved.txt');
  writeFileSync(path, 'hello');
  const entry = savedDownload(path, 5);
  assert.equal(entry.name, 'saved.txt');
  assert.equal(entry.resolve(), path);
  for (const invalid of [dir, 'relative', '//host/share', join(dir, 'missing')]) assert.equal(savedDownload(invalid, 5), null);
  assert.equal(savedDownload(path, 4), null);
  writeFileSync(path, 'changed');
  assert.equal(entry.resolve(), null);
  rmSync(path);
  assert.equal(entry.resolve(), null);
  if (process.platform !== 'win32') {
    const target = join(dir, 'another.txt');
    writeFileSync(target, 'hello');
    symlinkSync(target, path);
    assert.equal(savedDownload(path, 5), null);
    assert.equal(entry.resolve(), null);
  }
});

test('region selection scales reverse drags to the captured pixels and rejects invalid or empty areas', () => {
  const size = { width: 2048, height: 1024 };
  assert.deepEqual(cropBounds(size, [0.75, 1, 0.25, 0.125]), { x: 512, y: 128, width: 1024, height: 896 });
  for (const bad of [null, [], [0, 0, 0, 1], [0, 0, 1, NaN], [0, -1, 1, 1], [0, 0, 1.2, 1], ['0', 0, 1, 1], [0, 0, , 1]]) {
    assert.equal(cropBounds(size, bad), null);
  }
});

test('only explicit Send To arguments are considered, bounded and local', () => {
  const file = join(tmpdir(), 'sample with spaces.txt');
  assert.deepEqual(launch(['exe', file]).files, []);
  assert.deepEqual(launch(['exe', '--send-to-hermes', file, '--flag']).files, [file]);
  assert.deepEqual(launch(['exe', '--send-to-hermes', 'file:///x', 'relative', '//host/file', '\\\\host\\file']).files, []);
  assert.ok(launch(['exe','--background']).background);
});

test('file actions stage bytes, never paths, directories, symlinks or unbounded reads', async t => {
  const dir = mkdtempSync(join(tmpdir(), 'clients-stage-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const file = join(dir, 'note.txt');
  writeFileSync(file, 'hello');
  assert.deepEqual(await stage([file]), [{ type: 'file', name: 'note.txt', mime: 'text/plain', base64: 'aGVsbG8=' }]);
  await assert.rejects(stage([dir]));
  if (process.platform !== 'win32') {
    symlinkSync(file, join(dir, 'link'));
    await assert.rejects(stage([join(dir, 'link')]));
  }
  truncateSync(file, 100 * 1024 * 1024);
  await assert.rejects(stage([file]));
});

test('explicit clipboard actions only create drafts', () => {
  assert.deepEqual(text('words'), { type: 'text', text: 'words' });
  assert.throws(() => text(''));
  assert.deepEqual(image('clipboard.png', { isEmpty: () => false, toPNG: () => Buffer.from('hello') }),
    { type: 'file', name: 'clipboard.png', mime: 'image/png', base64: 'aGVsbG8=' });
  assert.throws(() => image('empty.png', { isEmpty: () => true }));
});
