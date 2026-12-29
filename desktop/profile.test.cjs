const assert = require('node:assert/strict');
const test = require('node:test');
const fs = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');

function fixture(t) {
  const appData = fs.mkdtempSync(join(tmpdir(), 'clients-profile-'));
  t.after(() => fs.rmSync(appData, { recursive: true, force: true }));
  const current = join(appData, 'Hermes Clients');
  const old = join(appData, 'Hermes Bridge');
  const initial = join(appData, 'Hermes');
  const paths = { appData, userData: initial, sessionData: initial };
  const app = { getPath: key => paths[key], setPath: (key, path) => { paths[key] = path; } };
  return { current, old, paths, migrate: () => require('./profile.cjs').selectProfile(app) };
}

test('upgrades reuse native and Chromium data in place, even with an empty new directory', t => {
  const { current, old, paths, migrate } = fixture(t);
  fs.mkdirSync(current);
  for (const dir of ['server-pins', 'IndexedDB', 'Local Storage']) {
    fs.mkdirSync(join(old, dir), { recursive: true });
    fs.writeFileSync(join(old, dir, 'record'), dir);
  }
  migrate();
  migrate();
  assert.equal(paths.userData, old);
  assert.equal(paths.sessionData, old);
  for (const dir of ['server-pins', 'IndexedDB', 'Local Storage']) {
    assert.equal(fs.readFileSync(join(old, dir, 'record'), 'utf8'), dir);
  }
  assert.deepEqual(fs.readdirSync(current), []);
});

test('fresh, populated and explicitly selected profiles stay separate', t => {
  const { current, old, paths, migrate } = fixture(t);
  migrate();
  assert.equal(paths.userData, current);
  fs.mkdirSync(old);
  paths.userData = paths.sessionData = join(paths.appData, 'Hermes');
  fs.writeFileSync(join(current, 'voice-key'), 'Off');
  migrate();
  assert.equal(paths.sessionData, current);
  assert.equal(fs.readFileSync(join(current, 'voice-key'), 'utf8'), 'Off');
  fs.unlinkSync(join(current, 'voice-key'));
  paths.userData = paths.sessionData = join(paths.appData, 'custom');
  migrate();
  assert.equal(paths.userData, join(paths.appData, 'custom'));
});

for (const name of ['old', 'current', 'server-pins', 'IndexedDB', 'Local Storage']) {
  test(`refuse linked ${name} during profile selection`, t => {
    const { current, old, paths, migrate } = fixture(t);
    const external = join(paths.appData, 'external');
    fs.mkdirSync(external);
    if (name !== 'old') fs.mkdirSync(old);
    const link = name === 'old' ? old : name === 'current' ? current : join(old, name);
    fs.symlinkSync(external, link, 'junction');
    assert.throws(migrate, /Unsafe profile/);
    assert.deepEqual(fs.readdirSync(external), []);
  });
}

test('reject a linked pin without traversing it or touching Chromium singleton links', t => {
  const { old, paths, migrate } = fixture(t);
  const pins = join(old, 'server-pins');
  fs.mkdirSync(pins, { recursive: true });
  const link = join(pins, 'pin');
  fs.symlinkSync(paths.appData, link, 'junction');
  assert.throws(migrate, /Unsafe profile/);
  fs.unlinkSync(link);
  fs.symlinkSync(paths.appData, join(old, 'SingletonLock'), 'junction');
  migrate();
  assert.equal(paths.userData, old);
});
