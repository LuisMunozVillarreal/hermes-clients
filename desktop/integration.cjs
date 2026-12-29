// Called by native menu checkboxes only. Installing or starting the app
// never registers anything with the desktop.
const fs = require('node:fs');
const { dirname, join } = require('node:path');

// Never register a second copy alongside a previous installation. Only an
// explicit disable removes entries, and only when their contents still match.
function withLegacy(current, legacy, paths) {
  return {
    enabled: () => current.enabled() || legacy.enabled(),
    set(on) {
      if (!on) {
        current.set(false);
        legacy.set(false);
      } else if (!current.enabled() && !legacy.enabled()) {
        if (paths.some(path => fs.lstatSync(path, { throwIfNoEntry: false }))) {
          throw Error('Conflicting previous shortcut');
        }
        current.set(true);
      }
    },
  };
}

function launchers(entries, previous, ...older) {
  if (previous) return withLegacy(launchers(entries, ...older), launchers(previous), previous.map(([path]) => path));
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
    function shortcut(path, flag, previous, ...older) {
      if (previous) return withLegacy(shortcut(path, flag, ...older), shortcut(previous, flag), [previous]);
      const args = (app ? `"${app}" ` : '') + flag;
      function enabled() {
        try {
          if (fs.lstatSync(path, { throwIfNoEntry: false })?.isSymbolicLink()) return false;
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
            if (fs.lstatSync(path, { throwIfNoEntry: false }) || !shell.writeShortcutLink(path, 'create', {
              target: exe, args, appUserModelId: 'Hermes.Clients',
            })) throw new Error('Cannot create shortcut');
          }
        },
      };
    }
    return {
      login: shortcut(join(base, 'Start Menu/Programs/Startup/Hermes.lnk'), '--background',
        join(base, 'Start Menu/Programs/Startup/Hermes Clients.lnk'),
        join(base, 'Start Menu/Programs/Startup/Hermes Bridge.lnk')),
      send: shortcut(join(base, 'SendTo/Send to Hermes.lnk'), '--send-to-hermes',
        join(base, 'SendTo/Send to Hermes Clients.lnk')),
    };
  }
  if (platform !== 'linux') return {};
  const data = env.XDG_DATA_HOME || join(home, '.local/share');
  const config = env.XDG_CONFIG_HOME || join(home, '.config');
  const command = app ? [exe, app] : [exe];
  const exec = command.map(desktopArg).join(' ');
  const script = command.map(arg => "'" + arg.replaceAll("'", "'\\''") + "'").join(' ');
  const header = '[Desktop Entry]\nType=Application\nTerminal=false\n';
  const login = `${header}Name=Hermes\nExec=${exec} --background\n`;
  const send = `${header}Name=Send to Hermes\nExec=${exec} --send-to-hermes %F\n`;
  const openWith = `${send}NoDisplay=true\nMimeType=text/plain;application/pdf;image/png;image/jpeg;application/octet-stream;\n`;
  const nautilus = `#!/bin/sh
for path do
  shift
  case "$path" in /*) ;; *) path="$PWD/$path" ;; esac
  set -- "$@" "$path"
done
exec ${script} --send-to-hermes "$@"
`;
  const clientsName = entry => entry.replace('Name=Send to Hermes\n', 'Name=Send to Hermes Clients\n');
  return {
    login: launchers([[join(config, 'autostart/hermes-clients.desktop'), login]], [
      [join(config, 'autostart/hermes-clients.desktop'), login.replace('Name=Hermes\n', 'Name=Hermes Clients\n')],
    ], [
      [join(config, 'autostart/hermes-bridge.desktop'), login.replace('Name=Hermes\n', 'Name=Hermes Bridge\n')],
    ]),
    send: launchers([
      [join(data, 'applications/hermes-clients-send.desktop'), openWith],
      [join(data, 'Thunar/sendto/hermes-clients-send.desktop'), send],
      [join(data, 'nautilus/scripts/Send to Hermes'), nautilus, 0o700],
    ], [
      [join(data, 'applications/hermes-clients-send.desktop'), clientsName(openWith)],
      [join(data, 'Thunar/sendto/hermes-clients-send.desktop'), clientsName(send)],
      [join(data, 'nautilus/scripts/Send to Hermes Clients'), nautilus, 0o700],
    ], [
      [join(data, 'applications/hermes-bridge-send.desktop'), openWith],
      [join(data, 'Thunar/sendto/hermes-bridge-send.desktop'), send],
      [join(data, 'nautilus/scripts/Send to Hermes'), nautilus, 0o700],
    ]),
  };
}

module.exports = { integrations };
