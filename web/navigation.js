import { workspaceLink } from './client.js';

const filters = {
  unread: ['Unread', s => s.unread > 0],
  pinned: ['Pinned', s => s.pinned],
  bookmarks: ['Bookmarked', s => s.bookmarks?.length],
  running: ['Running', (_, a) => a.running],
  idle: ['Idle', (_, a) => a.running === false],
  completed: ['Completed', (_, a) => a.outcome === 'completed'],
  failed: ['Failed', (_, a) => a.outcome === 'failed'],
  waiting: ['Waiting', (_, a) => a.status === 'waiting' || a.requests?.length],
  queued: ['Queued', (_, a) => a.status === 'queued' || a.agents?.some(agent => agent.status === 'queued')],
  tools: ['Using tools', (_, a) => a.tool],
  agents: ['Agents', (_, a) => a.agents?.length],
  runningAgents: ['Running agents', (_, a) => a.agents?.some(agent => agent.status === 'running')],
  queuedAgents: ['Queued agents', (_, a) => a.agents?.some(agent => agent.status === 'queued')],
  processes: ['Processes', (_, a) => a.processes?.length],
  requests: ['Needs input', (_, a) => a.requests?.length],
  approvals: ['Approvals', (_, a) => a.requests?.some(r => r.kind === 'approval')],
  questions: ['Questions', (_, a) => a.requests?.some(r => r.kind === 'clarify')],
};

function matchesView(s, activity, { tab = 'open', folder, filter }, now) {
  if (folder && s.folder !== folder) return false;
  if (tab === 'open' && (s.closed || s.snooze > now)) return false;
  if (tab === 'closed' && !s.closed) return false;
  if (tab === 'snoozed' && !(s.snooze > now)) return false;
  return !filter || filters[filter][1](s, activity[s.id] ?? {});
}

export function conversations(sessions, activity, view, now) {
  return sessions.filter(s => matchesView(s, activity, view, now))
    .sort((a, b) => Number(!!b.pinned) - Number(!!a.pinned) || (b.updated ?? 0) - (a.updated ?? 0));
}

// Cursors and message IDs are opaque. A page may end exactly on the read marker.
export async function firstUnread(api, session, cancelled = () => false) {
  if (session.firstUnreadId) return session.firstUnreadId;
  const { id, lastId, readId, unread } = session;
  if (lastId && (unread === 1 || readId === lastId)) return lastId;
  const seen = new Set();
  let before, next, remaining = unread, counting = !lastId;
  do {
    const page = await api.get('/history', before ? { session: id, before } : { session: id });
    if (cancelled()) return;
    for (let i = page.messages.length - 1; i >= 0; i--) {
      const message = page.messages[i].id;
      if (message === readId) return next ?? lastId;
      if (message === lastId) counting = true;
      if (counting && Number.isInteger(remaining) && --remaining === 0) return message;
      next = message;
    }
    before = page.before;
    if (seen.has(before)) break;
    seen.add(before);
  } while (before);
  return next ?? lastId;
}

function element(tag, className, ...children) {
  const node = document.createElement(tag);
  node.className = className;
  node.append(...children);
  return node;
}

function button(text, click, className = '') {
  const node = element('button', className, text);
  node.type = 'button';
  node.onclick = click;
  return node;
}

function select(label, choices) {
  const node = element('select', '');
  node.setAttribute('aria-label', label);
  for (const [value, text] of choices) node.add(new Option(text, value));
  return node;
}

const day = new Intl.DateTimeFormat('en', { month: 'short', day: 'numeric' });
const clock = new Intl.DateTimeFormat('en', { hour: 'numeric', minute: '2-digit' });
const now = () => Math.floor(Date.now() / 1000);
const title = s => s.title || s.id;

const icons = {
  unread: 'M3 5h18v14H3z M3 6l9 7 9-7',
  agents: 'M4 7h16v13H4z M12 3v4 M9 12v2 M15 12v2 M1 11v5 M23 11v5',
  processes: 'M2 4h20v16H2z M6 9l3 3-3 3 M12 15h5',
};

function indicator(kind, count, label) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS(svg.namespaceURI, 'path');
  path.setAttribute('d', icons[kind]);
  svg.append(path);
  const badge = element('span', 'nav-indicator', svg, count);
  badge.title = `${count} ${label}`;
  badge.setAttribute('role', 'img');
  badge.setAttribute('aria-label', badge.title);
  return badge;
}

