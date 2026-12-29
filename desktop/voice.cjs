const { spawn } = require('node:child_process');
const { join } = require('node:path');

const voiceKeys = Object.freeze(['V', 'M', 'B', 'H']);

function voiceShortcut(shortcuts, start, stop) {
  let current = 'Off';
  return {
    get key() { return current; },
    set(key) {
      if (key === current) return true;
      if (key !== 'Off') {
        if (!voiceKeys.includes(key)) return false;
        // Reserve before releasing the old shortcut in case of a conflict.
        try {
          if (!shortcuts.register(`Control+Alt+${key}`, () => {
            if (current === key) start(key);
          })) return false;
        } catch { return false; }
      }
      stop();
      if (current !== 'Off') shortcuts.unregister(`Control+Alt+${current}`);
      current = key;
      return true;
    },
  };
}

// Electron globalShortcut has no key-up event. Only after the chord fires,
// wait for its final key. No event hooks, typed text, output or history.
// X11's query returns a bitmap; inspect only that bit, never transmit it.
const x11 = `
import ctypes as c, sys, time
x = c.CDLL('libX11.so.6')
x.XOpenDisplay.restype = c.c_void_p
d = c.c_void_p(x.XOpenDisplay(None))
if not d: raise SystemExit(1)
v = x.XKeysymToKeycode(d, int(sys.argv[1]))
if not v: raise SystemExit(1)
keys = (c.c_ubyte * 32)()
end = time.monotonic() + 120
while time.monotonic() < end:
    x.XQueryKeymap(d, keys)
    if not keys[v // 8] & (1 << (v % 8)): break
    time.sleep(0.03)
`;
const windows = `
$ErrorActionPreference = 'Stop'
Add-Type -Name HermesClientsVoice -Namespace Native -MemberDefinition '[DllImport("user32.dll")] public static extern short GetAsyncKeyState(int key);'
$end = [DateTime]::UtcNow.AddSeconds(120)
while ([DateTime]::UtcNow -lt $end -and [Native.HermesClientsVoice]::GetAsyncKeyState($key) -lt 0) {
  Start-Sleep -Milliseconds 30
}`;

function releaseMonitor(key) {
  if (!voiceKeys.includes(key)) throw new Error('Invalid voice key');
  const options = { stdio: 'ignore', windowsHide: true };
  if (process.platform === 'win32') {
    const ps = join(process.env.SystemRoot, 'System32/WindowsPowerShell/v1.0/powershell.exe');
    return spawn(ps, ['-NoProfile', '-NonInteractive', '-Command', `$key = ${key.charCodeAt(0)};${windows}`], options);
  }
  return spawn('/usr/bin/python3', ['-I', '-S', '-c', x11, String(key.toLowerCase().charCodeAt(0))], options);
}

function holdVoice(spawnMonitor = releaseMonitor) {
  let current;
  return {
    start(send, unavailable, key = 'V') {
      if (current) return;
      let monitor;
      try { monitor = spawnMonitor(key); } catch { unavailable(); return; }
      function finish(failed, cancel = false) {
        if (current !== finish) return;
        current = null;
        clearTimeout(timer);
        if (cancel) monitor.kill();
        send('voiceStop');
        if (failed) unavailable();
      }
      current = finish;
      const timer = setTimeout(() => finish(false, true), 120000);
      monitor.once('error', () => finish(true));
      monitor.once('exit', code => finish(code !== 0));
      send('voiceStart');
    },
    stop() { current?.(false, true); },
  };
}

module.exports = { holdVoice, voiceKeys, voiceShortcut };
