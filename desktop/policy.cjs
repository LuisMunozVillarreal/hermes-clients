const { readdirSync } = require('node:fs');
const { join } = require('node:path');
const { pathToFileURL } = require('node:url');

const origin = 'bridge://app';
const workspace = `${origin}/workspace.html`;
const basic = `${origin}/index.html`;

// Enumerate once. A request never decides which filesystem path to read.
function assets(root) {
  const files = new Map();
  function visit(directory, prefix) {
    for (const entry of readdirSync(directory, { withFileTypes: true })) {
      const { name } = entry;
      if (/^\.|^package.*\.json$|(?:^|[_.-])(?:node_modules|tests?|spec|build|scripts?|tools?|dev)(?:$|[_.-])/i.test(name)) continue;
      const path = join(directory, name);
      const url = prefix + encodeURIComponent(name);
      if (entry.isDirectory()) visit(path, `${url}/`);
      else if (entry.isFile() && ((url.startsWith(`${origin}/vendor/`) && name.endsWith('.txt')) ||
        /\.(?:html|m?js|css|png|ico|jpe?g|webp|gif|svg|woff2?|ttf|otf|eot|wasm|json|webmanifest|avif|mp3|ogg|wav)$/i.test(name))) {
        files.set(url, pathToFileURL(path).href);
      }
    }
  }
  visit(root, `${origin}/`);
  return files;
}

function isWorkspace(url) {
  return url?.split('#', 1)[0] === workspace;
}

function audio(page, permission, details, requester = origin) {
  if (!isWorkspace(page) || permission !== 'media' || !details.isMainFrame ||
      !isWorkspace(details.requestingUrl) || ![origin, origin + '/'].includes(requester)) return false;
  const types = details.mediaTypes ?? [details.mediaType];
  return types.length === 1 && types[0] === 'audio';
}

function external(value) {
  if (typeof value !== 'string' || value.length > 2048 || /[\x00-\x1f]/.test(value)) return null;
  const url = URL.parse(value);
  if (!url || !['http:', 'https:'].includes(url.protocol) || url.username || url.password) return null;
  return url.href;
}

module.exports = { assets, origin, workspace, basic, audio, external, isWorkspace };