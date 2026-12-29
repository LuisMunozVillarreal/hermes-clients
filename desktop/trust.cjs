const tls = require('node:tls');
const http = require('node:http');
const { isIP } = require('node:net');
const { createHash } = require('node:crypto');
const { join } = require('node:path');
const fs = require('node:fs');
const { Readable } = require('node:stream');

const unknownIssuer = new Set(['DEPTH_ZERO_SELF_SIGNED_CERT', 'SELF_SIGNED_CERT_IN_CHAIN',
  'UNABLE_TO_VERIFY_LEAF_SIGNATURE', 'UNABLE_TO_GET_ISSUER_CERT_LOCALLY', 'UNABLE_TO_GET_ISSUER_CERT']);

function inspectPeer(host, socket, pin) {
  const cert = socket.getPeerCertificate();
  const fingerprint = cert?.fingerprint256;
  if (!fingerprint) return { error: 'invalid' };
  if (pin && pin !== fingerprint) return { error: 'changed' };
  const now = Date.now();
  if (!(Date.parse(cert.valid_from) <= now && now <= Date.parse(cert.valid_to)) ||
      tls.checkServerIdentity(host, cert) || (!socket.authorized && !unknownIssuer.has(socket.authorizationError))) {
    return { error: 'invalid' };
  }
  return { fingerprint, approved: socket.authorized || !!pin };
}

// Handshake only. No HTTP bytes are written until the exact socket is checked.
function handshake(url, signal) {
  const host = url.hostname.replace(/^\[|\]$/g, '');
  return new Promise((resolve, reject) => {
    const socket = tls.connect({ host, port: Number(url.port || 443), signal,
      servername: isIP(host) ? undefined : host, rejectUnauthorized: false });
    socket.setTimeout(12000, () => socket.destroy(Error('TLS timeout')));
    socket.once('error', reject);
    socket.once('secureConnect', () => {
      socket.setTimeout(0);
      resolve({ host, socket });
    });
  });
}

function certificates(directory) {
  const active = new Map();
  const filename = origin => join(directory, createHash('sha256').update(origin).digest('hex'));
  function read(origin) {
    try {
      const pin = fs.readFileSync(filename(origin), 'utf8');
      if (!/^(?:[A-F0-9]{2}:){31}[A-F0-9]{2}$/.test(pin)) throw Error('Invalid pin');
      return pin;
    } catch (error) {
      if (error.code !== 'ENOENT') throw error;
    }
  }
  async function manage(action, origin, confirm) {
    const url = new URL(origin);
    if (url.protocol !== 'https:' || url.origin !== origin) return { error: 'invalid' };
    if (action === 'forget') {
      fs.rmSync(filename(origin), { force: true });
      for (const [socket, server] of active) if (server === origin) socket.destroy();
      return { forgotten: true };
    }
    if (action !== 'prepare') return { error: 'invalid' };
    const { host, socket } = await handshake(url);
    let peer, pin;
    try {
      pin = read(origin);
      peer = inspectPeer(host, socket, pin);
    } finally { socket.destroy(); }
    if (peer.error) return peer;
    if (!peer.approved) {
      if (!await confirm(peer.fingerprint)) return { error: 'cancelled' };
      fs.mkdirSync(directory, { recursive: true, mode: 0o700 });
      fs.writeFileSync(filename(origin), peer.fingerprint, { mode: 0o600, flag: 'wx' });
      pin = peer.fingerprint;
    }
    return { pin };
  }

  async function forward(request, url) {
    const origin = request.headers.get('x-bridge-origin');
    const pin = request.headers.get('x-bridge-pin');
    const authorization = request.headers.get('authorization');
    const { method, signal } = request;
    if (!origin || !origin.startsWith('https://') || new URL(origin).origin !== origin ||
        !authorization?.startsWith('Bearer ') || !['POST','GET'].includes(method) || !pin || read(origin) !== pin ||
        !/^\/api\/plugins\/hermes-clients\/v1\/[a-z]+(?:\/[a-zA-Z0-9_-]+)?$/.test(url.pathname)) return Response.error();
    const target = new URL(origin);
    const headers = { authorization, host: target.host, origin: 'bridge://app' };
    let body;
    if (method === 'POST') {
      body = Buffer.from(await request.arrayBuffer());
      headers['content-type'] = request.headers.get('content-type') || 'application/octet-stream';
      headers['content-length'] = body.length;
    }
    const { host, socket } = await handshake(target, signal);
    try {
      const peer = inspectPeer(host, socket, pin);
      if (peer.error || read(origin) !== pin || signal.aborted) {
        socket.destroy();
        return new Response(null, { status: 495, headers: { 'X-Bridge-TLS': peer.error || 'invalid' } });
      }
      active.set(socket, origin);
      socket.once('close', () => active.delete(socket));
      // HTTP framing on the already verified TLS socket. No pool, new DNS lookup or redirects.
      const res = await new Promise((resolve, reject) => {
        http.request({ createConnection: () => socket, method, headers, signal,
          path: url.pathname + url.search }, resolve).on('error', reject).end(body);
      });
      const status = res.statusCode;
      if (status >= 300 && status < 400) { socket.destroy(); return Response.error(); }
      const type = res.headers['content-type']?.split(';')[0];
      const safe = /^(application\/json|text\/event-stream|image\/(png|jpeg|gif|webp)|audio\/[\w.+-]+)$/.test(type);
      return new Response(status === 204 || status === 205 ? null : Readable.toWeb(res), { status,
        headers: { 'Cache-Control':'no-store', 'X-Content-Type-Options':'nosniff',
          'Content-Type': safe ? type : 'application/octet-stream' } });
    } catch (error) { socket.destroy(); throw error; }
  }
  return { manage, forward };
}
module.exports = { certificates, inspectPeer };
