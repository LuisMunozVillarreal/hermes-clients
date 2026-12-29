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

export function mountCoordinator({ root, api, voice }) {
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
      <form>
        <div class="co-controls">
          <select aria-label="Destination">
            <option value="global">Coordinator</option><option value="create">New topic</option>
            <optgroup label="Steer a topic"></optgroup>
          </select>
          <label hidden><input type="checkbox"> Start immediately</label>
          <button class="co-mic" type="button" aria-pressed="false">Send as I speak</button>
          <span class="co-state" role="status"></span>
        </div>
        <textarea rows="2" aria-label="Message or topic" placeholder="Message the coordinator"></textarea>
        <button class="primary" type="submit">Send</button>
      </form>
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

  const form = find('form');
  const target = find('select');
  const input = find('textarea');
  const run = find('input');
  const submit = find('button.primary');
  const destination = () => topics.find(t => String(t.id) === target.value);

  const mic = find('.co-mic');
  const state = find('.co-state');
  let recorder;

  function recording(current) {
    recorder = current;
    target.disabled = !!current;
    mic.setAttribute('aria-pressed', String(!!current));
    mic.textContent = current ? 'Stop microphone' : 'Send as I speak';
    for (const btn of cards.querySelectorAll('.co-steer')) btn.disabled = !!current;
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
    submit.textContent = create ? 'Create topic' : 'Send';
    input.placeholder = create ? 'Describe the new topic' : destination() ? `Steer topic #${target.value}` : 'Message the coordinator';
  }
  target.onchange = choose;
  input.onkeydown = event => {
    if (event.key !== 'Enter' || event.shiftKey || event.isComposing) return;
    event.preventDefault();
    form.requestSubmit();
  };
  form.onsubmit = async event => {
    event.preventDefault();
    const value = input.value.trim();
    if (!value || submit.disabled) return;
    const create = target.value === 'create';
    const topic = destination();
    if (!topic && !create && target.value !== 'global') {
      error.textContent = 'Choose a destination.';
      return;
    }
    submit.disabled = true;
    input.readOnly = true;
    const sent = await post(create ? 'create' : 'message', topic, { text: value, run: create && run.checked });
    if (sent) {
      input.value = '';
      if (create && target.value === 'create') {
        target.value = 'global';
        choose();
      }
    }
    submit.disabled = false;
    input.readOnly = false;
    if (!closed && document.activeElement === document.body) input.focus();
  };

  function card(node, topic) {
    if (!node.children.length) {
      node.innerHTML = `<header><h3></h3><span></span></header>
        <div class="co-body"></div><div class="co-updates"></div>
        <details><summary>Version history</summary><div></div></details>
        <footer><button data-action="reading">Pin for reading</button>
          <button data-action="read">Mark read</button><button data-action="start">Start</button>
          <button class="co-steer">Steer</button></footer>`;
    }
    node.querySelector('.co-steer').disabled = !!recorder;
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
    topics = snapshot.topics;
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
    panel.remove();
    if (recorder) Promise.resolve(recorder.stop()).catch(() => {});
  };
}
