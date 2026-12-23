function sessionPath(id) {
  if (typeof id !== 'string' || !id.trim() || !id.isWellFormed() || id === '.' || id.includes('..') ||
      /[\x00-\x1f/\\]/.test(id)) {
    throw new Error('Invalid session ID.');
  }
  return `/${encodeURIComponent(id)}`;
}

function session(row) {
  sessionPath(row.id);
  const title = [row.title, row.preview].find(value => typeof value === 'string' && value.trim());
  // Match the admission rule in gateway/session_api_turn.py.
  const writable = row.source === 'api_server' || row.source === 'bot_room';
  return { id: row.id, title: title || row.id, writable };
}

function partText(part) {
  if (typeof part === 'string') return part;
  if (['text', 'input_text', 'output_text'].includes(part?.type) && typeof part.text === 'string') return part.text;
  if (part?.type === 'image_url' || part?.type === 'input_image') return '[Image]';
  if (part?.type === 'input_audio') return '[Audio]';
  return '';
}

function message({ role, content, display_kind, tool_calls }) {
  if (role !== 'user' && role !== 'assistant') return null;
  if ((display_kind && !['chat', 'final'].includes(display_kind)) || tool_calls?.length) return null;
  const text = Array.isArray(content) ? content.map(partText).filter(Boolean).join('\n') : partText(content);
  return text.trim() ? { role, text } : null;
}

export class ConversationApi {
  #url;
  #token;

  constructor(baseUrl, token) {
    const invalid = 'Use an HTTPS server origin or a loopback HTTP origin without a path.';
    // Check the raw authority too: URL normalizes dot segments and backslashes.
    if (typeof baseUrl !== 'string' || !/^https?:\/\/[^@/?#\\\s]+\/?$/i.test(baseUrl) || !URL.canParse(baseUrl)) {
      throw new Error(invalid);
    }
    const { protocol, hostname, origin } = new URL(baseUrl);
    const loopback = hostname === 'localhost' || hostname === '[::1]' || /^127(?:\.\d+){3}$/.test(hostname);
    if (protocol !== 'https:' && !loopback) throw new Error(invalid);
    if (typeof token !== 'string' || !/^[!-~]+$/.test(token)) throw new Error('Enter a valid API token.');
    this.#url = origin + '/api/sessions';
    this.#token = token;
  }

  async #request(path, project, body) {
    const headers = { Authorization: `Bearer ${this.#token}` };
    if (body) headers['Content-Type'] = 'application/json';
    const uncertain = 'Hermes may have processed the request. Refresh before retrying.';
    let response;
    try {
      response = await fetch(this.#url + path, {
        method: body ? 'POST' : 'GET', headers, body: JSON.stringify(body),
        credentials: 'omit', redirect: 'error', cache: 'no-store', referrerPolicy: 'no-referrer',
      });
    } catch {
      throw new Error(body ? uncertain : 'Could not reach Hermes.');
    }
    if (!response.ok) {
      if (body && (response.status === 408 || response.status >= 500)) throw new Error(uncertain);
      throw new Error(`Hermes request failed (HTTP ${response.status}).`);
    }
    try {
      return project(await response.json());
    } catch {
      throw new Error(body ? uncertain : 'Invalid response from Hermes.');
    }
  }

  async send(id, text) {
    // Hermes caps text by Unicode code point. Reject rather than send a partial prompt.
    if (typeof text !== 'string' || !text.trim() || [...text].length > 65_536) {
      throw new Error('Enter a message of up to 65,536 characters.');
    }
    const accepted = await this.#request(`${sessionPath(id)}/chat`, result => {
      // A live Bot Chat can acknowledge delivery before the reply is available.
      if (result.object === 'hermes.session.chat.queued') return ['queued', 'claimed'].includes(result.status);
      if (result.object !== 'hermes.session.chat.completion') throw new Error();
      return result.status === 'completed' || (!result.status && result.delivery_id);
    }, { message: text });
    if (!accepted) throw new Error('The turn did not complete. Refresh before retrying.');
  }

  async create() {
    return this.#request('', result => session(result.session), {});
  }

  async sessions() {
    const limit = 50; // Hermes may append extra pins beyond the requested window.
    return this.#request(`?limit=${limit}`, result => result.data.slice(0, limit).map(session));
  }

  async messages(id) {
    // With an explicit limit Hermes defaults to the oldest page unless order is set.
    const page = 'order=latest&limit=100&include_compacted=true&tool_preview_chars=1';
    return this.#request(`${sessionPath(id)}/messages?${page}`, result => result.data.map(message).filter(Boolean));
  }
}
