import { workspaceLink } from './client.js';
import { readyForReview } from './alerts.js';

const filters = {
  unread: ['Unread', s => s.unread > 0],
  // A waiting chat may need a viewer attached before prompt bodies are available.
  requests: ['Needs input', (_, a) => a.requests?.length || (a.status === 'waiting' && a.requests == null)],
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
  approvals: ['Approvals', (_, a) => a.requests?.some(r => r.kind === 'approval')],
  questions: ['Questions', (_, a) => a.requests?.some(r => r.kind === 'clarify')],
};

const chatLabels = {all:'chats', open:'open chats', closed:'closed chats', snoozed:'snoozed chats',
  'discord archived':'Discord archived chats'};

const archiveUnknown = s => s.threadId && typeof s.discordArchived !== 'boolean';

function matchesView(s, activity, { tab = 'all', folder, filter }, now) {
  if (folder && s.folder !== folder) return false;
  if (tab === 'discord archived' && s.discordArchived !== true) return false;
  const closed = s.closed || s.discordArchived === true;
  if (tab === 'open' && (closed || archiveUnknown(s) || s.snooze > now)) return false;
  if (tab === 'closed' && !closed) return false;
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
  chat: 'M4 4h16v13H9l-5 4z',
  discord: 'M8 6l-1-2-3 1Q1 10 2 17l5 3 2-3 M16 6l1-2 3 1q3 5 2 12l-5 3-2-3 M6 7q6-3 12 0 M6 16q6 3 12 0 M9 11v2 M15 11v2',
  telegram: 'M2 10l20-8-5 20-6-6-4 3v-6z M7 13l10-7-6 10',
  cli: 'M4 6l6 6-6 6 M12 18h8',
  web: 'M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20 M2 12h20 M12 2q-8 10 0 20 8-10 0-20',
  gui: 'M2 4h20v13H2z M12 17v4 M8 21h8',

  ready: 'M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20 M7 12l3 3 7-7',
  stale: 'M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20 M12 6v6l4 3',
  working: 'M2 12h5l3-9 4 18 3-9h5',
  input: 'M3 4h18v14H9l-6 4z M12 7v4 M12 14v.3',
  unread: 'M3 5h18v14H3z M3 6l9 7 9-7',
  agents: 'M4 7h16v13H4z M12 3v4 M9 12v2 M15 12v2 M1 11v5 M23 11v5',
  processes: 'M2 4h20v16H2z M6 9l3 3-3 3 M12 15h5',
};

function indicator(kind, count, label, className = 'nav-indicator') {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS(svg.namespaceURI, 'path');
  path.setAttribute('d', icons[kind]);
  svg.append(path);
  const badge = element('span', className, svg, count);
  badge.dataset.kind = kind;
  badge.title = count === '?' ? `${label}: unknown` : count === '' ? label : `${count} ${label}`;
  badge.setAttribute('role', 'img');
  badge.setAttribute('aria-label', badge.title);
  return badge;
}

const activeCount = items => items?.filter(item => /^(running|working|starting|waiting)$/i.test(item.status)).length;

// /sessions already groups Discord generations into a single displayed chat.
// Count its tip once, never the raw live bindings or individual search hits.
function workspaceTotals(sessions, activity, fresh, chatCount) {
  const chats = new Map(sessions.map(s => [s.id, s]));
  let unread = 0, running = 0, agents = 0, processes = 0;
  for (const s of chats.values()) {
    unread += Number(s.unread || 0);
    const work = activity[s.id];
    if (!work) continue; // The activity endpoint lists active and recent sessions only.
    if (work.stale) fresh = false;
    if (work.running === null) running = NaN;
    else if (work.running && work.status !== 'queued') running++;
    agents += work.agents === null ? NaN : activeCount(work.agents) ?? 0;
    processes += work.processes === null ? NaN : activeCount(work.processes) ?? 0;
  }
  const live = count => fresh && Number.isFinite(count) ? count : '?';
  return [indicator('chat', chatCount, chatCount === 1 ? 'chat' : 'chats'),
    indicator('unread', unread, unread === 1 ? 'unread message' : 'unread messages'),
    indicator('working', live(running), running === 1 ? 'running main agent' : 'running main agents'),
    indicator('agents', live(agents), agents === 1 ? 'active subagent' : 'active subagents'),
    indicator('processes', live(processes), processes === 1 ? 'active process' : 'active processes')];
}

