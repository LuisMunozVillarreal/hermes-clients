// One view of one authenticated profile. The server, not a device cache, owns history.
export function createSession(api, identity, notify) {
  const state = { identity, sessions: [], current: null, messages: [], before: null, delta: '',
    online: true, activity: { sessions: {}, commands: [] } };
  const listeners = new Set();
  let view = 0, listRequest = 0, latest = 0, activityRequest = 0, closed = false;
  function publish(reason, detail) {
    if (closed) return;
    for (const listener of listeners) listener(state, reason, detail);
  }
  let listing;
  async function list(onlyChanges = false) {
    const ticket = listing = ++listRequest;
    let sessions;
    try { ({sessions} = await api.get('/sessions')); }
    finally { if (listing === ticket) listing = null; }
    if (ticket !== listRequest || closed) return;
    if (onlyChanges && JSON.stringify(state.sessions) === JSON.stringify(sessions)) return;
    state.sessions = sessions;
    if (state.current) state.current = sessions.find(s => s.id === state.current.id) ?? state.current;
    if (state.current?.unread === 0) state.keepUnread = false;
    publish('sessions');
  }
  async function activity() {
    const ticket = ++activityRequest;
    const data = await api.get('/activity');
    if (ticket === activityRequest && !closed) {
      state.activity = data;
      publish('activity');
    }
  }
  let loading;
  async function history(jumpId) {
    if (!state.current) return;
    const ticket = loading = ++latest;
    try { await readHistory(state.current, ticket, jumpId); }
    finally { if (loading === ticket) loading = null; }
  }
  async function readHistory(current, ticket, jumpId) {
    const valid = () => !closed && ticket === latest && state.current?.id === current.id;
    const page = await api.get('/history', {session:current.id});
    if (!valid()) return;
    // Do not discard earlier pages on refresh. Rejoin across a long offline interval.
    let messages = page.messages;
    let before = page.before;
    const anchor = state.messages.at(-1)?.id;
    const seen = new Set();
    while (before && !seen.has(before) && ((jumpId && !messages.some(m => m.id === jumpId)) ||
        (anchor && !messages.some(m => m.id === anchor)))) {
      seen.add(before);
      const older = await api.get('/history', {session:current.id, before});
      if (!valid()) return;
      messages = older.messages.concat(messages);
      before = older.before;
    }
    if (state.messages.length && messages.some(m => m.id === anchor)) {
      const first = state.messages.findIndex(m => m.id === messages[0]?.id);
      if (first >= 0) {
        messages = state.messages.slice(0,first).concat(messages);
        before = state.before;
      }
    }
    if (messages.at(-1)?.role === 'assistant' && messages.at(-1)?.id !== anchor) state.delta = '';
    state.messages = messages;
    state.before = before;
    ctx.jumpId = jumpId;
    publish('history');
    ctx.jumpId = null;
  }
  async function loadOlder() {
    const session = state.current?.id, before = state.before, now = view;
    if (!session || !before) return;
    const older = await api.get('/history', {session, before});
    if (now !== view || closed || before !== state.before) return;
    const existing = new Set(state.messages.map(m => m.id));
    state.messages = older.messages.filter(m => !existing.has(m.id)).concat(state.messages);
    state.before = older.before;
    publish('history');
  }
  async function open(id, jumpId, navigation = 'push') {
    if (closed) return;
    ++view;
    ++latest;
    state.keepUnread = false;
    state.current = id ? state.sessions.find(s => s.id === id) ?? {id, title:id, writable:true} : null;
    state.messages = [];
    state.delta = '';
    state.before = null;
    publish(id ? 'open' : 'new', {jumpId, navigation});
    if (id) await history(jumpId);
  }
  // External writers may have no live gateway binding. Check the list first;
  // avoid downloading and rendering a full transcript on every idle tick.
  let checking = false;
  async function checkChanges() {
    if (closed || checking || listing) return;
    checking = true;
    const current = state.current, ticket = latest;
    try {
      await list(true);
      if (closed || !current || ticket !== latest || loading === ticket) return;
      const {lastId, updated} = state.current;
      if ((lastId && lastId !== state.messages.at(-1)?.id) || updated !== current.updated) await history();
    } finally { checking = false; }
  }
  async function refresh() {
    await Promise.all([list(), history(), activity().catch(() => notify('Activity is unavailable.', true))]);
  }
  async function send(payload) {
    if (closed || !state.online) throw Object.assign(Error('Offline'), {offline:true});
    const initial = view;
    const result = await api.post('/send', payload);
    if (!closed) {
      try {
        if (!payload.session && result.session && initial === view && !state.current) await open(result.session, null, 'replace');
        await refresh();
      } catch { notify('Message accepted. Refresh to load the conversation.', true); }
      if (result.warning) notify(result.warning, true);
    }
    return result;
  }
  async function action(body) {
    const result = await api.post('/action', body);
    await refresh().catch(() => notify('Action received. Refresh to check the result.', true));
    return result;
  }
  async function meta(session, patch) {
    const result = await api.post('/meta', {session, patch});
    if (state.current?.id === session && 'unread' in patch) state.keepUnread = patch.unread;
    await list();
    return result;
  }
  async function newBranch(id) {
    const result = await action({action:'branch',session:state.current.id,id});
    if (result.session) await open(result.session);
  }
  function subscribe(fn) { listeners.add(fn); return () => listeners.delete(fn); }
  const ctx = {state, identity, api, notify, subscribe, publish, refresh, checkChanges, activity, list, history, open,
    loadOlder, meta, action, send, newBranch, close() { closed = true; listeners.clear(); api.close(); }};
  return ctx;
}
