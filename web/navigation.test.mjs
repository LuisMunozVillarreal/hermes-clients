import assert from 'node:assert/strict';
import { test } from 'node:test';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { conversations, firstUnread } from './navigation.js';

const sessions = [
  { id: 'latest', updated: 12, unread: 2, folder: 'Travel' },
  { id: 'closed', closed: true, updated: 9, pinned: true, unread: 3 },
  { id: 'pinned', updated: 2, pinned: true, folder: 'Travel' },
  { id: 'asleep', updated: 10, snooze: 120, folder: 'Travel' },
  { id: 'awake', updated: 8, snooze: 100 },
];

function ids(view, activity = {}) {
  return conversations(sessions, activity, view, 100).map(s => s.id);
}

test('open shows pins first, then recent, including elapsed snoozes', () => {
  assert.deepEqual(ids({}), ['closed', 'pinned', 'latest', 'asleep', 'awake']);
  assert.deepEqual(ids({ tab: 'open' }), ['pinned', 'latest', 'awake']);
  assert.deepEqual(ids({ tab: 'open', folder: 'Travel' }), ['pinned', 'latest']);
  assert.deepEqual(ids({ tab: 'closed' }), ['closed']);
  assert.deepEqual(ids({ tab: 'snoozed' }), ['asleep']);
  assert.deepEqual(ids({ tab: 'all', filter: 'unread' }), ['closed', 'latest']);
  assert.deepEqual(ids({ tab: 'all', filter: 'pinned' }), ['closed', 'pinned']);
  assert.equal(sessions[0].id, 'latest');
});
test('Discord archive state is independent of local closing', () => {
  const rows = [{id:'old', discordArchived:true}, {id:'closed', closed:true},
    {id:'active', threadId:'123', discordArchived:false}, {id:'unknown', threadId:'124'}];
  assert.deepEqual(conversations(rows, {}, {tab:'closed'}, 100), [rows[0], rows[1]]);
  assert.deepEqual(conversations(rows, {}, {tab:'discord archived'}, 100), [rows[0]]);
  assert.deepEqual(conversations(rows, {}, {tab:'open'}, 100), [rows[2]]);
  assert.deepEqual(conversations(rows, {}, {}, 100), rows);
});
test('activity filters use the session snapshot and combine with folder and tab', () => {
  const activity = {
    latest: { running: true, tool: 'fetch', requests: [{ kind: 'approval' }] },
    closed: { agents: [{ status: 'queued' }], processes: [{ status: 'running' }] },
    pinned: { requests: [{ kind: 'clarify' }], agents: [{ status: 'running' }] },
    asleep: { status: 'queued' },
    awake: { running: false, status: 'idle' },
  };
  for (const [filter, expected] of Object.entries({
    running: ['latest'], tools: ['latest'], approvals: ['latest'], questions: ['pinned'],
    requests: ['pinned', 'latest'], agents: ['closed', 'pinned'], processes: ['closed'],
    queued: ['closed', 'asleep'], idle: ['awake'], waiting: ['pinned', 'latest'],
    runningAgents: ['pinned'], queuedAgents: ['closed'],
  })) assert.deepEqual(ids({ tab: 'all', filter }, activity), expected, filter);
  assert.deepEqual(ids({ tab: 'open', folder: 'Travel', filter: 'agents' }, activity), ['pinned']);
});
test('first unread crosses history page boundaries without assuming sequential IDs', async () => {
  const calls = [];
  const api = { async get(path, params) {
    calls.push([path, params]);
    return params.before
      ? { messages: [{ id: 'read' }, { id: 'unread' }] }
      : { messages: [{ id: 'next' }, { id: 'last' }], before: 'older' };
  } };
  const session = { id: 'a', readId: 'read', lastId: 'last', unread: 3 };
  assert.equal(await firstUnread(api, session), 'unread');
  assert.deepEqual(calls, [
    ['/history', { session: 'a' }], ['/history', { session: 'a', before: 'older' }],
  ]);
  assert.equal(await firstUnread(api, { ...session, readId: 'unread', unread: 2 }), 'next');
  assert.equal(await firstUnread(api, { ...session, readId: 'last', unread: 1 }), 'last');
  assert.equal(await firstUnread(api, { ...session, readId: null }), 'unread');
});
// Isolated, offline page with the real sidebar, CSS and browser event loop.
test('navigate, organise and search at sidebar width', t => {
  const dir = mkdtempSync(join(tmpdir(), 'clients-nav-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const read = name => readFileSync(new URL(name, import.meta.url));
  const client = 'data:text/javascript;base64,' + read('./client.js').toString('base64');
  const alerts = 'data:text/javascript;base64,' + read('./alerts.js').toString('base64');
  const nav = read('./navigation.js').toString().replace('./client.js', client).replace('./alerts.js', alerts);
  const page = join(dir, 'test.html');
  writeFileSync(page, `<!doctype html><style>
    .bar h1 {font-size:1rem;margin:0}
    #navigation {width:300px;height:540px} ${read('./navigation.css')}
  </style><aside id="rail"><div class="bar"><h1>Chats</h1></div><nav id="navigation"></nav></aside><script type="module">
    import * as nav from 'data:text/javascript;base64,${Buffer.from(nav).toString('base64')}';
    try { await (${exercise})(nav, ${JSON.stringify(sessions)}); document.body.textContent = 'passed'; }
    catch (error) { document.body.textContent = 'Failed: ' + error.message; }
  </script>`);
  const html = execFileSync(process.env.CHROME_BIN || 'google-chrome', [
    '--headless', '--disable-background-networking', `--user-data-dir=${join(dir, 'profile')}`,
    '--dump-dom', '--virtual-time-budget=5000', pathToFileURL(page).href,
  ], { encoding: 'utf8', timeout: 20000, stdio: ['ignore', 'pipe', 'pipe'] });
  assert.equal(html.match(/<body>([^<]*)/)?.[1], 'passed');
});

async function exercise(nav, sessions) {
  const root = document.querySelector('nav');
  const state = { online:true, sessions, current: sessions[0], activity: { sessions: {} } };
  state.current.title = '<img src=no>';
  let listener, opened, requested;
  const check = (ok, label) => { if (!ok) throw Error(label); };
  const find = selector => root.querySelector(selector);
  const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
  const click = label => {
    const button = [...root.querySelectorAll('button,a')].find(el =>
      el.getAttribute('aria-label') === label || el.title === label || el.textContent.trim() === label);
    check(button, 'missing: ' + label);
    button.click();
  };
  const ctx = {
    state, api: {origin:'https://clients.invalid'}, subscribe(fn) { listener = fn; return () => listener = null; },
    async open(...args) { opened = args; },
    async showRequests(id) { requested = id; },
    async meta(id, patch) {
      Object.assign(sessions.find(s => s.id === id), patch);
      listener(state, 'sessions');
    },
    notify() {},
  };
  const cleanup = nav.mountNavigation(root, ctx);
  check(!find('img') && find('[aria-current]')?.textContent.includes(state.current.title), 'safe title');
  check(root.scrollWidth === root.clientWidth, 'sidebar overflow');
  const panel = find('details');
  check(root.getAttribute('aria-label') === 'Chats' && !panel.open && panel.contains(find('.nav-tabs')) &&
    find('.nav-clear').offsetWidth > 0 && !root.innerText.includes('Recent'), 'simple Chats list');
  const totals = (...expected) => {
    const badges = [...root.querySelectorAll('.nav-totals .nav-indicator')];
    check(badges.length === 5 && badges.every((badge, i) => badge.textContent === String(expected[i]) &&
      badge.querySelector('svg') && badge.getAttribute('aria-label') === badge.title), 'workspace totals: ' + expected);
  };
  totals(5, 5, '?', '?', '?');
  check(find('.nav-totals').nextElementSibling === find('.nav-search'), 'counts above search');
  check(parseFloat(getComputedStyle(document.querySelector('#rail h1')).fontSize) >= 24 &&
    find('.nav-totals').offsetHeight <= 32, 'large Chats title and compact counters');
  const live = {running:true, status:'working', agents:[{status:'running'}, {status:'queued'}],
    processes:[{status:'running'}, {status:'exited'}, {status:'starting'}]};
  state.sessions = [...sessions, sessions[1]];
  state.activity.sessions = {latest:live, closed:live, unlisted:live};
  listener(state, 'activity');
  totals(5, 5, 2, 2, 4);
  click('Open');
  totals(4, 5, 2, 2, 4);
  click('All');
  state.sessions = sessions.map(s => ({...s, unread:0}));
  listener(state, 'sessions');
  totals(5, 0, 2, 2, 4);
  check(find('.nav-totals [aria-label="0 unread messages"]'), 'zero is labelled');
  state.sessions = sessions;
  state.activity.sessions = {latest:{...live, processes:null}};
  listener(state, 'activity');
  totals(5, 5, 1, 1, '?');
  state.activity.sessions.latest.stale = true;
  listener(state, 'activity');
  totals(5, 5, '?', '?', '?');
  state.activity.sessions = {};
  listener(state, 'activity');
  totals(5, 5, 0, 0, 0);
  panel.open = true;
  check(find('.nav-tabs [aria-pressed=true]').textContent === 'All', 'All by default');
  Object.assign(state.current, {source:'discord', discordArchived:true});
  click('Discord archived');
  totals(1, 5, 0, 0, 0);
  check(root.querySelectorAll('.nav-link').length === 1 && find('.nav-link').innerText.includes('Discord archived') &&
    find('.nav-platform[aria-label=Discord] svg'), 'Discord archive label and icon');
  state.current.threadId = '101';
  delete state.current.discordArchived;
  listener(state, 'sessions');
  check(!find('.nav-link') && root.innerText.includes('Discord archive status unavailable') &&
    !root.innerText.includes('No Discord archived'), 'unknown is not an empty archive');
  state.current.discordArchived = false;
  listener(state, 'sessions');
  check(root.innerText.includes('No Discord archived chats'), 'known empty archive');
  click('Snoozed');
  check(root.innerText.includes('No snoozed chats'), 'snoozed empty state');
  click('Closed');
  click('closed');
  check(opened[0] === 'closed', 'open closed conversation');
  state.sessions = sessions.filter(s => !s.closed);
  listener(state, 'sessions');
  check(!find('.nav-link') && root.innerText.includes('No closed chats'), 'closed list emptied on refresh');
  state.sessions = [...state.sessions, { id: 'replacement', closed: true }];
  listener(state, 'sessions');
  check(root.querySelectorAll('.nav-link').length === 1 && find('.nav-link').title === 'replacement',
    'Closed stays selected when the session list changes');
  state.sessions = sessions;
  listener(state, 'sessions');
  click('Open');
  click('pinned');
  check(opened[0] === 'pinned', 'open conversation');
  check(root.querySelectorAll('.nav-unread').length === 1, 'one unread conversation');
  const pinned = find('a[title=pinned]');
  for (const modifier of ['ctrlKey', 'metaKey', 'shiftKey']) {
    opened = null;
    let intercepted;
    // Observe the handler before stopping the browser's own navigation in this fixture.
    root.addEventListener('click', event => {
      intercepted = event.defaultPrevented;
      event.preventDefault();
    }, {once:true});
    pinned.dispatchEvent(new MouseEvent('click', {bubbles:true, cancelable:true, [modifier]:true}));
    check(intercepted === false && !opened, `browser handles ${modifier} on chat links`);
  }
  const field = label => find('[aria-label="' + label + '"]');
  const key = (el, key, shiftKey = false) => el.dispatchEvent(new KeyboardEvent('keydown',
    {key, shiftKey, bubbles:true, cancelable:true}));
  const context = el => el.dispatchEvent(new MouseEvent('contextmenu',
    {bubbles:true, cancelable:true, clientX:35, clientY:45}));
  const chatLink = () => find('a[href$=pinned]');
  check(!find('.nav-more, [aria-label^="Options for"]') && !root.innerText.includes('•••'), 'no options triggers');
  pinned.focus();
  check(!context(pinned), 'replace native menu');
  const menu = find('[role=menu]:popover-open');
  check(menu && !find('dialog[open]') && menu.contains(document.activeElement) &&
    menu.getBoundingClientRect().left === 35 && menu.getBoundingClientRect().top === 45,
    'anchored context menu, not a modal');
  const items = menu.querySelectorAll('[role=menuitem]');
  key(document.activeElement, 'ArrowDown');
  check(document.activeElement === items[1], 'menu arrow navigation');
  key(document.activeElement, 'End');
  check(document.activeElement === items[items.length - 1], 'end of menu');
  key(document.activeElement, 'Escape');
  check(!find(':popover-open') && document.activeElement === pinned, 'Escape restores the chat link');
  const touch = (type, x = 40) => pinned.dispatchEvent(new PointerEvent(type,
    {pointerId:1, pointerType:'touch', bubbles:true, clientX:x, clientY:52}));
  touch('pointerdown');
  touch('pointermove', 65);
  await wait(600);
  check(!find(':popover-open'), 'scroll cancels long press');
  touch('pointerup');
  opened = null;
  touch('pointerdown');
  await wait(600);
  touch('pointerup');
  // Chrome light-dismisses the popover before the synthetic click reaches the link.
  const release = () => pinned.dispatchEvent(new TouchEvent('touchend', {bubbles:true, cancelable:true}));
  check(!release(), 'suppress the click that dismisses the menu on release');
  pinned.click();
  check(!opened && find('[role=menu]:popover-open'), 'long press opens menu without navigating');
  key(document.activeElement, 'Escape');
  touch('pointerdown');
  touch('pointerup');
  check(release(), 'allow a regular tap');
  pinned.click();
  check(opened?.[0] === 'pinned', 'a subsequent tap opens the chat');
  key(pinned, 'F10', true);
  check(find('[role=menu]:popover-open'), 'keyboard menu');
  click('Rename');
  check(find('dialog:modal') && !find(':popover-open') && !field('Folder name') &&
    document.activeElement === field('Title'), 'dedicated rename modal');
  field('Title').value = '  Itinerary  ';
  listener(state, 'activity');
  click('Save');
  await Promise.resolve();
  check(sessions[2].title === 'Itinerary' && sessions[2].folder === 'Travel', 'rename only');
  const action = async label => {
    key(chatLink(), 'ContextMenu');
    click(label);
    await Promise.resolve();
  };
  await action('Move to folder');
  check(find('dialog:modal') && !field('Title') && field('Folder name').list.options.length, 'folder chooser');
  field('Folder name').value = 'School';
  click('Save');
  await Promise.resolve();
  check(sessions[2].folder === 'School', 'create folder and move');
  await action('Unpin');
  await action('Mark unread');
  check(sessions[2].unread === true && !sessions[2].pinned, 'pin and read state');
  await action('Snooze');
  check(find('dialog:modal') && field('Snooze for') && !field('Title'), 'snooze duration modal');
  find('dialog form').requestSubmit();
  await Promise.resolve();
  check(sessions[2].snooze > Date.now() / 1000, 'snooze');
  click('Snoozed');
  await action('Unsnooze');
  click('Open');
  await action('Close conversation');
  check(sessions[2].closed && !chatLink(), 'close conversation');
  click('Closed');
  await action('Reopen');
  check(!sessions[2].closed, 'reopen');
  const calls = [];
  ctx.api = { origin: 'https://clients.invalid', get(path, params) {
    return new Promise(resolve => calls.push({ path, params, resolve }));
  } };
  click('Clear search');
  panel.open = false;
  const input = find('input[type=search]');
  check(input.placeholder === 'Search for titles or text' && !find('.nav-search button[type=submit]') &&
    !find('.nav-search button:not([type])'), 'plain search box without submit button');
  const advanced = field('Search scope').closest('details');
  check(advanced && !advanced.open && advanced.querySelector('summary').textContent === 'Advanced search' &&
    advanced.contains(field('Filter conversations')) && advanced.contains(field('Folder')), 'collapsed options');
  await action('Search here');
  check(advanced.open && field('Search scope').value === 'session', 'show selected scope');
  const type = text => {
    input.value = text;
    input.dispatchEvent(new Event('input'));
  };
  const search = text => {
    type(text);
    input.form.requestSubmit();
    return calls.at(-1);
  };
  type('fir');
  const clear = field('Clear search');
  const box = input.getBoundingClientRect();
  const cross = clear.getBoundingClientRect();
  check(clear.textContent === '×' && cross.width >= 40 && cross.height >= 40 &&
    cross.right <= box.right && box.right - cross.right < 5 && cross.top >= box.top &&
    cross.bottom <= box.bottom && parseFloat(getComputedStyle(input).paddingRight) >= cross.width,
    'clear X inside right edge with room for search text');
  await wait(140);
  type(' first ');
  await wait(140);
  check(!calls.length, 'debounce restarts on input');
  await wait(300);
  check(calls.length === 1 && document.activeElement === input, 'automatic search retains focus');
  const first = calls[0];
  check(first.path === '/sessions' && first.params.session === 'pinned' &&
    first.params.scope === 'message' && first.params.query === 'first', 'scoped request');
  click('Clear search');
  const second = search('second');
  check(second.params.scope === 'all' && !second.params.session, 'global request');
  second.resolve({ sessions: [{ id: 'old', title: 'Archives', closed: true }],
    matches: [{ session: 'old', id: 'm & #4', text: '<img> second' }] });
  await Promise.resolve();
  first.resolve({ sessions: [], matches: [] });
  await Promise.resolve();
  listener(state, 'activity');
  check(root.innerText.includes('Archives') && !find('img'), 'safe results and stale query');
  click('Open');
  check(!find('.nav-link'), 'exclude archived messages and titles in open search');
  click('Closed');
  check(find('.nav-snippet') && root.querySelectorAll('.nav-link').length === 2, 'closed search shows both hits');
  check(find('.nav-totals [aria-label="1 chat"]'), 'one chat for title and message');
  const hit = [...root.querySelectorAll('a')].find(a => a.textContent.includes('<img> second'));
  check(hit && new URLSearchParams(hit.hash.slice(1)).get('message') === 'm & #4', 'message link');
  check(hit.origin === ctx.api.origin && hit.pathname === '/api/plugins/hermes-clients/ui/workspace.html' &&
    !hit.search && new URLSearchParams(hit.hash.slice(1)).get('session') === 'old', 'shareable workspace link');
  hit.click();
  check(opened[0] === 'old' && opened[1] === 'm & #4', 'target message');
  const change = (label, value) => {
    const control = field(label);
    check(control.offsetWidth, 'visible ' + label);
    control.value = value;
    control.dispatchEvent(new Event('change'));
  };
  change('Folder', 'Travel');
  check(root.innerText.includes('No results'), 'folder excludes both message and title');
  check(find('.nav-totals [aria-label="0 chats"]'), 'count after folder filter');
  change('Folder', '');
  change('Filter conversations', 'unread');
  check(!find('.nav-link'), 'filter search results by activity');
  change('Filter conversations', '');
  check(find('.nav-snippet') && calls.length === 2, 'restore results without refetch');
  change('Search scope', 'title');
  await wait(400);
  const third = calls.at(-1);
  check(third.params.scope === 'title', 'title request');
  third.resolve({ sessions: [], matches: [] });
  await Promise.resolve();
  check(root.innerText.includes('No results'), 'empty state');
  field('Clear search').focus();
  click('Clear search');
  check(document.activeElement === input, 'clear restores focus');
  click('Open');
  const statusSearch = search('status');
  statusSearch.resolve({sessions:[{...state.current, closed:true}, {id:'awake', snooze:Date.now()/1000 + 60},
    {id:'asleep', threadId:'102', discordArchived:true}, {id:'unknown', threadId:'104'}],
    matches:[{session:'asleep', id:'match', text:'status'}]});
  await Promise.resolve();
  check(!find('.nav-link') && root.innerText.includes('Discord archive status unavailable'),
    'Open does not claim unverified threads');
  click('Closed');
  check(find('a[href$=latest]') && find('.nav-snippet') && root.querySelectorAll('a').length === 3 &&
    find('.nav-totals [aria-label="2 chats"]') && root.innerText.includes('Discord archive status unavailable'),
    'Closed includes local and Discord closures from search, with unknown status disclosed');
  click('Snoozed');
  check(find('a[href$=awake]') && root.querySelectorAll('a').length === 1, 'snoozed search ignores Open');
  click('Discord archived');
  check(find('.nav-snippet') && root.querySelectorAll('a').length === 2 &&
    root.innerText.includes('Discord archive status unavailable'), 'partial archived search includes verified hits');
  click('Clear search');
  const pending = search('early');
  type('later');
  pending.resolve({ sessions: [{id: 'stale'}], matches: [] });
  await Promise.resolve();
  check(!find('.nav-link'), 'discard response during debounce');
  input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }));
  await wait(400);
  check(!input.value && calls.at(-1) === pending && find('.nav-link'), 'Escape cancels pending search');
  input.value = 'a';
  input.dispatchEvent(new InputEvent('input', { isComposing: true, data: 'a' }));
  await wait(400);
  check(calls.at(-1) === pending, 'ignore composition');
  input.dispatchEvent(new CompositionEvent('compositionend'));
  await wait(400);
  check(calls.at(-1).params.query === 'a', 'search committed composition');
  type('');
  sessions[2].title = 'International trip '.repeat(12);
  listener(state, 'sessions');
  chatLink().focus();
  listener(state, 'activity');
  check(document.activeElement === chatLink(), 'retain focus');
  state.activity.sessions.latest = { running: true, status: 'working',
    agents: [{status:'running'}, {status:'queued'}, {status:'completed'}],
    processes: [{status:'working'}, {status:'starting'}, {status:'exited'}] };
  listener(state, 'activity');
  const active = find('[aria-current]').closest('.nav-row');
  check(active.querySelector('[aria-label="Main agent working"] svg'), 'working icon');
  check(active.querySelector('.nav-resources').getBoundingClientRect().right <=
    active.querySelector('.nav-unread').getBoundingClientRect().left &&
    active.querySelector('.nav-resources').getBoundingClientRect().left >=
    active.querySelector('bdi').getBoundingClientRect().right, 'statuses to the right of title');
  check(active.querySelector('.nav-unread').textContent === '2' &&
    active.querySelector('[aria-label="1 active subagent"]')?.textContent === '1' &&
    active.querySelector('[aria-label="2 active processes"]')?.textContent === '2' &&
    new Set([...active.querySelectorAll('.nav-indicator svg path')].map(path => path.getAttribute('d'))).size === 4,
    'distinct icons and positive counts only');
  for (const width of [256, 300, 400]) {
    root.style.width = width + 'px';
    check(root.scrollWidth === root.clientWidth, 'controls overflow');
    const title = active.querySelector('bdi');
    check(title.clientWidth >= 6 * parseFloat(getComputedStyle(title).fontSize) &&
      title.clientHeight > 0 && title.scrollHeight <= title.clientHeight,
      'short title squeezed by activity badges at ' + width + ': ' + title.clientWidth);
    check([...root.querySelectorAll('a, button')].filter(n => n.offsetWidth).every(n =>
      n.offsetHeight >= 40 && n.getBoundingClientRect().right <= root.getBoundingClientRect().right),
      'touch targets at width ' + width);
  }
  state.activity.sessions.latest = {running:true, status:'waiting', requests:[{kind:'approval'}],
    agents:[{status:'completed'}], processes:[{status:'exited'}]};
  listener(state, 'activity');
  check(!field('Main agent working') && field('Needs input') &&
    find('[aria-current]').closest('.nav-row').querySelectorAll('.nav-indicator svg').length === 2,
    'waiting is not typing, finished work has no badges');
  const request = find('.nav-request');
  check(request?.offsetWidth && request.textContent.includes('Review approval') &&
    getComputedStyle(request.closest('.nav-row')).boxShadow !== 'none', 'distinct approval action');
  request.focus();
  request.click();
  check(requested === 'latest', 'route approval to its chat');
  state.activity.sessions = {closed:{requests:[{kind:'clarify'}]}, pinned:{status:'waiting', requests:null}};
  listener(state, 'activity');
  check(document.activeElement === find('a[aria-current]'), 'resolved request restores focus to its chat');
  change('Filter conversations', 'requests');
  check(root.querySelectorAll('.nav-row').length === 2 && find('a[title=closed]') && find('a[href$=pinned]'),
    'needs input includes unattached waiting and closed chats');
  click('Answer question');
  check(requested === 'closed', 'route a question in another chat');
  state.activity.stale = true;
  listener(state, 'activity');
  check(!find('.nav-request') && !find('.nav-link'), 'stale requests are not actionable');
  change('Filter conversations', '');
  const idle = {running:false, status:'idle', agents:[], processes:[], requests:[]};
  const refresh = work => {
    state.activity = {sessions:{latest:work}};
    listener(state, 'activity');
  };
  refresh(idle);
  check(!field('Ready for review'), 'manual unread is not an incoming reply');
  state.current.firstUnreadId = 'incoming';
  listener(state, 'sessions');
  check(!field('Ready for review'), 'reply newer than snapshot');
  refresh(idle);
  check(field('Ready for review') && find('.nav-unread'), 'fresh idle reply is ready');
  for (const incomplete of [undefined, {}, {...idle, agents:null}, {...idle, processes:null},
    {...idle, requests:null}, {...idle, agents:[{status:'queued'}]}, {...idle, processes:[{status:'running'}]},
    {...idle, tool:'fetch'}, {...idle, status:'waiting'}, {...idle, stale:true}]) {
    refresh(incomplete);
    check(!field('Ready for review'), 'missing or busy work is not ready');
  }
  refresh(idle);
  state.online = false;
  listener(state, 'connection');
  check(!field('Ready for review') && field('Activity stale'), 'offline status');
  state.online = true;
  listener(state, 'connection');
  check(!field('Ready for review'), 'reconnect needs fresh activity');
  refresh({...idle, running:true, status:'working'});
  const originalNow = Date.now;
  Date.now = () => originalNow() + 60000;
  listener(state, 'sessions');
  check(field('Activity stale') && !field('Main agent working'), 'expired work is not live');
  totals(5, 6, '?', '?', '?');
  Date.now = originalNow;
  delete state.current.firstUnreadId;
  refresh(idle);
  let copied;
  Object.defineProperty(navigator, 'clipboard', { value: { async writeText(text) { copied = text; } } });
  await action('Copy link');
  await Promise.resolve();
  check(copied === 'https://clients.invalid/api/plugins/hermes-clients/ui/workspace.html#session=pinned', 'session deep link');
  find('[aria-current]').closest('.nav-row').querySelector('.nav-unread').click();
  const history = calls.at(-1);
  check(history.path === '/history' && history.params.session === 'latest', 'first unread lookup');
  history.resolve({ messages: [{id: 'a'}, {id: 'b'}, {id: 'c'}] });
  await Promise.resolve();
  await Promise.resolve();
  check(opened[0] === 'latest' && opened[1] === 'b', 'first unread target');
  const beforeJump = calls.length;
  state.current.firstUnreadId = 'plugin marker';
  listener(state, 'sessions');
  find('[aria-current]').closest('.nav-row').querySelector('.nav-unread').click();
  await Promise.resolve();
  check(calls.length === beforeJump && opened[0] === 'latest' && opened[1] === 'plugin marker',
    'envelope opens supplied first unread without fetching history');
  let finish;
  ctx.meta = () => new Promise(resolve => { finish = resolve; });
  await action('Rename');
  field('Title').value = 'In flight';
  click('Save');
  find('.nav-dialog [aria-label=Close]').click();
  key(find('[aria-current]'), 'F2');
  check(field('Title').value === state.current.title, 'F2 renames the focused chat');
  finish();
  await Promise.resolve();
  check(find('dialog[open]'), 'late save should not close another editor');
  find('.nav-dialog [aria-label=Close]').click();
  const original = state.current;
  const searchHit = search('headline');
  searchHit.resolve({sessions: [original], matches: []});
  await Promise.resolve();
  state.sessions[0] = { ...original, title: 'Revised' };
  listener(state, 'sessions');
  check(find('a[title=Revised]'), 'fresh metadata in server search results');
  key(find('a[title=Revised]'), 'F2');
  field('Title').value = '    ';
  click('Save');
  check(find('[role=alert]').textContent.includes('title'), 'reject blank titles');
  find('.nav-dialog [aria-label=Close]').click();
  click('Clear search');
  let notified;
  ctx.notify = message => notified = message;
  ctx.open = async () => { listener(state, 'open'); throw Error('private'); };
  click('Revised');
  await Promise.resolve();
  check(notified && !notified.includes('private'), 'report navigation failure safely');
  const count = calls.length;
  type('leaving');
  cleanup();
  await wait(400);
  check(calls.length === count, 'cancel on unmount');
  check(!listener && !root.childElementCount, 'cleanup');
}
test('new arrivals during lookup do not shift the first-unread jump', async () => {
  const api = { async get(_, params) {
    return params.before ? { messages: [{id: 'first'}, {id: 'old'}] }
      : { messages: [{id: 'new'}], before: 'prev' };
  } };
  assert.equal(await firstUnread(api, {id: 's', lastId: 'old', unread: 2}), 'first');
  assert.equal(await firstUnread(api, {id: 's', unread: 1}), 'new');
});
