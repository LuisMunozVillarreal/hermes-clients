// Called by native menu checkboxes only. Installing or starting the app
// never registers anything with the desktop.
const fs = require('node:fs');
const { dirname, join } = require('node:path');

function launchers(entries) {
  const matches = ([path, data]) => {
    try { return fs.lstatSync(path).isFile() && fs.readFileSync(path, 'utf8') === data; }
    catch { return false; }
  };
  return {
    enabled: () => entries.every(matches),
    set(on) {
      const created = [];
      try {
        for (const entry of entries) {
          const [path, data, mode = 0o600] = entry;
          if (!on) {
            if (matches(entry)) fs.unlinkSync(path);
          } else if (!matches(entry)) {
            fs.mkdirSync(dirname(path), { recursive: true });
            fs.writeFileSync(path, data, { flag: 'wx', mode });
            created.push(entry);
          }
        }
      } catch (error) {
        for (const entry of created) if (matches(entry)) fs.unlinkSync(entry[0]);
        throw error;
      }
    },
  };
}

function desktopArg(path) {
  // Exec has two escaping layers (Desktop Entry strings, then quoted arguments).
  return '"' + path.replace(/["`$\\]/g, '\\$&').replaceAll('\\', '\\\\').replaceAll('%', '%%') + '"';
}

function integrations({ platform, exe, app, env, home, shell }) {
  if (platform === 'win32') {
    const base = join(env.APPDATA || join(home, 'AppData/Roaming'), 'Microsoft/Windows');
    function shortcut(path, flag) {
      const args = (app ? `"${app}" ` : '') + flag;
      function enabled() {
        try {
          const link = shell.readShortcutLink(path);
          return link.target === exe && link.args === args;
        } catch { return false; }
      }
      return {
        enabled,
        set(on) {
          if (enabled()) {
            if (!on) fs.unlinkSync(path);
          } else if (on) {
            if (fs.existsSync(path) || !shell.writeShortcutLink(path, 'create', {
              target: exe, args, appUserModelId: 'Hermes.Bridge',
            })) throw new Error('Cannot create shortcut');
          }
        },
      };
    }
    return {
      login: shortcut(join(base, 'Start Menu/Programs/Startup/Hermes Bridge.lnk'), '--background'),
      send: shortcut(join(base, 'SendTo/Send to Hermes.lnk'), '--send-to-hermes'),
    };
  }
  if (platform !== 'linux') return {};
  const data = env.XDG_DATA_HOME || join(home, '.local/share');
  const config = env.XDG_CONFIG_HOME || join(home, '.config');
  const command = app ? [exe, app] : [exe];
  const exec = command.map(desktopArg).join(' ');
  const script = command.map(arg => "'" + arg.replaceAll("'", "'\\''") + "'").join(' ');
  const header = '[Desktop Entry]\nType=Application\nTerminal=false\n';
  const login = `${header}Name=Hermes Bridge\nExec=${exec} --background\n`;
  const send = `${header}Name=Send to Hermes\nExec=${exec} --send-to-hermes %F\n`;
  const openWith = `${send}NoDisplay=true\nMimeType=text/plain;application/pdf;image/png;image/jpeg;application/octet-stream;\n`;
  return {
    login: launchers([[join(config, 'autostart/hermes-bridge.desktop'), login]]),
    send: launchers([
      [join(data, 'applications/hermes-bridge-send.desktop'), openWith],
      [join(data, 'Thunar/sendto/hermes-bridge-send.desktop'), send],
      [join(data, 'nautilus/scripts/Send to Hermes'), `#!/bin/sh
for path do
  shift
  case "$path" in /*) ;; *) path="$PWD/$path" ;; esac
  set -- "$@" "$path"
done
exec ${script} --send-to-hermes "$@"
`, 0o700],
    ]),
  };
}

module.exports = { integrations };