function details(s, work) {
  const date = new Date(s.updated * 1000);
  const recent = date.toDateString() === new Date().toDateString();
  const stamp = s.updated != null && Number.isFinite(+date) && (recent ? clock : day).format(date);
  const wake = new Date(s.snooze * 1000);
  return [
    filters.queued[1](s, work) && 'Queued', s.closed && 'Closed',
    s.snooze > now() && `Until ${day.format(wake)} ${clock.format(wake)}`,
    s.writable === false && 'Read only', s.folder, s.discordArchived === true && 'Discord archived', stamp].filter(Boolean).join(' · ');
}

export function mountNavigation(root, ctx) {
  const { state } = ctx;
  const tabs = element('div', 'nav-tabs');
  const folder = select('Folder', [['', 'All folders']]);
  const filter = select('Filter conversations', [['', 'All activity'],
    ...Object.entries(filters).map(([key, [label]]) => [key, label])]);
  const controls = element('div', 'nav-controls', folder, filter);
  const list = element('div', 'nav-list');
  const menu = element('div', 'nav-menu');
  menu.popover = 'auto';
  menu.setAttribute('role', 'menu');
  const dialog = element('dialog', 'nav-dialog');
  dialog.setAttribute('aria-labelledby', 'nav-name');
  const input = element('input', '');
  input.type = 'search';
  input.placeholder = 'Search for titles or text';
  input.setAttribute('aria-label', 'Search conversations');
  input.autocomplete = 'off';
  const scope = select('Search scope', [['all', 'Titles and messages'], ['title', 'Titles'],
    ['message', 'Messages'], ['session', 'This conversation']]);
  const clear = button('×', clearSearch, 'nav-clear');
  clear.setAttribute('aria-label', 'Clear search');
  const advanced = element('details', 'nav-advanced', element('summary', '', 'Advanced search'), tabs, scope, controls);
  const search = element('form', 'nav-search', element('div', '', input, clear), advanced);
  search.setAttribute('role', 'search');
  root.setAttribute('aria-label', 'Chats');
  const totals = element('div', 'nav-totals');
  totals.setAttribute('role', 'group');
  totals.setAttribute('aria-label', 'Matching chats and workspace totals');
  root.replaceChildren(totals, search, list, menu, dialog);
  let scoped, results, searchTimer, queryId = 0;
  let tab, folders = [], limit = 60, wakeTimer;
  let navigation = 0;
  // Presence refreshes activity every 20 seconds. Never restore expired work
  // on reconnect until a successful activity response has been published.
  let expires = 0;
  const replies = new Map();
  function snapshot() {
    expires = state.online ? now() + 45 : 0;
    replies.clear();
    for (const s of state.sessions) {
      if (s.firstUnreadId) replies.set(s.id, {first:s.firstUnreadId, last:s.lastId});
    }
  }
  if (Object.keys(state.activity.sessions ?? {}).length) snapshot();

  function reset() {
    list.scrollTop = 0;
    limit = 60;
    render();
  }
  folder.onchange = filter.onchange = reset;
  for (const label of ['All', 'Open', 'Closed', 'Snoozed', 'Discord archived']) {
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
      const hits = matches.map(hit => ({ hit, session: byId.get(hit.session) ??
        state.sessions.find(s => s.id === hit.session) ?? { id: hit.session } }));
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

  // List refreshes replace links even while an action has focus.
  function findLink(hash) {
    return [...list.querySelectorAll('a')].find(link => link.hash === hash);
  }

  function edit(s, key, hash) {
    const snooze = key === 'snooze';
    const name = snooze ? 'Snooze' : key === 'title' ? 'Rename' : 'Move to folder';
    const label = snooze ? 'Snooze for' : key === 'title' ? 'Title' : 'Folder name';
    const heading = element('h2', '', name);
    heading.id = 'nav-name';
    const cancel = button('×', () => dialog.close());
    cancel.setAttribute('aria-label', 'Close');
    const error = element('p', '');
    error.setAttribute('role', 'alert');
    const field = snooze ? select(label, [['3600', '1 hour'], ['14400', '4 hours'],
      ['86400', '1 day'], ['604800', '1 week']]) : element('input', '');
    field.setAttribute('aria-label', label);
    if (!snooze) {
      field.maxLength = 256;
      field.value = s[key] || '';
    }
    const form = element('form', '', element('label', '', label, field));
    if (key === 'folder') {
      field.placeholder = 'Choose or create a folder';
      const choices = element('datalist', '', ...folders.map(value => new Option(value, value)));
      choices.id = 'nav-folders';
      field.setAttribute('list', choices.id);
      form.append(choices, element('small', '', 'Leave blank to remove from the folder.'));
    }
    form.append(error, element('button', 'nav-save', snooze ? 'Snooze' : 'Save'));
    form.onsubmit = async event => {
      event.preventDefault();
      if (form.inert) return;
      const value = snooze ? now() + Number(field.value) : field.value.trim();
      if (key === 'title' && !value) {
        error.textContent = 'Enter a title.';
        field.focus();
        return;
      }
      if (value === (s[key] ?? '')) return dialog.close();
      form.inert = true;
      try {
        await ctx.meta(s.id, {[key]: value});
        if (form.isConnected) dialog.close();
      } catch {
        error.textContent = 'Could not save changes. Check your connection.';
      } finally {
        form.inert = false;
      }
    };
    dialog.replaceChildren(element('div', 'nav-top', heading, cancel), form);
    dialog.setAttribute('closedby', 'any');
    dialog.onclose = () => {
      if (!dialog.open && document.activeElement === document.body) findLink(hash)?.focus({preventScroll:true});
    };
    dialog.showModal();
    field.focus();
    if (!snooze) field.select();
  }

  function openMenu(s, link, point) {
    const { hash } = link;
    const rect = link.getBoundingClientRect();
    function close() {
      menu.hidePopover();
      findLink(hash)?.focus({preventScroll:true});
    }
    function action(label, run, error = 'Could not save changes. Check your connection.') {
      const item = button(label, async () => {
        close();
        try { await run(); }
        catch { if (root.contains(list)) ctx.notify(error, true); }
      });
      item.setAttribute('role', 'menuitem');
      item.tabIndex = -1;
      return item;
    }
    const update = patch => () => ctx.meta(s.id, patch);
    const entries = [
      action('Search here', () => {
        clearSearch();
        scoped = s;
        scope.value = 'session';
        advanced.open = true;
        render();
        input.focus();
      }),
      action('Rename', () => edit(s, 'title', hash)),
      action('Move to folder', () => edit(s, 'folder', hash)),
      action(s.pinned ? 'Unpin' : 'Pin', update({ pinned: !s.pinned })),
      action(s.unread ? 'Mark read' : 'Mark unread', update({ unread: !s.unread })),
      s.snooze > now() ? action('Unsnooze', update({ snooze: null }))
        : action('Snooze', () => edit(s, 'snooze', hash)),
      action(s.closed ? 'Reopen' : 'Close conversation', update({ closed: !s.closed })),
      action('Copy link', async () => {
        await navigator.clipboard.writeText(link.href);
        if (root.contains(list)) ctx.notify('Conversation link copied.');
      }, 'Could not copy the link.'),
    ];
    menu.setAttribute('aria-label', `Actions for ${title(s)}`);
    menu.replaceChildren(...entries);
    menu.onkeydown = event => {
      const {key} = event;
      if (key === 'Tab') return close();
      if (!['Escape', 'ArrowUp', 'ArrowDown', 'Home', 'End'].includes(key)) return;
      event.preventDefault();
      event.stopPropagation();
      if (key === 'Escape') return close();
      const next = entries.indexOf(event.target) + (key === 'ArrowUp' ? -1 : 1);
      entries.at(key === 'Home' ? 0 : key === 'End' ? -1 : next % entries.length).focus();
    };
    menu.showPopover();
    const x = point?.clientX ?? rect.left;
    const y = point?.clientY ?? rect.bottom;
    menu.style.left = `${Math.max(4, Math.min(x, innerWidth - menu.offsetWidth - 4))}px`;
    menu.style.top = `${Math.max(4, Math.min(y, innerHeight - menu.offsetHeight - 4))}px`;
    entries[0].focus({preventScroll:true});
  }

  function bindActions(item, link, s) {
    link.setAttribute('aria-haspopup', 'menu');
    link.setAttribute('aria-keyshortcuts', 'Shift+F10 ContextMenu F2');
    let origin, timer, held = false;
    function cancelPress() {
      clearTimeout(timer);
      origin = null;
    }
    function hold() {
      if (item.isConnected && origin) {
        held = true;
        openMenu(s, link, origin);
      }
      cancelPress();
    }
    item.onpointerdown = event => {
      cancelPress();
      held = false;
      if (event.pointerType !== 'touch' || event.target.closest('button')) return;
      origin = event;
      timer = setTimeout(hold, 500);
    };
    item.onpointermove = event => {
      if (origin && Math.hypot(event.clientX - origin.clientX, event.clientY - origin.clientY) > 10) cancelPress();
    };
    item.onpointerup = item.onpointercancel = item.onpointerleave = cancelPress;
    // Cancel the compatibility click before it light-dismisses the popover.
    item.addEventListener('touchend', event => {
      if (!window.bridgeHost && held && event.cancelable) event.preventDefault();
    }, {passive:false});
    // Some touch browsers also synthesize contextmenu and click on release.
    item.addEventListener('click', event => {
      if (!held) return;
      held = false;
      event.preventDefault();
      event.stopPropagation();
    }, true);
    item.oncontextmenu = event => {
      event.preventDefault();
      if (origin) hold();
      else if (!held) openMenu(s, link, event.clientX || event.clientY ? event : null);
    };
    item.onkeydown = event => {
      held = false;
      if (event.key === 'ContextMenu' || (event.shiftKey && event.key === 'F10')) {
        event.preventDefault();
        openMenu(s, link);
      } else if (event.key === 'F2') {
        event.preventDefault();
        edit(s, 'title', link.hash);
      }
    };
  }

  function row(s, hit, activity) {
    const source = s.source?.toLowerCase();
    const platform = ['discord', 'telegram', 'cli', 'gui', 'web'].includes(source) ? source : 'chat';
    const icon = indicator(platform, '', source === 'discord' ? 'Discord' : s.source || 'Chat', 'nav-platform');
    const text = element('span', 'nav-text', element('bdi', '', title(s)));
    const link = element('a', 'nav-link', icon, text);
    link.title = title(s);
    link.href = workspaceLink(ctx.api.origin, s.id, hit?.id);
    link.onclick = event => {
      if (!window.bridgeHost && (event.ctrlKey || event.metaKey || event.shiftKey)) return;
      event.preventDefault();
      open(s.id, hit?.id);
    };
    if (s.id === state.current?.id) link.setAttribute('aria-current', 'page');
    const item = element('div', 'nav-row', link);
    bindActions(item, link, s);
    const work = activity[s.id] ?? {};
    const needsInput = filters.requests[1](s, work);
    if (needsInput) {
      const kind = work.requests?.length === 1 && work.requests[0].kind;
      const label = kind === 'approval' ? 'Review approval' : kind === 'clarify' ? 'Answer question' : 'Review requests';
      const request = button(indicator('input', '', 'Needs input'), async () => {
        navigation++;
        try { await ctx.showRequests(s.id); }
        catch { if (root.contains(list)) ctx.notify('Could not open requests.', true); }
      }, 'nav-request');
      request.append(label);
      request.setAttribute('aria-label', `${label} in ${title(s)}`);
      item.append(request);
    }
    if (hit) {
      const snippet = element('span', 'nav-snippet', hit.text);
      const at = hit.text.toLowerCase().indexOf(input.value.trim().toLowerCase());
      if (at >= 0) {
        const end = at + input.value.trim().length;
        snippet.replaceChildren(hit.text.slice(0, at), element('mark', '', hit.text.slice(at, end)), hit.text.slice(end));
      }
      text.append(snippet);
      return item;
    }
    const stale = !activity[s.id] && state.activity.sessions?.[s.id];
    const status = details(s, work);
    if (status) text.append(element('small', '', status));
    const resources = element('span', 'nav-resources');
    const reply = replies.get(s.id);
    if (stale) resources.append(indicator('stale', '', 'Activity stale'));
    else if (reply && reply.first === s.firstUnreadId && reply.last === s.lastId && readyForReview(s, work))
      resources.append(indicator('ready', '', 'Ready for review'));
    else if (!needsInput && work.status === 'waiting') resources.append(indicator('input', '', 'Waiting'));
    else if (!needsInput && work.running && work.status !== 'queued') resources.append(indicator('working', '', 'Main agent working'));
    for (const kind of ['agents', 'processes']) {
      const count = activeCount(work[kind]);
      if (!count) continue;
      const label = kind === 'agents' ? (count === 1 ? 'subagent' : 'subagents')
        : (count === 1 ? 'process' : 'processes');
      resources.append(indicator(kind, count, `active ${label}`));
    }
    if (resources.childElementCount) link.append(resources);
    if (s.unread > 0) {
      const count = s.unread === true ? 1 : s.unread;
      const badge = button(indicator('unread', count, 'unread'), () => open(s.id, null, s), 'nav-unread');
      badge.title = 'Jump to first unread';
      badge.setAttribute('aria-label', `${count} unread in ${title(s)}. Jump to first unread`.trim());
      link.after(badge);
    }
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
    const status = tab ?? 'all';
    for (const btn of tabs.children) btn.setAttribute('aria-pressed', btn.textContent.toLowerCase() === status);
    clearTimeout(wakeTimer);
    const time = now();
    const fresh = state.online && expires > time && !state.activity.stale;
    const next = state.sessions.reduce((n, s) => s.snooze > time ? Math.min(n, s.snooze) : n,
      fresh ? expires : Infinity);
    if (Number.isFinite(next)) wakeTimer = setTimeout(render, Math.min(2e9, (next - time) * 1000));
    const view = { tab: status, filter: filter.value, folder: folder.value };
    const target = scoped ?? state.current;
    const option = scope.querySelector('[value=session]');
    option.disabled = !target;
    option.textContent = target ? `In: ${title(target)}` : 'This conversation';
    if (!target && scope.value === 'session') scope.value = 'all';
    const activity = fresh ? Object.fromEntries(Object.entries(state.activity.sessions ?? {})
      .filter(([, work]) => work && !work.stale)) : {};
    const rows = results ? (results.hits ?? []).filter(({ session }) => matchesView(session, activity, view, time))
      : conversations(state.sessions, activity, view, time);
    const chatCount = new Set(rows.map(item => results ? item.session.id : item.id)).size;
    totals.replaceChildren(...workspaceTotals(state.sessions, state.activity.sessions ?? {}, fresh, chatCount));
    const unknownArchive = ['open', 'closed', 'discord archived'].includes(status) &&
      (results ? results.hits ?? [] : state.sessions).some(item => {
        const s = results ? item.session : item;
        if (status !== 'discord archived' && s.closed) return false;
        if (status === 'open' && s.snooze > time) return false;
        return archiveUnknown(s) &&
          matchesView(s, activity, {...view, tab:'all'}, time);
      });
    const fragment = document.createDocumentFragment();
    let group;
    for (const item of rows.slice(0, limit)) {
      const { session, hit } = results ? item : { session: item };
      const heading = results ? (hit ? 'Messages' : 'Chats') : (session.pinned ? 'Pinned' : '');
      if (heading && heading !== group) fragment.append(element('h3', '', heading));
      group = heading;
      fragment.append(row(session, hit, activity));
    }
    if (!rows.length || unknownArchive) {
      const label = chatLabels[status];
      const empty = results ? `No results in ${label}` : `No ${label}`;
      const filtered = view.folder || view.filter ? ' match these filters. Clear to reset.' : '.';
      const message = element('p', '', results?.status ?? (unknownArchive
        ? 'Discord archive status unavailable for some threads.' : empty + filtered));
      message.setAttribute('role', 'status');
      fragment.prepend(message);
    }
    if (rows.length > limit) fragment.append(button('Show more', () => { limit += 60; render(); }));
    const active = document.activeElement;
    const key = active?.closest('.nav-row')?.querySelector('a')?.hash;
    list.replaceChildren(fragment);
    if (key && active.className) {
      const link = findLink(key);
      const control = link?.parentElement.getElementsByClassName(active.className)[0];
      (control ?? link ?? input).focus({ preventScroll: true });
    }
  }

  render();
  const unsubscribe = ctx.subscribe((_, reason) => {
    if (reason === 'open' || reason === 'new') navigation++;
    if (reason === 'activity') snapshot();
    // A search is itself a fresh session read. Only a later list update
    // should supersede its statuses, never the pre-search Open snapshot.
    if (reason === 'sessions' && results?.hits) {
      const latest = new Map(state.sessions.map(s => [s.id, s]));
      for (const item of results.hits) item.session = latest.get(item.session.id) ?? item.session;
    }
    if (!state.online) expires = 0;
    if (['sessions', 'activity', 'connection', 'open', 'new'].includes(reason)) render();
  });
  return () => {
    unsubscribe();
    cancelSearch();
    navigation++;
    clearTimeout(wakeTimer);
    root.replaceChildren();
  };
}