function details(s, work) {
  const date = new Date(s.updated * 1000);
  const recent = date.toDateString() === new Date().toDateString();
  const stamp = s.updated != null && Number.isFinite(+date) && (recent ? clock : day).format(date);
  const wake = new Date(s.snooze * 1000);
  const waiting = filters.waiting[1](s, work);
  return [waiting ? 'Needs input' : work.running && work.status !== 'queued' && 'Hermes is typing',
    filters.queued[1](s, work) && 'Queued', s.closed && 'Closed',
    s.snooze > now() && `Until ${day.format(wake)} ${clock.format(wake)}`,
    s.writable === false && 'Read only', s.folder, s.source, stamp].filter(Boolean).join(' · ');
}

export function mountNavigation(root, ctx) {
  const { state } = ctx;
  const tabs = element('div', 'nav-tabs');
  const folder = select('Folder', [['', 'All folders']]);
  const filter = select('Filter conversations', [['', 'All activity'],
    ...Object.entries(filters).map(([key, [label]]) => [key, label])]);
  const controls = element('div', 'nav-controls', folder, filter);
  const list = element('div', 'nav-list');
  const summary = element('div', 'nav-count');
  const dialog = element('dialog', 'nav-dialog');
  dialog.setAttribute('aria-labelledby', 'nav-name');
  summary.setAttribute('role', 'status');
  const input = element('input', '');
  input.type = 'search';
  input.placeholder = 'Search for titles or text';
  input.setAttribute('aria-label', 'Search conversations');
  input.autocomplete = 'off';
  const scope = select('Search scope', [['all', 'Titles and messages'], ['title', 'Titles'],
    ['message', 'Messages'], ['session', 'This conversation']]);
  const clear = button('×', clearSearch, 'nav-clear');
  clear.setAttribute('aria-label', 'Clear search');
  const advanced = element('details', 'nav-advanced', element('summary', '', 'Advanced search'), tabs, scope, controls, summary);
  const search = element('form', 'nav-search', element('div', '', input, clear), advanced);
  search.setAttribute('role', 'search');
  root.setAttribute('aria-label', 'Chats');
  root.replaceChildren(search, list, dialog);
  let scoped, results, searchTimer, queryId = 0;
  let tab, folders = [], limit = 60, wakeTimer;
  let navigation = 0;

  function reset() {
    list.scrollTop = 0;
    limit = 60;
    render();
  }
  folder.onchange = filter.onchange = reset;
  for (const label of ['Open', 'Closed', 'Snoozed', 'All']) {
    tabs.append(button(label, () => { tab = label.toLowerCase(); reset(); }));
  }

  function cancelSearch() {
    clearTimeout(searchTimer);
    queryId++;
  }
  function clearSearch() {
    cancelSearch();
    scoped = results = tab = null;
    folder.value = filter.value = '';
    input.value = '';
    scope.value = 'all';
    reset();
    input.focus();
  }
  function scheduleSearch(event) {
    cancelSearch();
    results = input.value.trim() ? { status: 'Searching…' } : null;
    if (results && !event.isComposing) searchTimer = setTimeout(runSearch, 250);
    reset();
  }
  input.oninput = scope.onchange = scheduleSearch;
  input.addEventListener('compositionend', scheduleSearch);
  input.onkeydown = event => {
    if (!event.isComposing && event.key === 'Escape') { event.preventDefault(); clearSearch(); input.blur(); }
  };
  search.onsubmit = event => {
    event.preventDefault();
    cancelSearch();
    runSearch();
  };
  async function runSearch() {
    const query = input.value.trim();
    if (!query) return input.focus();
    const id = queryId;
    const params = { query, scope: scope.value };
    if (scope.value === 'session') {
      scoped ??= state.current;
      if (!scoped) return;
      params.scope = 'message';
      params.session = scoped.id;
    }
    results = { status: 'Searching…' };
    reset();
    try {
      const { sessions, matches } = await ctx.api.get('/sessions', params);
      if (queryId !== id) return;
      const byId = new Map(sessions.map(s => [s.id, s]));
      const hits = matches.map(hit => ({ hit, session: byId.get(hit.session) || { id: hit.session } }));
      if (params.scope !== 'message') {
        for (const session of sessions) hits.push({ session });
      }
      results = { hits };
    } catch {
      if (queryId !== id) return;
      results = { status: 'Search unavailable. Try again.' };
    }
    reset();
  }

  async function open(id, message, unread) {
    const turn = ++navigation;
    try {
      if (unread) message = await firstUnread(ctx.api, unread, () => navigation !== turn);
      if (navigation === turn) await ctx.open(id, message);
    } catch {
      if (root.contains(list) && (navigation === turn || state.current?.id === id)) {
        ctx.notify('Could not open this conversation.', true);
      }
    }
  }

  function options(s) {
    const heading = element('h2', '', 'Conversation options');
    heading.id = 'nav-name';
    const cancel = button('×', () => dialog.close());
    cancel.setAttribute('aria-label', 'Close');
    dialog.setAttribute('closedby', 'any');
    const error = element('p', '');
    error.setAttribute('role', 'alert');
    const actions = element('div', 'nav-actions');
    const update = async patch => {
      if (form.inert) return;
      if (!Object.keys(patch).length) return dialog.close();
      form.inert = actions.inert = true;
      try {
        await ctx.meta(s.id, patch);
        if (form.isConnected) dialog.close();
      } catch {
        error.textContent = 'Could not save changes. Check your connection.';
      } finally {
        form.inert = actions.inert = false;
      }
    };
    const name = element('input', '');
    name.setAttribute('aria-label', 'Title');
    name.value = s.title || '';
    const group = element('input', '');
    group.setAttribute('aria-label', 'Folder name');
    group.placeholder = 'Choose or create a folder';
    group.maxLength = name.maxLength = 256;
    group.value = s.folder || '';
    const choices = element('datalist', '', ...folders.map(value => new Option(value, value)));
    choices.id = 'nav-folders';
    group.setAttribute('list', choices.id);
    const save = element('button', 'nav-save', 'Save');
    const form = element('form', '', element('label', '', 'Title', name),
      element('label', '', 'Folder name', group), choices, save);
    form.onsubmit = event => {
      event.preventDefault();
      const patch = {};
      if (name.value.trim() !== (s.title || '')) patch.title = name.value.trim();
      if (group.value.trim() !== (s.folder || '')) patch.folder = group.value.trim();
      if (patch.title === '') {
        error.textContent = 'Enter a title.';
        name.focus();
        return;
      }
      update(patch);
    };
    actions.append(
      button('Search here', () => {
        dialog.close();
        clearSearch();
        scoped = s;
        scope.value = 'session';
        advanced.open = true;
        render();
        input.focus();
      }),
      button(s.pinned ? 'Unpin' : 'Pin', () => update({ pinned: !s.pinned })),
      button(s.unread ? 'Mark read' : 'Mark unread', () => update({ unread: !s.unread })),
      button(s.closed ? 'Reopen' : 'Close conversation', () => update({ closed: !s.closed })),
    );
    if (s.snooze > now()) actions.append(button('Unsnooze', () => update({ snooze: null })));
    else {
      const duration = select('Snooze for', [['3600', '1 hour'], ['14400', '4 hours'],
        ['86400', '1 day'], ['604800', '1 week']]);
      actions.append(element('div', 'nav-duration', duration,
        button('Snooze', () => update({ snooze: now() + Number(duration.value) }))));
    }
    const copy = button('Copy link', async () => {
      try {
        await navigator.clipboard.writeText(workspaceLink(ctx.api.origin, s.id));
        if (copy.isConnected) {
          dialog.close();
          ctx.notify('Conversation link copied.');
        }
      } catch { error.textContent = 'Could not copy the link.'; }
    }, 'nav-copy');
    actions.append(copy);
    dialog.replaceChildren(element('div', 'nav-top', heading, cancel), form, error, actions);
    dialog.showModal();
  }

  function row(s, hit) {
    const link = element('a', 'nav-link', element('bdi', '', title(s)));
    link.title = title(s);
    link.href = workspaceLink(ctx.api.origin, s.id, hit?.id);
    link.onclick = event => { event.preventDefault(); open(s.id, hit?.id); };
    if (s.id === state.current?.id) link.setAttribute('aria-current', 'page');
    if (hit) {
      const snippet = element('span', 'nav-snippet', hit.text);
      const at = hit.text.toLowerCase().indexOf(input.value.trim().toLowerCase());
      if (at >= 0) {
        const end = at + input.value.trim().length;
        snippet.replaceChildren(hit.text.slice(0, at), element('mark', '', hit.text.slice(at, end)), hit.text.slice(end));
      }
      link.append(snippet);
      return element('div', 'nav-row', link);
    }
    const work = state.activity.sessions?.[s.id] ?? {};
    const status = details(s, work);
    if (status) link.append(element('small', work.running || work.requests?.length ? 'working' : '', status));
    const resources = element('span', 'nav-resources');
    for (const kind of ['agents', 'processes']) {
      const count = work[kind]?.filter(item => /^(running|working|starting|waiting)$/i.test(item.status)).length;
      if (!count) continue;
      const label = kind === 'agents' ? (count === 1 ? 'subagent' : 'subagents')
        : (count === 1 ? 'process' : 'processes');
      resources.append(indicator(kind, count, `active ${label}`));
    }
    if (resources.childElementCount) link.append(resources);
    const item = element('div', 'nav-row', link);
    if (s.unread > 0) {
      const count = s.unread === true ? 1 : s.unread;
      const badge = button(indicator('unread', count, 'unread'), () => open(s.id, null, s), 'nav-unread');
      badge.title = 'Jump to first unread';
      badge.setAttribute('aria-label', `${count} unread in ${title(s)}. Jump to first unread`.trim());
      item.append(badge);
    }
    const more = button('•••', () => options(s), 'nav-more');
    more.setAttribute('aria-label', `Options for ${title(s)}`);
    more.setAttribute('aria-haspopup', 'dialog');
    item.append(more);
    return item;
  }

  function render() {
    const names = [...new Set(state.sessions.map(s => s.folder).filter(Boolean))].sort();
    if (names.length !== folders.length || names.some((name, i) => folders[i] !== name)) {
      const selected = folder.value;
      folders = names;
      folder.replaceChildren(new Option('All folders', ''), ...names.map(name => new Option(name, name)));
      if (folders.includes(selected)) folder.value = selected;
    }
    // Search across all chats unless a status was chosen explicitly.
    const status = tab ?? (results ? 'all' : 'open');
    for (const btn of tabs.children) btn.setAttribute('aria-pressed', btn.textContent.toLowerCase() === status);
    clearTimeout(wakeTimer);
    const time = now();
    const next = state.sessions.reduce((n, s) => s.snooze > time ? Math.min(n, s.snooze) : n, Infinity);
    if (Number.isFinite(next)) wakeTimer = setTimeout(render, Math.min(2e9, (next - time) * 1000));
    const view = { tab: status, filter: filter.value, folder: folder.value };
    const target = scoped ?? state.current;
    const option = scope.querySelector('[value=session]');
    option.disabled = !target;
    option.textContent = target ? `In: ${title(target)}` : 'This conversation';
    if (!target && scope.value === 'session') scope.value = 'all';
    clear.hidden = !input.value && scope.value === 'all' && !tab && !view.folder && !view.filter;
    const activity = state.activity.sessions ?? {};
    const latest = results && new Map(state.sessions.map(s => [s.id, s]));
    const rows = results ? (results.hits ?? []).filter(({ session }) => {
      const s = latest.get(session.id) ?? session;
      return matchesView(s, activity, view, time);
    }) : conversations(state.sessions, activity, view, time);
    if (results) {
      summary.textContent = results.status ?? (rows.length ? `${rows.length} result${rows.length === 1 ? '' : 's'}` : 'No results');
    } else {
      const unread = rows.filter(s => s.unread > 0).length;
      summary.textContent = `${rows.length} chat${rows.length === 1 ? '' : 's'} · ${unread} unread chat${unread === 1 ? '' : 's'}`;
    }
    const fragment = document.createDocumentFragment();
    let group;
    for (const item of rows.slice(0, limit)) {
      const { session, hit } = results ? item : { session: item };
      const heading = results ? (hit ? 'Messages' : 'Chats') : (session.pinned ? 'Pinned' : '');
      if (heading && heading !== group) fragment.append(element('h3', '', heading));
      group = heading;
      fragment.append(row(latest?.get(session.id) ?? session, hit));
    }
    if (!rows.length) {
      const empty = view.folder || view.filter ? 'No chats match these filters. Clear to reset.'
        : status === 'closed' ? 'No closed chats. Close a chat in its options to see it here.'
        : 'No chats in this view.';
      fragment.append(element('p', results ? 'nav-search-status' : '', results ? results.status ?? 'No results' : empty));
    }
    if (rows.length > limit) fragment.append(button('Show more', () => { limit += 60; render(); }));
    const active = document.activeElement;
    const key = active?.closest('.nav-row')?.querySelector('a')?.hash;
    list.replaceChildren(fragment);
    if (key && active.className) {
      const sameRow = [...list.querySelectorAll('a')].find(link => link.hash === key)?.parentElement;
      sameRow?.getElementsByClassName(active.className)[0]?.focus({ preventScroll: true });
    }
  }

  render();
  const unsubscribe = ctx.subscribe((_, reason) => {
    if (reason === 'open' || reason === 'new') navigation++;
    if (['sessions', 'activity', 'open', 'new'].includes(reason)) render();
  });
  return () => {
    unsubscribe();
    cancelSearch();
    navigation++;
    clearTimeout(wakeTimer);
    root.replaceChildren();
  };
}