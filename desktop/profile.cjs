const fs = require('node:fs');
const { join } = require('node:path');
const { productName } = require('./package.json');

function directory(path) {
  const stat = fs.lstatSync(path, { throwIfNoEntry: false });
  if (stat && !stat.isDirectory()) throw Error(`Unsafe profile directory: ${path}`);
  return Boolean(stat);
}

function checkStorage(path) {
  if (!directory(path)) return;
  for (const entry of fs.readdirSync(path, { withFileTypes: true })) {
    if (entry.isSymbolicLink()) throw Error(`Unsafe profile link: ${entry.name}`);
    if (entry.isDirectory()) checkStorage(join(path, entry.name));
  }
}

// Adopt in place before Electron locks the profile or opens the default session.
// Copying a live Chromium database or moving its lock can split or corrupt it.
function selectProfile(app) {
  const root = app.getPath('appData');
  // Keep the existing storage identity independent of the display name.
  const current = join(root, 'Hermes Clients');
  if (app.getPath('userData') !== join(root, productName)) return; // Explicit profile, including smoke tests.
  const legacy = join(root, 'Hermes Bridge');
  const populated = directory(current) && fs.readdirSync(current).length > 0;
  const profile = !populated && directory(legacy) ? legacy : current;
  // Chromium creates its own singleton symlinks at the root. Leave those alone.
  for (const name of ['server-pins', 'IndexedDB', 'Local Storage']) checkStorage(join(profile, name));
  if (fs.lstatSync(join(profile, 'voice-key'), { throwIfNoEntry: false })?.isSymbolicLink()) {
    throw Error('Unsafe profile link: voice-key');
  }
  if (profile === current && !directory(current)) fs.mkdirSync(current, { recursive: true });
  app.setPath('userData', profile);
  app.setPath('sessionData', profile);
}

module.exports = { selectProfile };
