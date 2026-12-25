import { ConversationApi } from './api.js';

const byId = id => document.getElementById(id);
const workspace = byId('workspace');
const filter = byId('filter');
const list = byId('sessions');
const messages = byId('messages');
const message = byId('message');
const server = byId('server');
const token = byId('token');
const narrow = matchMedia('(max-width: 44rem)');

// Each connection owns its drafts. Never apply a late result to another connection.
let api = null;
let threads = [];
let selected = null;
let fresh = null;
let refreshing = false;
let loading = false;
let readVersion = 0;
let quickEntry = false;

function element(tag, text) {
  const node = document.createElement(tag);
  node.textContent = text;
  return node;
}

function connecting(busy) {
  server.disabled = token.disabled = byId('connect').disabled = busy;
  byId('connect').textContent = busy ? 'Connecting…' : 'Connect';
  byId('cancel').hidden = !busy;
}

function disconnect() {
  api = selected = fresh = null;
  threads = [];
  readVersion++;
  refreshing = loading = quickEntry = false;
  filter.value = message.value = token.value = '';
  list.replaceChildren();
  messages.replaceChildren();
  for (const id of ['host', 'thread-title', 'list-error', 'list-status', 'message-error', 'message-status', 'connection-error']) {
    byId(id).textContent = '';
  }
  workspace.hidden = true;
  workspace.classList.remove('reading');
  byId('welcome').hidden = false;
  connecting(false);
  token.focus();
}

byId('disconnect').addEventListener('click', disconnect);
byId('cancel').addEventListener('click', disconnect);
window.addEventListener('pagehide', disconnect);

byId('connection').addEventListener('submit', async event => {
  event.preventDefault();
  if (api) return;
  byId('connection-error').textContent = '';
  try {
    api = new ConversationApi(server.value, token.value);
  } catch (error) {
    byId('connection-error').textContent = error.message;
    return;
  }
  const client = api;
  connecting(true);
  try {
    const sessions = await client.sessions();
    if (client !== api) return;
    token.value = '';
    threads = sessions;
    byId('host').textContent = new URL(server.value).host;
    byId('welcome').hidden = true;
    workspace.hidden = false;
    connecting(false);
    if (quickEntry || !threads.length) newDraft();
    else if (narrow.matches) {
      select(null);
      byId('new-chat').focus();
    } else select(threads[0]);
    quickEntry = false;
  } catch (error) {
    if (client !== api) return;
    api = null;
    connecting(false);
    byId('connection-error').textContent = `${error.message} Check the direct API address and key.`;
    token.focus();
  }
});

function renderList() {
  const query = filter.value.trim().toLocaleLowerCase();
  const items = document.createDocumentFragment();
  const focused = list.contains(document.activeElement);
  for (const thread of threads) {
    if (!thread.title.toLocaleLowerCase().includes(query)) continue;
    const li = document.createElement('li');
    const button = document.createElement('button');
    button.append(element('bdi', thread.title));
    button.title = thread.title;
    if (thread === selected) button.setAttribute('aria-current', 'true');
    if (!thread.writable) button.append(element('small', 'Read-only'));
    else if (thread.sending) button.append(element('small', 'Sending…'));
    else if (thread.draft) button.append(element('small', 'Draft'));
    button.addEventListener('click', () => select(thread));
    li.append(button);
    items.append(li);
  }
  list.replaceChildren(items);
  if (focused) (list.querySelector('[aria-current]') || filter).focus();
  byId('list-status').textContent = refreshing ? 'Refreshing…' : list.childElementCount ? ''
    : query ? 'No matching titles.' : 'No conversations yet.';
  byId('refresh-list').disabled = refreshing || !!fresh?.sending || threads.some(thread => thread.sending);
}

filter.addEventListener('input', renderList);
filter.addEventListener('keydown', event => {
  if (event.isComposing) return;
  if (event.key === 'ArrowDown') list.querySelector('button')?.focus();
  if (event.key === 'Enter' && !event.repeat) list.querySelector('button')?.click();
});
list.addEventListener('keydown', event => {
  const row = event.target.closest('li');
  if (!row) return;
  const target = {
    ArrowUp: row.previousElementSibling,
    ArrowDown: row.nextElementSibling,
    Home: list.firstElementChild,
    End: list.lastElementChild,
  }[event.key];
  if (target instanceof Element) {
    event.preventDefault();
    target.querySelector('button').focus();
  }
});

function newDraft() {
  fresh ??= { title: 'New conversation', writable: true, draft: '' };
  filter.value = '';
  select(fresh);
  message.focus();
}

byId('new-chat').addEventListener('click', newDraft);
window.addEventListener('bridge:compose', () => {
  if (workspace.hidden) {
    quickEntry = true;
    token.focus();
  } else newDraft();
});

function showList() {
  workspace.classList.remove('reading');
  (list.querySelector('[aria-current]') || filter).focus();
}
byId('back').addEventListener('click', showList);
window.addEventListener('keydown', event => {
  if (workspace.hidden || event.isComposing) return;
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') {
    event.preventDefault();
    workspace.classList.remove('reading');
    filter.focus();
    filter.select();
  } else if (event.key === 'Escape' && event.target !== filter) showList();
});

