const plugin = '/api/plugins/hermes-clients';

// Shared links always open the plugin UI, never an app-local URL or a connection query.
export function workspaceLink(origin, session, message) {
  const params = new URLSearchParams({session});
  if (message != null) params.set('message', message);
  return `${origin}${plugin}/ui/workspace.html#${params}`;
}

export function browserOrigin() {
  const page = globalThis.location;
  if (!['http:', 'https:'].includes(page?.protocol) || page.hostname === 'appassets.androidplatform.net') return null;
  return page.origin;
}

// Authenticated fetch, including the event stream. No URL tokens or automatic POST retries.
export class WorkspaceClient {
  #token;
  #fetch;
  #lifetime = new AbortController();
  constructor(url, token = '', transport = fetch.bind(globalThis)) {
    if (!/^https?:\/\/[^@/?#\\\s]+\/?$/i.test(url)) throw Error('Enter a bare HTTPS origin.');
    const {origin, protocol, hostname} = new URL(url);
    if (protocol !== 'https:' && !['localhost','127.0.0.1','[::1]'].includes(hostname)) {
      throw Error('Use a trusted HTTPS connection.');
    }
    if (typeof token !== 'string' || (token ? !/^[!-~]+$/.test(token) : origin !== browserOrigin())) {
      throw Error('Enter a valid access token.');
    }
    this.origin = origin;
    this.#token = token;
    this.#fetch = transport;
  }
  close() {
    this.#lifetime.abort();
    this.#token = '';
  }
  async #request(path, params, body, format = 'json') {
    if (!/^\/[a-z]+(?:\/[a-zA-Z0-9_-]+)?$/.test(path)) throw Error('Invalid client route.');
    const url = new URL(this.origin + plugin + '/v1' + path);
    for (const [key, value] of Object.entries(params)) if (value != null) url.searchParams.set(key, value);
    const write = body !== undefined;
    const headers = this.#token ? { Authorization: 'Bearer ' + this.#token } : {};
    if (write) headers['Content-Type'] = body instanceof Blob ? body.type || 'application/octet-stream' : 'application/json';
    const controller = new AbortController();
    const stop = () => controller.abort();
    const lifetime = this.#lifetime.signal;
    if (lifetime.aborted) throw Error('Disconnected.');
    lifetime.addEventListener('abort', stop, { once: true });
    const timer = setTimeout(stop, path === '/files' ? 180000 : 60000);
    let status = 0;
    try {
      const response = await this.#fetch(url, {
        method: write ? 'POST' : 'GET', headers, signal: controller.signal,
        credentials: this.#token ? 'omit' : 'same-origin', redirect: 'error', cache: 'no-store',
        // no-referrer would send Origin: null on cookie writes, which the Webapp rejects.
        referrerPolicy: this.#token ? 'no-referrer' : 'strict-origin',
        body: body instanceof Blob ? body : JSON.stringify(body),
      });
      status = response.status;
      if (!response.ok) throw Error();
      if (format === 'stream') return {reader: response.body.getReader(), stop, release: () => lifetime.removeEventListener('abort', stop)};
      if (format === 'blob') return await response.blob();
      return await response.json();
    } catch {
      const uncertain = write && (!status || status >= 500 || [408,409].includes(status) || status < 300);
      const reason = {401:this.#token ? 'Check your Hermes server access token.' : 'Sign in to Hermes in your browser and reconnect.', 403:'This action or origin is not permitted.',
        404:'Check the server address and that the conversation plugin is enabled.', 400:'Hermes Clients could not accept that request.',
        503:'Hermes is unavailable (503). Check that the conversation plugin is enabled and restart the Hermes gateway if needed.',
        413:'The file is too large.'}[status];
      throw Object.assign(Error(uncertain ? 'Delivery is uncertain. Check the conversation before resending.' :
        reason || 'Could not reach the Hermes server.'), {status, uncertain});
    } finally {
      clearTimeout(timer);
      if (format !== 'stream' || status !== 200) lifetime.removeEventListener('abort', stop);
    }
  }
  get(path, params = {}) { return this.#request(path, params); }
  post(path, body) { return this.#request(path, {}, body); }
  upload(file, voice = false) { return this.#request('/files', {name:file.name, voice:voice ? 1 : 0}, file); }
  async download(id) {
    if (!/^[a-zA-Z0-9_-]+$/.test(id)) throw Error('Invalid file.');
    return this.#request('/files/' + id, {}, undefined, 'blob');
  }
  async events(after, device, onEvent, onOpen) {
    const {reader, stop, release} = await this.#request('/events', {after,device}, undefined, 'stream');
    try {
      const decoder = new TextDecoder();
      let buffer = '';
      onOpen?.();
      for (;;) {
        const timeout = setTimeout(stop, 45000);
        let part;
        try { part = await reader.read(); } finally { clearTimeout(timeout); }
        if (part.done) return;
        buffer += decoder.decode(part.value, {stream:true});
        const lines = buffer.split('\n');
        buffer = lines.pop();
        for (const line of lines) if (line.startsWith('data:')) onEvent(JSON.parse(line.slice(5)));
        if (buffer.length > 1024 * 1024) throw Error('Event too large.');
      }
    } finally { stop(); release(); }
  }
}
