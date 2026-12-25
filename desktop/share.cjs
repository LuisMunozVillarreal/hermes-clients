const { constants, lstatSync, realpathSync } = require('node:fs');
const { lstat, open } = require('node:fs/promises');
const { basename, extname, isAbsolute } = require('node:path');

const limit = 16 * 1024 * 1024;
const types = {
  '.txt': 'text/plain', '.md': 'text/markdown', '.csv': 'text/csv', '.pdf': 'application/pdf',
  '.png': 'image/png', '.jpeg': 'image/jpeg', '.jpg': 'image/jpeg', '.webp': 'image/webp',
  '.gif': 'image/gif', '.wav': 'audio/wav', '.mp3': 'audio/mpeg', '.ogg': 'audio/ogg',
  '.m4a': 'audio/mp4', '.mp4': 'video/mp4', '.webm': 'video/webm', '.zip': 'application/zip',
};

function local(path) {
  return isAbsolute(path) && !/^[/\\]{2}/.test(path) &&
    (process.platform !== 'win32' || /^[a-z]:[/\\][^:]+$/i.test(path));
}

// Keep the save-dialog path in the main process. Recheck it immediately
// before handing it to the OS, without reading or copying download contents.
function savedDownload(path, bytes) {
  if (!local(path) || !Number.isSafeInteger(bytes) || bytes <= 0 || /[\x00-\x1f\u202a-\u202e\u2066-\u2069]/.test(path)) return null;
  function identity() {
    try {
      const stat = lstatSync(path, { bigint: true });
      if (!stat.isFile() || stat.nlink !== 1n || stat.size !== BigInt(bytes)) return null;
      const canonical = realpathSync.native(path);
      if (!local(canonical)) return null;
      return [stat.dev, stat.ino, stat.mtimeNs, stat.ctimeNs, canonical].join(':');
    } catch { return null; }
  }
  const original = identity();
  if (!original) return null;
  return { name: basename(path), resolve: () => identity() === original ? path : null };
}

function launch(argv) {
  const marker = argv.indexOf('--send-to-hermes');
  return {
    background: argv.includes('--background'),
    files: marker < 0 ? [] : argv.slice(marker + 1).filter(local),
  };
}

function file(name, bytes) {
  if (!bytes.length || bytes.length > limit) throw new Error('Invalid size');
  const mime = types[extname(name).toLowerCase()] || 'application/octet-stream';
  return { type: 'file', name, mime, base64: bytes.toString('base64') };
}

async function stage(paths) {
  if (paths.length > 10) throw new Error('Too many files');
  const actions = [];
  let remaining = limit;
  for (const path of paths) {
    if (!local(path) || !(await lstat(path)).isFile()) throw new Error('Not a regular local file');
    const handle = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    try {
      const info = await handle.stat();
      if (!info.isFile() || info.size > remaining || !info.size) throw new Error('Invalid file');
      // A growing file cannot exceed the checked allocation.
      const bytes = Buffer.alloc(info.size);
      let offset = 0;
      while (offset < bytes.length) {
        const { bytesRead } = await handle.read(bytes, offset, bytes.length - offset);
        if (!bytesRead) throw new Error('File changed');
        offset += bytesRead;
      }
      remaining -= info.size;
      actions.push(file(basename(path), bytes));
    } finally {
      await handle.close();
    }
  }
  return actions;
}

function cropBounds({ width, height }, points) {
  if (!Array.isArray(points) || points.length !== 4 ||
      !Array.from(points).every(n => Number.isFinite(n) && n >= 0 && n <= 1)) return null;
  const [a, b, c, d] = points.map((n, i) => Math.round(n * (i % 2 ? height : width)));
  if (a === c || b === d) return null;
  return { x: Math.min(a, c), y: Math.min(b, d), width: Math.abs(a - c), height: Math.abs(b - d) };
}

function image(name, value) {
  if (!value || value.isEmpty()) throw new Error('No image');
  return file(name, value.toPNG());
}

function text(value) {
  if (!value.trim() || value.length > 100000) throw new Error('Invalid text');
  return { type: 'text', text: value };
}

async function clipboardPNG(items) {
  const item = items.find(item => item.types.includes('image/png'));
  if (!item) throw new Error('No image');
  const png = await item.getType('image/png');
  if (png.size > limit) throw new Error('Invalid size');
  return file('clipboard.png', Buffer.from(await png.arrayBuffer()));
}

module.exports = { launch, stage, image, text, clipboardPNG, cropBounds, savedDownload };