function renderComposer() {
  byId('composer').hidden = !selected;
  byId('refresh').hidden = !selected?.id;
  byId('refresh').disabled = loading || !!selected?.sending;
  message.disabled = !selected?.writable;
  message.readOnly = !!selected?.sending;
  message.placeholder = message.disabled ? 'Read-only conversation' : 'Message Hermes…';
  byId('send').disabled = message.disabled || message.readOnly || refreshing || loading || !message.value.trim();
  byId('keys').hidden = message.disabled;
  byId('message-status').textContent = loading ? 'Loading messages…' : selected?.sending ? 'Sending…'
    : selected && !selected.writable ? 'This conversation is read-only.' : '';
}

function emptyState(title, detail) {
  byId('empty').hidden = !title;
  byId('empty-title').textContent = title;
  byId('empty-detail').textContent = detail;
}

function select(thread) {
  selected = thread;
  readVersion++;
  loading = false;
  workspace.classList.toggle('reading', !!thread);
  byId('thread-title').textContent = thread?.title ?? 'Hermes Bridge';
  byId('message-error').textContent = thread?.error ?? '';
  message.value = thread?.draft ?? '';
  messages.replaceChildren();
  renderList();
  renderComposer();
  if (!thread) emptyState('Select a conversation', 'Choose a title or start a new conversation.');
  else if (!thread.id) emptyState('Start a conversation', 'Your first message creates a conversation on the server.');
  else {
    emptyState('', '');
    if (!thread.sending) loadMessages();
    if (narrow.matches) byId('thread-title').focus();
  }
}

byId('refresh-list').addEventListener('click', async () => {
  const client = api;
  refreshing = true;
  byId('list-error').textContent = '';
  renderList();
  renderComposer();
  try {
    const sessions = await client.sessions();
    if (client !== api) return;
    // Keep object identity for existing drafts and any transcript being read.
    const previous = new Map(threads.map(thread => [thread.id, thread]));
    threads = sessions.map(row => Object.assign(previous.get(row.id) ?? {}, row));
    if (selected?.id && !threads.includes(selected)) {
      selected.writable = false;
      threads.push(selected);
    }
    for (const thread of previous.values()) {
      if (thread.draft && !threads.includes(thread)) {
        thread.writable = false;
        threads.push(thread);
      }
    }
    if (selected) byId('thread-title').textContent = selected.title;
  } catch (error) {
    if (client === api) byId('list-error').textContent = error.message;
  } finally {
    if (client === api) {
      refreshing = false;
      renderList();
      renderComposer();
    }
  }
});

async function loadMessages({ sent = false, manual = false } = {}) {
  const version = ++readVersion;
  loading = true;
  byId('message-error').textContent = selected.error ?? '';
  renderComposer();
  try {
    const rows = await api.messages(selected.id);
    if (version !== readVersion) return;
    if (manual) {
      selected.error = '';
      byId('message-error').textContent = '';
    }
    const items = rows.map(({ role, text }) => {
      const li = document.createElement('li');
      const mine = role === 'user';
      if (mine) li.className = 'mine';
      const body = element('p', text);
      body.dir = 'auto';
      li.append(element('strong', mine ? 'You' : 'Hermes'), body);
      return li;
    });
    messages.replaceChildren(...items);
    emptyState(rows.length ? '' : 'No messages yet', selected.writable ? 'Write a message below to begin.' : '');
    const transcript = byId('transcript');
    transcript.scrollTop = transcript.scrollHeight;
  } catch (error) {
    if (version !== readVersion) return;
    const prefix = sent ? 'Message sent. ' : '';
    byId('message-error').textContent = `${prefix}Could not refresh messages. ${error.message}`;
  } finally {
    if (version === readVersion) {
      loading = false;
      renderComposer();
    }
  }
}
byId('refresh').addEventListener('click', () => loadMessages({ manual: true }));

message.addEventListener('input', () => {
  if (!selected?.writable || selected.sending) return;
  const hadDraft = !!selected.draft;
  selected.draft = message.value;
  if (hadDraft !== !!selected.draft) renderList();
  renderComposer();
});
message.addEventListener('keydown', event => {
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return;
  event.preventDefault();
  if (!event.repeat && !byId('send').disabled) byId('composer').requestSubmit();
});

byId('composer').addEventListener('submit', async event => {
  event.preventDefault();
  const thread = selected;
  const client = api;
  if (!thread?.writable || thread.sending || byId('send').disabled) return;
  const text = message.value;
  if ([...text].length > 65_536) {
    byId('message-error').textContent = 'Enter a message of up to 65,536 characters.';
    return;
  }
  thread.sending = true;
  thread.error = '';
  byId('message-error').textContent = '';
  renderList();
  renderComposer();
  message.focus();
  try {
    if (!thread.id) {
      const created = await client.create();
      if (client !== api) return;
      // Keep this ID even if the send fails. Retrying must not create another chat.
      Object.assign(thread, created);
      fresh = null;
      threads.unshift(thread);
      if (selected === thread) {
        byId('thread-title').textContent = thread.title;
        emptyState('', '');
      }
      renderList();
      if (!thread.writable) throw new Error('The new conversation is read-only.');
    }
    await client.send(thread.id, text);
    if (client !== api) return;
    thread.draft = '';
    if (selected === thread) message.value = '';
  } catch (error) {
    if (client !== api) return;
    thread.error = `${error.message} Your draft is intact.`;
    if (selected === thread) byId('message-error').textContent = thread.error;
  } finally {
    if (client === api) {
      thread.sending = false;
      renderList();
      if (selected === thread) {
        if (!thread.error) loadMessages({ sent: true });
        else renderComposer();
      }
    }
  }
});
