const assert = require('node:assert/strict');
const test = require('node:test');
const fs = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { spawnSync } = require('node:child_process');
const { integrations } = require('./integration.cjs');

test('Debian creates and removes only selected launchers in an isolated profile', t => {
  const home = fs.mkdtempSync(join(tmpdir(), 'clients-home-'));
  t.after(() => fs.rmSync(home, { recursive: true, force: true }));
  const data = join(home, 'local data');
  const exe = join(home, "print args'100%");
  const app = join(home, 'my $app');
  const options = integrations({ platform: 'linux', exe, app, home, env: { XDG_DATA_HOME: data } });
  assert.ok(!options.login.enabled() && !options.send.enabled());
  options.send.set(true);
  assert.ok(options.send.enabled());
  assert.ok(!options.login.enabled());
  const script = join(data, 'nautilus/scripts/Send to Hermes');
  if (process.platform === 'linux') {
    fs.writeFileSync(exe, '#!/bin/sh\nprintf "%s\\n" "$@"\n', { mode: 0o700 });
    const file = join(home, 'bad $(echo oops) & name');
    assert.equal(spawnSync(script, [file], { encoding: 'utf8' }).stdout, `${app}\n--send-to-hermes\n${file}\n`);
    assert.equal(spawnSync(script, ['note.txt'], { cwd: home, encoding: 'utf8' }).stdout,
      `${app}\n--send-to-hermes\n${join(home, 'note.txt')}\n`);
    for (const dir of ['applications', 'Thunar/sendto']) {
      const desktop = join(data, dir, 'hermes-clients-send.desktop');
      assert.match(fs.readFileSync(desktop, 'utf8'), /100%%.*--send-to-hermes %F/);
      const check = spawnSync('desktop-file-validate', [desktop]);
      if (!check.error) assert.equal(check.status, 0, check.stdout.toString());
    }
  }
  options.login.set(true);
  assert.ok(options.login.enabled());
  options.send.set(false);
  assert.ok(!fs.existsSync(script));
  assert.ok(options.login.enabled());
  options.login.set(false);
  fs.writeFileSync(script, 'unrelated');
  assert.throws(() => options.send.set(true));
  options.send.set(false);
  assert.equal(fs.readFileSync(script, 'utf8'), 'unrelated');
});

test('Windows shortcuts target Electron directly and keep app path quoted', () => {
  const links = new Map();
  const shell = {
    readShortcutLink(path) { if (!links.has(path)) throw Error(); return links.get(path); },
    writeShortcutLink(path, operation, link) { links.set(path, link); return true; },
  };
  const options = integrations({ platform: 'win32', exe: 'C:\\Electron.exe', app: 'C:\\App Name', home: 'C:\\User', env: {}, shell });
  assert.equal(links.size, 0);
  options.send.set(true);
  options.login.set(true);
  const [[send, target], [login, startup]] = [...links];
  assert.match(send, /SendTo[/\\]Send to Hermes\.lnk$/);
  assert.match(login, /Startup[/\\]Hermes\.lnk$/);
  assert.equal(startup.appUserModelId, 'Hermes.Clients');
  assert.equal(target.target, 'C:\\Electron.exe');
  assert.equal(target.args, '"C:\\App Name" --send-to-hermes');
  assert.equal(startup.args, '"C:\\App Name" --background');
});

for (const platform of ['linux', 'win32']) for (const brand of ['Bridge', 'Clients']) {
  test(`${platform} reuses an owned Hermes ${brand} login entry and refuses a conflicting one`, t => {
    const home = fs.mkdtempSync(join(tmpdir(), 'clients-login-'));
    t.after(() => fs.rmSync(home, { recursive: true, force: true }));
    const dir = platform === 'linux' ? join(home, '.config/autostart') :
      join(home, 'AppData/Roaming/Microsoft/Windows/Start Menu/Programs/Startup');
    fs.mkdirSync(dir, { recursive: true });
    const legacy = join(dir, platform === 'linux' ? `hermes-${brand.toLowerCase()}.desktop` : `Hermes ${brand}.lnk`);
    const shell = {
      readShortcutLink: path => JSON.parse(fs.readFileSync(path, 'utf8')),
      writeShortcutLink(path, operation, link) { fs.writeFileSync(path, JSON.stringify(link)); return true; },
    };
    fs.writeFileSync(legacy, platform === 'linux' ?
      `[Desktop Entry]\nType=Application\nTerminal=false\nName=Hermes ${brand}\nExec="electron" --background\n` :
      JSON.stringify({ target: 'electron', args: '--background', appUserModelId: `Hermes.${brand}` }));
    const { login } = integrations({ platform, exe: 'electron', env: {}, home, shell });
    assert.ok(login.enabled());
    login.set(true);
    assert.equal(fs.readdirSync(dir).length, 1);
    login.set(false);
    assert.deepEqual(fs.readdirSync(dir), []);
    fs.writeFileSync(legacy, 'unrelated');
    assert.throws(() => login.set(true));
    login.set(false);
    assert.equal(fs.readFileSync(legacy, 'utf8'), 'unrelated');
    assert.equal(fs.readdirSync(dir).length, 1);
  });
}
