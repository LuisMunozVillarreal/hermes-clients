const path = '/coordinator';

function text(node, value) {
  if (node.textContent !== value) node.textContent = value;
}

// Keep focus, selections, open history and scroll anchors across snapshots.
function reconcile(parent, rows, tag, render) {
  const existing = new Map(Array.from(parent.children, node => [node.dataset.key, node]));
  let next = parent.firstElementChild;
  for (const row of rows) {
    const key = String(row.id);
    const node = existing.get(key) || document.createElement(tag);
    existing.delete(key);
    node.dataset.key = key;
    render(node, row);
    if (node !== next) parent.insertBefore(node, next);
    next = node.nextElementSibling;
  }
  for (const node of existing.values()) node.remove();
}

export function mountCoordinator({ root, api, voice, ctx }) {
  const panel = document.createElement('div');
  panel.className = 'coord';
  panel.innerHTML = `
    <aside aria-label="Coordinator activity">
      <h2>Active agents</h2><div class="co-agents"></div><p>No active agents</p>
      <h2>Important notices</h2><div class="co-notices"></div><p>No pending notices</p>
    </aside>
    <section aria-label="Coordinator workspace">
      <header><h2>Topics</h2><span class="co-count"></span><span class="co-sync" role="status">Loading…</span></header>
      <div class="co-scroll" role="region" aria-label="Topics" tabindex="0">
        <div class="co-topics"></div><p hidden>Create a topic to get started.</p>
      </div>
      <h2>Messages</h2><div class="co-log" role="log" aria-label="Messages" tabindex="0"></div>
      <div class="co-error" role="alert"></div>
      <div class="co-controls">
        <select aria-label="Destination">
          <option value="global">Coordinator</option><option value="create">New topic</option>
          <optgroup label="Steer a topic"></optgroup>
        </select>
        <label hidden><input type="checkbox"> Start immediately</label>
        <button class="co-mic" type="button" aria-pressed="false">Send as I speak</button>
        <span class="co-state" role="status"></span>
      </div>
    </section>`;
  root.append(panel);
  const find = selector => panel.querySelector(selector);
  const cards = find('.co-topics');
  const log = find('.co-log');
  const sync = find('.co-sync');
  const error = find('.co-error');
  let closed = false, polling = false, pending = 0, revision = 0;
  let writes = Promise.resolve();
  let topics = [];

  function post(action, topic, fields = {}) {
    const body = { action, topic: topic?.id ?? null, version: topic?.version ?? 0, text: '', run: false, ...fields };
    revision++;
    pending++;
    error.textContent = '';
    writes = writes.then(async () => {
      if (closed) return false;
      const snapshot = await api.post(path, body);
      if (!closed) render(snapshot);
      return !closed;
    }).catch(e => {
      error.textContent = e.message || 'Could not save this change.';
      return false;
    }).finally(() => { pending--; });
    return writes;
  }

  const bar = document.getElementById('compose');
  const home = bar.parentElement;
  const target = find('.co-controls select');
  const run = find('.co-controls input');
  const input = bar.querySelector('textarea');
  find('.co-controls').after(bar);
  const destination = () => topics.find(t => String(t.id) === target.value);

  const mic = find('.co-mic');
  const state = find('.co-state');
  let recorder;

  function recording(current) {
    recorder = current;
    route.voiceBusy = !!current;
    if (!closed) ctx.publish('composer');
    target.disabled = !!current;
    mic.setAttribute('aria-pressed', String(!!current));
    mic.textContent = current ? 'Stop microphone' : 'Send as I speak';
    for (const btn of cards.querySelectorAll('.co-steer, .co-runs button')) btn.disabled = !!current;
  }

  mic.onclick = async () => {
    if (recorder) {
      mic.disabled = true;
      try { await recorder.stop(); }
      catch { error.textContent = 'Could not stop the microphone.'; }
      finally { recording(null); mic.disabled = false; }
      return;
    }
    const topic = destination();
    if (!topic && target.value !== 'global') return;
    const session = voice({
      async onSegment(file) {
        if (closed) return;
        try {
          const uploaded = await api.upload(file, true);
          if (!closed) await post('message', topic, { audio: uploaded.id });
        } catch { error.textContent = 'Voice upload failed. This segment was not sent.'; }
      },
      onState(status) {
        if (closed || recorder !== session) return;
        text(state, status);
        if (status === 'Microphone disconnected' || status === 'Microphone recording failed') recording(null);
      },
    });
    recording(session);
    try { await session.start(); }
    catch {
      if (recorder === session) {
        recording(null);
        text(state, 'Could not start microphone');
      }
    }
  };

  function choose() {
    const create = target.value === 'create';
    mic.hidden = state.hidden = create;
    run.parentElement.hidden = !create;
    run.checked = false;
  }
  target.onchange = choose;

  // Borrow the mounted Chats composer. Only its draft and delivery route change.
  const route = ctx.composerTarget = {
    key: ['coordinator'], session: null,
    recording(active) {
      mic.disabled = target.disabled = run.disabled = active;
      for (const btn of cards.querySelectorAll('.co-steer, .co-runs button')) btn.disabled = active;
    },
    async send({ text, files, mode, requestId }) {
      const create = target.value === 'create';
      const topic = destination();
      const start = create && run.checked;
      if (!topic && !create && target.value !== 'global') {
        error.textContent = 'Choose a destination.';
        return false;
      }
      const ids = [];
      for (const attachment of files) {
        if (closed) return false;
        ids.push((await api.upload(attachment.file, attachment.voice)).id);
      }
      if (closed) return false;
      const sent = await post(create ? 'create' : 'message', topic,
        { text, run: start, files: ids, mode, requestId });
      if (sent && create && target.value === 'create') {
        target.value = 'global';
        choose();
      }
      return sent;
    },
  };
  ctx.publish('composer');

  let syncWorker;
  function runLabel(sessions, session) {
    return `Run ${sessions.indexOf(session) + 1} · ${session.active ? 'Active' : 'Inactive'}`;
  }

  function openWorker(topic, session) {
    const address = { topic: topic.id, session: session.id };
    const dialog = document.createElement('dialog');
    dialog.className = 'co-worker';
    dialog.setAttribute('aria-label', 'Worker conversation');
    dialog.innerHTML = `<header><h2></h2><button>Close</button></header>
      <div class="co-pages"><button hidden>Earlier messages</button><button>Latest messages</button></div>
      <div role="status"></div>
      <div class="co-log" role="log" aria-label="Worker messages" tabindex="0"></div>
      <div class="co-result" role="status"></div>
      <form><textarea rows="2" aria-label="Message worker" placeholder="Message this worker"></textarea>
        <button class="primary" type="submit"></button></form>`;
    const history = dialog.querySelector('.co-log');
    const status = dialog.querySelector('[role=status]');
    const [close, earlier, latest] = dialog.querySelectorAll('button');
    close.onclick = () => dialog.close();
    dialog.onclose = () => {
      if (syncWorker === updateWorker) syncWorker = null;
      dialog.remove();
    };
    panel.append(dialog);
    dialog.showModal();

    const composer = dialog.querySelector('form');
    const draft = composer.querySelector('textarea');
    const send = composer.querySelector('button');
    const result = dialog.querySelector('.co-result');
    function updateWorker() {
      const current = topics.find(t => t.id === address.topic);
      const run = current?.sessions?.find(s => s.id === address.session);
      if (!run) return dialog.close();
      text(dialog.querySelector('h2'), `#${current.id} ${current.title} · ${runLabel(current.sessions, run)}`);
      text(send, run.active ? 'Steer worker' : 'Send follow-up');
    }
    syncWorker = updateWorker;
    updateWorker();
    draft.onkeydown = event => {
      if (event.key !== 'Enter' || event.shiftKey || event.isComposing) return;
      event.preventDefault();
      composer.requestSubmit();
    };
    composer.onsubmit = async event => {
      event.preventDefault();
      const value = draft.value.trim();
      if (!value || send.disabled || closed || !dialog.open) return;
      send.disabled = draft.readOnly = true;
      text(result, 'Sending…');
      try {
        const { delivery, detail } = await api.post(path, { action: 'steer', ...address, text: value });
        if (closed || !dialog.open) return;
        if (typeof delivery !== 'string' || !delivery.trim()) throw Error();
        text(result, detail ? `${delivery}: ${detail}` : delivery);
        draft.value = '';
      } catch {
        text(result, 'Delivery unconfirmed. Check the conversation before retrying.');
      } finally {
        send.disabled = draft.readOnly = false;
      }
    };

    async function load(before) {
      latest.disabled = earlier.disabled = true;
      text(status, 'Loading…');
      try {
        const body = { action: 'session', ...address };
        if (before != null) body.before = before;
        const page = await api.post(path, body);
        if (closed || !dialog.open) return;
        const rows = page.messages.map(message => {
          const row = document.createElement('div');
          row.innerHTML = '<strong></strong><span></span>';
          text(row.firstChild, message.role);
          text(row.lastChild, message.text);
          return row;
        });
        earlier.hidden = page.before == null;
        const cursor = page.before;
        earlier.onclick = () => load(cursor);
        text(status, '');
        if (before == null) {
          history.replaceChildren(...rows);
          if (!rows.length) text(status, 'No messages yet.');
          history.scrollTop = history.scrollHeight;
        } else {
          const offset = history.scrollHeight - history.scrollTop;
          history.prepend(...rows);
          history.scrollTop = history.scrollHeight - offset;
        }
      } catch {
        text(status, 'Could not load worker messages.');
      } finally {
        latest.disabled = earlier.disabled = false;
      }
    }
    latest.onclick = () => load();
    load();
  }

  function card(node, topic) {
    if (!node.children.length) {
      node.innerHTML = `<header><h3></h3><span></span></header>
        <div class="co-body"></div><div class="co-updates"></div>
        <div class="co-delivery"></div><div class="co-runs"></div>
        <details><summary>Version history</summary><div></div></details>
        <footer><button data-action="reading">Pin for reading</button>
          <button data-action="read">Mark read</button><button data-action="start">Start</button>
          <button class="co-steer">Steer</button></footer>`;
    }
    node.querySelector('.co-steer').disabled = target.disabled;
    node.querySelector('.co-steer').onclick = () => {
      target.value = String(topic.id);
      choose();
      input.focus();
    };
    node.dataset.state = topic.state;
    text(node.querySelector('h3'), `#${topic.id}  ${topic.title}`);
    const state = topic.state === 'reading' ? 'Reading (pinned)' : topic.state === 'read' ? 'Read' : 'Unread';
    text(node.querySelector('header span'), `${topic.status} · v${topic.version} · ${state}`);
    text(node.querySelector('.co-body'), topic.text);
    reconcile(node.querySelector('.co-updates'), topic.updates, 'p', (item, update) => {
      item.dataset.version = `v${update.id}`;
      text(item, update.text);
    });
    text(node.querySelector('.co-delivery'), topic.delivery ?? '');
    const sessions = topic.sessions ?? [];
    reconcile(node.querySelector('.co-runs'), sessions, 'button', (btn, session) => {
      text(btn, runLabel(sessions, session));
      btn.disabled = target.disabled;
      btn.onclick = () => openWorker(topic, session);
    });
    node.querySelector('details').hidden = !topic.history.length;
    reconcile(node.querySelector('details div'), topic.history.map(h => ({...h, id: h.version})), 'p',
      (item, h) => text(item, `v${h.version} · ${h.text}`));
    for (const btn of node.querySelectorAll('[data-action]')) {
      const action = btn.dataset.action;
      btn.hidden = action === 'start' ? (topic.live_status ?? topic.status) !== 'triage' : topic.state === action;
      btn.onclick = async () => {
        btn.disabled = true;
        await post(action, topic);
        btn.disabled = false;
      };
    }
  }

  function jump(node, topic, label) {
    text(node, label);
    node.onclick = () => {
      const target = Array.from(cards.children).find(el => el.dataset.key === String(topic.id));
      target.scrollIntoView({ block: 'start' });
      target.tabIndex = -1;
      target.focus({ preventScroll: true });
    };
  }

  function render(snapshot) {
    if (route.session !== snapshot.session) {
      route.session = snapshot.session;
      ctx.publish('composer');
    }
    topics = snapshot.topics;
    syncWorker?.();
    const selected = target.value;
    reconcile(find('optgroup'), topics, 'option', (option, t) => {
      option.value = String(t.id);
      text(option, `#${t.id}  ${t.title}`);
    });
    target.value = selected;
    text(sync, '');
    const unread = topics.filter(t => t.state === 'unread');
    text(find('.co-count'), `${topics.length} total · ${unread.length} unread`);
    const live = topics.map(t => ({...t, status:t.live_status ?? t.status, worker:t.live_worker ?? t.worker}));
    const active = live.filter(t => t.status === 'running');
    reconcile(find('.co-agents'), active, 'button', (node, t) =>
      jump(node, t, `${t.worker || 'Unassigned'} · ${t.status}\n#${t.id}  ${t.title}`));
    const notices = live.filter(t => t.state === 'unread' || t.updates.length || /blocked|review|failed|waiting|error/.test(t.status));
    const alerts = snapshot.messages.filter(m => /^(notice|system|important|alert|error)$/.test(m.role));
    reconcile(find('.co-notices'), [
      ...notices.map(t => ({ id: `t${t.id}`, topic: t, label: `#${t.id}  ${t.title} · ${t.status}${t.updates.length ? ` · ${t.updates.length} updates` : ''}` })),
      ...alerts.map(m => ({ id: `m${m.id}`, topic: topics.find(t => t.id === m.topic), label: `#${m.id}  ${m.text}` })),
    ], 'div', (row, notice) => {
      const tag = notice.topic ? 'button' : 'p';
      if (row.firstChild?.localName !== tag) row.replaceChildren(document.createElement(tag));
      if (notice.topic) jump(row.firstChild, notice.topic, notice.label);
      else text(row.firstChild, notice.label);
    });
    cards.nextElementSibling.hidden = !!topics.length;
    reconcile(cards, topics, 'article', card);
    const follow = log.scrollHeight - log.scrollTop - log.clientHeight < 5;
    reconcile(log, snapshot.messages, 'div', (row, m) => {
      if (!row.children.length) row.innerHTML = '<strong></strong><span></span>';
      text(row.firstChild, `#${m.id} ${m.role}${m.topic == null ? '' : ` · Topic #${m.topic}`}`);
      text(row.lastChild, m.text);
    });
    if (follow) log.scrollTop = log.scrollHeight;
  }

  async function poll() {
    if (closed || polling || pending) return;
    polling = true;
    const before = revision;
    try {
      const snapshot = await api.get(path);
      if (!closed && before === revision) render(snapshot);
    } catch {
      if (!closed && before === revision) text(sync, 'Refresh failed. Retrying…');
    } finally { polling = false; }
  }
  poll();
  const timer = setInterval(poll, 4000);
  return () => {
    closed = true;
    clearInterval(timer);
    delete ctx.composerTarget;
    home.append(bar);
    ctx.publish('composer');
    panel.remove();
    if (recorder) Promise.resolve(recorder.stop()).catch(() => {});
  };
}
