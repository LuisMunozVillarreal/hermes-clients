function el(tag, ...children) {
  const node = document.createElement(tag);
  node.append(...children);
  return node;
}

function button(label, click) {
  const node = el('button', label);
  node.type = 'button';
  node.onclick = click;
  return node;
}

function row(...children) {
  const line = el('div', ...children);
  line.className = 'act-row';
  return line;
}

function show(value) {
  if (Number.isFinite(value)) return value.toLocaleString('en');
  return typeof value === 'string' && value.trim() ? value : 'Unknown';
}

function status(work) {
  if (!work.running && work.outcome) return work.outcome;
  return work.running === true ? 'Running' : work.running === false ? 'Idle' : 'Activity unknown';
}

function activeCount(items) {
  return items?.filter(item => /^(running|working|starting|waiting)$/i.test(item.status)).length;
}

function effortLabel({ reasoningEffort: requested, reasoningEffortWire: wire }) {
  if (wire) return requested && wire !== requested ? `${wire} (requested ${requested})` : wire;
  return requested && requested !== 'none' ? `requested ${requested}` : requested;
}

function summary(work, includeModel = true) {
  const effort = work.reasoningEffortWire || effortLabel(work);
  const { tool, contextTokens, contextLimit, model, requests } = work;
  const percentage = Number.isFinite(contextTokens) && contextLimit > 0
    ? `${Math.round(100 * contextTokens / contextLimit)}% context` : '';
  const agents = activeCount(work.agents), processes = activeCount(work.processes);
  return [requests?.length ? 'Needs attention' : '', status(work), tool, percentage, includeModel && model,
    includeModel && effort ? `Reasoning: ${effort}` : '',
    agents ? `Subagents: ${agents}` : '', processes ? `Processes: ${processes}` : '']
    .filter(Boolean).join(' · ');
}

function metrics(work) {
  const facts = el('dl');
  const seconds = work.running && Number.isFinite(work.started) ? Math.max(0, Math.floor(Date.now()/1000-work.started)) : null;
  const values = {
    Status: work.status || status(work), Tool: work.tool, Model: work.model, 'Reasoning effort': effortLabel(work),
    'Last outcome': work.outcome, 'Recent tools': work.recentTools?.join(', '),
    Elapsed: seconds == null ? null : `${Math.floor(seconds/60)}m ${seconds%60}s`,
    Started: Number.isFinite(work.started) ? new Date(work.started * 1000).toLocaleString('en') : null,
    Context: `${show(work.contextTokens)} / ${show(work.contextLimit)}`,
    Tokens: work.tokens, Compressions: work.compressions, Cost: work.cost,
  };
  for (const [name, value] of Object.entries(values)) facts.append(el('dt', name), el('dd', show(value)));
  return facts;
}

function field(label, type = 'text') {
  const input = el('input');
  input.type = type;
  input.autocomplete = 'off';
  input.setAttribute('aria-label', label);
  input.placeholder = label;
  return input;
}

function question(item, index) {
  const label = item.question || `Question ${index + 1}`;
  const box = el('fieldset', el('legend', label));
  const custom = field(item.choices?.length ? `Other answer for ${label}` : label);
  const group = crypto.randomUUID();
  const choices = (item.choices ?? []).map(text => {
    const input = el('input');
    input.type = item.multi_select ? 'checkbox' : 'radio';
    input.value = text;
    if (!item.multi_select) {
      input.name = group;
      input.onchange = () => { custom.value = ''; };
    }
    box.append(el('label', input, text));
    return input;
  });
  if (!item.multi_select) custom.oninput = () => choices.forEach(choice => { choice.checked = false; });
  box.append(custom);
  const answer = () => [...choices.filter(c => c.checked).map(c => c.value), custom.value.trim()]
    .filter(Boolean).join(', ');
  return { box, answer };
}

function preferences(ctx) {
  const key = `bridge.activity:${ctx.identity}`;
  const data = { favorites: [], history: [], templates: [] };
  try {
    const saved = JSON.parse(localStorage.getItem(key));
    for (const name of Object.keys(data)) if (Array.isArray(saved?.[name])) data[name] = saved[name];
  } catch { /* Storage unavailable. Keep session-only edits. */ }
  return {
    data,
    save() {
      try { localStorage.setItem(key, JSON.stringify(data)); }
      catch { ctx.notify('Could not save preferences on this device.', true); }
    },
  };
}

const localCommands = [
  { name: '/schedule', description: 'Schedule a message' },
  { name: '/quickvoice', description: 'Record and send after silence' },
  { name: '/queue', description: 'Send after the current turn', busy: true },
  { name: '/steer', description: 'Guide the current turn', busy: true },
  { name: '/interrupt', description: 'Interrupt the current turn', busy: true },
];
const isLocal = name => localCommands.some(command => command.name === name);

function matching(commands, query) {
  const term = query.toLowerCase().trimStart();
  return (commands ?? []).map(item => ({ ...item, name: item.name.startsWith('/') ? item.name : `/${item.name}` }))
    .filter(({ name, description }) => term.startsWith('/')
      ? name.toLowerCase().startsWith(term.split(/\s/)[0])
      : `${name} ${description || ''}`.toLowerCase().includes(term));
}

export function mountActivity(root, ctx) {
  const { state } = ctx;
  const { data, save } = preferences(ctx);
  const current = () => ctx.composerTarget ? ctx.composerTarget.session : state.current?.id;
  const workFor = id => ({cost: state.sessions.find(s => s.id === id)?.cost, ...state.activity.sessions?.[id]});
  function commands() {
    const busy = workFor(current()).running;
    return [...localCommands.filter(item => !item.busy || busy),
      ...matching(state.activity.commands, '').filter(item => !isLocal(item.name))];
  }
  const title = id => state.sessions.find(item => item.id === id)?.title || id;
  const picker = document.getElementById('model-effort');
  const modelName = el('span');
  const separator = el('span', ' · ');
  const effort = el('span');
  if (picker) {
    picker.type = 'button';
    picker.onclick = () => showModelPicker(current());
    picker.setAttribute('aria-haspopup', 'dialog');
  }
  const strip = button('', () => detail(current()));
  strip.className = 'act-summary';
  const dialog = el('dialog');
  const heading = el('h2');
  heading.id = 'act-heading';
  dialog.setAttribute('aria-labelledby', heading.id);
  const close = () => dialog.close();
  const offline = el('p', 'Offline. Showing the last known activity.');
  const body = el('div');
  const result = el('pre');
  result.setAttribute('role', 'status');
  const closeButton = button('×', close);
  closeButton.setAttribute('aria-label', 'Close');
  dialog.setAttribute('closedby', 'any');
  dialog.append(row(heading, closeButton), offline, result, body);
  const bar = row(strip);
  root.replaceChildren(bar);
  // Mobile navigation hides the entire thread, but the inbox still opens this panel.
  dialog.id = 'activity-panel';
  document.body.append(dialog);
  ctx.palette = palette;
  ctx.showActivity = overview;
  ctx.showRequests = async id => {
    // An unattached thread reports waiting without disclosing the prompt.
    if (!workFor(id).requests?.length) {
      try { await ctx.open(id); } catch { ctx.notify('Could not open thread.', true); return; }
    }
    detail(id);
  };
  let refresh, pending = false, view = 0;

  function panel(label, ...content) {
    view++;
    result.textContent = '';
    heading.textContent = label;
    heading.title = label;
    body.replaceChildren(...content);
    refresh = null;
    dialog.scrollTop = 0;
    if (!dialog.open) dialog.showModal();
  }

  function report(text) {
    result.textContent = text;
    dialog.scrollTop = 0;
  }

  function control(label, click) {
    const node = button(label, click);
    node.className = 'act-control';
    node.disabled = pending || !state.online;
    return node;
  }

  function lockControls() {
    for (const node of dialog.querySelectorAll('.act-control')) node.disabled = pending || !state.online;
  }

  async function act(session, action, fields = {}) {
    if (pending || !state.online || !session) return;
    pending = true;
    lockControls();
    const startedIn = view;
    report('Waiting for Hermes…');
    try {
      const response = await ctx.action({ session, action, ...fields });
      const empty = action === 'processOutput' || action === 'command' ? 'No output returned.' : 'Request accepted.';
      if (dialog.open && view === startedIn) report(response?.text || empty);
      return true;
    } catch (error) {
      const message = error?.uncertain ? 'Outcome unknown. Check activity before retrying.'
        : error?.status === 403 ? 'Hermes did not permit this action.' : 'Request failed. Check the thread and connection.';
      if (dialog.open && view === startedIn) report(message);
      else if (dialog.isConnected) ctx.notify(message, true);
    } finally {
      pending = false;
      lockControls();
    }
  }

  function overview() {
    panel('Activity');
    refresh = () => {
      const groups = new Map([['Needs attention', []], ['Running', []], ['Recently completed', []], ['Other threads', []]]);
      const sessions = new Map(Object.entries(state.activity.sessions ?? {}));
      if (current() && !sessions.has(current())) sessions.set(current(), workFor(current()));
      for (const [id, work] of sessions) {
        const active = work.running || activeCount(work.processes) || activeCount(work.agents);
        const group = work.requests?.length || work.outcome === 'failed' ? 'Needs attention' : active ? 'Running'
          : work.outcome === 'completed' ? 'Recently completed' : 'Other threads';
        const entry = button(title(id), () => detail(id));
        entry.append(el('small', summary(work)));
        groups.get(group).push(entry);
      }
      body.replaceChildren();
      for (const [name, entries] of groups) {
        if (entries.length) body.append(el('h3', name), ...entries);
      }
      if (!body.childElementCount) body.append(el('p', 'No activity reported.'));
    };
    refresh();
  }

  function requestCard(session, item) {
    const { id, text, kind } = item;
    const card = el('section', el('h3', kind === 'approval' ? 'Approval' : 'Question'), el('p', text || ''));
    if (kind === 'approval' && id && text?.trim()) {
      const decide = decision => act(session, 'approve', { id, decision });
      const options = item.choices ?? ['once', 'deny'];
      const buttons = row();
      if (options.includes('once')) buttons.append(control('Allow once', () => decide('once')));
      if (options.includes('deny')) buttons.append(control('Deny', () => decide('deny')));
      card.append(buttons);
    } else if (kind === 'clarify' && id) {
      const items = item.questions?.length ? item.questions : [{ ...item, question: 'Your answer' }];
      const questions = items.map(question);
      card.append(...questions.map(q => q.box), control('Submit answers', () => {
        const answers = questions.map(q => q.answer());
        if (answers.some(a => !a)) return report('Answer each question before submitting.');
        act(session, 'clarify', { id, answers });
      }));
    } else card.append(el('p', 'Request details unavailable.'));
    return card;
  }

  function resources(session, items, process) {
    const kind = process ? 'Processes' : 'Subagents';
    const list = el('div', el('h3', `${kind} · ${show(items?.length)}`));
    for (const { id, title, status } of items ?? []) {
      const actions = row();
      if (process) actions.append(control('Output', () => act(session, 'processOutput', { id })));
      if (!/^(completed|finished|failed|exited|stopped|cancelled|killed|done)$/i.test(status)) {
        actions.append(process ? control('Stop process', () => act(session, 'stopProcess', { id }))
          : control('Stop subagent', () => act(session, 'stopAgent', { id })));
      }
      list.append(el('section', el('strong', title || id), el('small', `${id} · ${show(status)}`), actions));
    }
    return list;
  }

  function settings(session) {
    const currentModel = el('small');
    const model = field('Model ID');
    const level = el('select', new Option('Choose level', ''));
    level.setAttribute('aria-label', 'Reasoning level');
    for (const name of ['none', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max', 'ultra']) {
      level.add(new Option(name, name));
    }
    let edited = false;
    level.onchange = () => { edited = !!level.value; };
    const node = el('div', el('h3', 'Model and reasoning'), currentModel,
      row(model, control('Set model', () => model.value.trim()
        ? act(session, 'model', { model: model.value.trim() }) : report('Enter a model ID.'))),
      row(level, control('Set reasoning', () => level.value
        ? act(session, 'reasoning', { level: level.value }) : report('Choose a reasoning level.'))));
    return { node, update(work) {
      currentModel.textContent = modelLabel(work);
      if (!edited) level.value = work.reasoningEffortWire || work.reasoningEffort || '';
    } };
  }

  function modelLabel(work) {
    return `Current: ${show(work.model)} · Reasoning: ${show(effortLabel(work))}`;
  }

  function showModelPicker(id) {
    if (!id) return;
    const form = settings(id);
    panel(title(id), form.node);
    refresh = () => form.update(workFor(id));
    refresh();
  }

  function detail(id) {
    const facts = el('div');
    const requests = el('div');
    const open = button('Open thread', async () => {
      close();
      try { await ctx.open(id); } catch { ctx.notify('Could not open thread.', true); }
    });
    const form = settings(id);
    panel(title(id), row(button('All activity', overview), open), el('small', id), requests, facts, form.node);
    let previous;
    refresh = () => {
      const work = workFor(id);
      form.update(work);
      // Repeated snapshots shouldn't reset in-progress answers.
      const signature = JSON.stringify(work.requests);
      if (signature !== previous) {
        requests.replaceChildren(...(work.requests ?? []).map(item => requestCard(id, item)));
        previous = signature;
      }
      const controls = row(control('Compress', () => act(id, 'compress')));
      if (work.running) controls.prepend(control('Stop turn', () => act(id, 'stop')));
      facts.replaceChildren(metrics(work), controls, resources(id, work.processes, true), resources(id, work.agents, false));
    };
    refresh();
  }

  function insert(text) {
    const editor = document.querySelector('#compose textarea');
    if (editor?.disabled) return report('The composer is unavailable in this thread.');
    const write = () => { close(); ctx.compose(text); };
    if (!editor?.value) return write();
    panel('Replace draft?', el('p', 'This will replace the current message text.'),
      row(button('Keep draft', close), button('Replace draft', write)));
  }

  async function runCommand(session, value) {
    const text = value.trim();
    if (!/^\/[^/\s]+(?: [^\r\n]*)?$/.test(text)) return report('Enter a slash command.');
    if (isLocal(text.split(' ')[0])) return insert(text);
    if (!await act(session, 'command', { text })) return;
    // Don't retain arguments, process output or errors in command history.
    const name = text.split(' ')[0];
    if (matching(state.activity.commands, name).some(command => command.name === name)) {
      data.history = [name, ...data.history.filter(item => item !== name)].slice(0, 20);
      save();
    }
  }

  function templates() {
    const name = field('Template name');
    const prompt = el('textarea');
    prompt.placeholder = 'Prompt';
    prompt.setAttribute('aria-label', 'Prompt');
    prompt.rows = 4;
    function store() {
      const title = name.value.trim();
      if (!title || !prompt.value.trim()) return report('Enter a template name and prompt.');
      data.templates = data.templates.filter(item => item.name !== title);
      data.templates.unshift({ name: title, text: prompt.value });
      save();
      templates();
    }
    const list = el('div');
    for (const item of data.templates) {
      const edit = () => { name.value = item.name; prompt.value = item.text; prompt.focus(); };
      const remove = () => {
        data.templates = data.templates.filter(other => other !== item);
        save();
        templates();
      };
      list.append(el('section', el('strong', item.name), el('p', item.text),
        row(button('Use prompt', () => insert(item.text)), button('Edit', edit), button('Delete', remove))));
    }
    panel('Prompt templates', row(button('Commands', palette)),
      el('p', 'Saved on this device. Saving an existing name replaces its prompt.'),
      name, prompt, row(button('Save template', store)), list);
  }

  function schedules(session) {
    const mode = el('select');
    mode.setAttribute('aria-label', 'Schedule action');
    for (const action of ['add', 'edit', 'pause', 'resume', 'run', 'remove']) {
      mode.add(new Option(action[0].toUpperCase() + action.slice(1), action));
    }
    const job = field('Job ID');
    const when = field('Schedule expression');
    when.placeholder = 'Schedule, e.g. every 2h';
    const prompt = field('Scheduled prompt');
    mode.onchange = () => {
      job.hidden = mode.value === 'add';
      when.hidden = prompt.hidden = !['add', 'edit'].includes(mode.value);
    };
    mode.onchange();
    // /cron uses shlex. Keep each field one argument, then expose the full command for review.
    const quote = value => `"${value.replace(/["\\]/g, '\\$&')}"`;
    function review() {
      const action = mode.value;
      const args = ['/cron', action];
      if (action !== 'add') {
        if (!/^[a-zA-Z0-9_][a-zA-Z0-9_.-]*$/.test(job.value)) return report('Enter a job ID from the list.');
        args.push(job.value);
      }
      const schedule = when.value.trim(), text = prompt.value.trim();
      if (action === 'add' && (!schedule || !text)) return report('Enter a schedule and a prompt.');
      if (action === 'edit' && !schedule && !text) return report('Enter a new schedule or prompt.');
      if (action === 'add' || action === 'edit') {
        if (action === 'edit' && schedule) args.push('--schedule');
        if (schedule) args.push(quote(schedule));
        if (text) args.push('--prompt', quote(text));
      }
      palette(args.join(' '));
    }
    panel('Scheduled tasks', row(button('Commands', palette),
      control('List schedules', () => runCommand(session, '/cron list --all'))),
      el('p', 'Hermes may restrict schedule changes to the owning client.'),
      el('section', mode, job, when, prompt, button('Review command', review)));
  }

  function palette(initial = '') {
    const id = current();
    const query = field('Command or search');
    if (typeof initial === 'string') query.value = initial;
    const actions = row(button('Activity', overview), button('Templates', templates));
    if (id) actions.append(button('Thread details', () => detail(id)), button('Schedules', () => schedules(id)));
    const list = el('div');
    const filters = row();
    let filter = 'All', index = 0;
    const choose = name => {
      query.value = name + ' ';
      query.focus();
      draw();
    };
    const draw = () => {
      index = 0;
      list.replaceChildren();
      for (const tab of filters.children) tab.setAttribute('aria-pressed', tab.textContent === filter);
      const matches = matching(commands(), query.value);
      const names = filter === 'Favorites' ? data.favorites : filter === 'History' ? data.history : null;
      const items = names ? names.map(name => matches.find(item => item.name === name)).filter(Boolean) : matches;
      for (const { name, description, usage } of items) {
        const entry = button(name, () => choose(name));
        entry.append(el('small', [description, usage].filter(Boolean).join(' ')));
        const favorite = data.favorites.includes(name);
        const star = button(favorite ? '★' : '☆', () => {
          if (favorite) data.favorites = data.favorites.filter(item => item !== name);
          else data.favorites.push(name);
          save();
          draw();
        });
        star.setAttribute('aria-label', `${favorite ? 'Unfavorite' : 'Favorite'} ${name}`);
        list.append(row(entry, star));
      }
      if (!items.length) list.append(el('p', 'No matching commands.'));
      else list.firstChild.classList.add('act-selected');
    };
    list.className = 'act-commands';
    for (const name of ['All', 'Favorites', 'History']) {
      filters.append(button(name, () => { filter = name; query.value = ''; draw(); }));
    }
    query.oninput = draw;
    query.onkeydown = event => {
      const rows = list.querySelectorAll('.act-row');
      if (!rows.length || event.isComposing) return;
      if (event.key === 'Enter' && !query.value.trimStart().includes(' ')) {
        event.preventDefault();
        rows[index].firstChild.click();
      } else if (['ArrowDown', 'ArrowUp'].includes(event.key)) {
        event.preventDefault();
        rows[index].classList.remove('act-selected');
        index = (index + rows.length + (event.key === 'ArrowDown' ? 1 : -1)) % rows.length;
        rows[index].classList.add('act-selected');
        rows[index].scrollIntoView({ block: 'nearest' });
      }
    };
    const submit = id ? control('Run', () => runCommand(id, query.value))
      : button('Insert', () => query.value.trim().startsWith('/') ? insert(query.value) : report('Choose a command.'));
    panel('Commands', actions, row(query, submit), filters, list);
    let catalog = state.activity.commands;
    refresh = () => {
      if (JSON.stringify(catalog) !== JSON.stringify(state.activity.commands)) {
        catalog = state.activity.commands;
        draw();
      }
    };
    draw();
    query.focus();
  }

  function shortcut(event) {
    if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k' && !event.isComposing) {
      event.preventDefault();
      palette();
    }
  }
  document.addEventListener('keydown', shortcut);

  function hidePicker() {
    if (!picker) return;
    picker.hidden = true;
    picker.replaceChildren();
    picker.removeAttribute('aria-label');
    picker.removeAttribute('title');
  }

  function update() {
    offline.hidden = state.online;
    lockControls();
    bar.hidden = !current() && state.online;
    const work = workFor(current());
    if (picker && current()) {
      modelName.textContent = work.model || '—';
      effort.textContent = work.reasoningEffortWire || work.reasoningEffort || '—';
      picker.title = `${state.online ? '' : 'Offline. Last known. '}${modelLabel(work)}`;
      picker.setAttribute('aria-label', `Change model and reasoning. ${picker.title}`);
      if (modelName.parentNode !== picker) picker.replaceChildren(modelName, separator, effort);
      picker.hidden = false;
    } else hidePicker();
    strip.classList.toggle('act-attention', !!work.requests?.length);
    strip.disabled = !current();
    strip.textContent = !state.online ? 'Offline' : current() ? summary(work, !picker) : 'New chat';
    strip.title = `${strip.textContent}. Thread details`;
    if (dialog.open) refresh?.();
  }

  // Delegate so the composer can replace its editor when the thread changes.
  const suggestions = el('div');
  suggestions.className = 'act-suggestions';
  root.append(suggestions);
  const dismiss = () => suggestions.replaceChildren();
  function suggest(event) {
    const editor = event.target;
    if (!editor.matches?.('#compose textarea')) return;
    dismiss();
    const value = editor.value;
    if (!/^\/[^/\s]*$/.test(value) || event.isComposing) return;
    for (const { name, description } of matching(commands(), value).slice(0, 6)) {
      if (ctx.composerTarget && name === '/schedule') continue;
      const item = button(name, () => {
        dismiss();
        if (editor.value !== value || !editor.isConnected) return;
        editor.setRangeText(name + ' ', 0, value.length, 'end');
        editor.dispatchEvent(new InputEvent('input', { bubbles: true }));
        editor.focus();
      });
      item.append(el('small', description || ''));
      item.dataset.name = name;
      item.onmousedown = event => event.preventDefault();
      suggestions.append(item);
    }
    suggestions.firstChild?.classList.add('act-selected');
  }
  function complete(event) {
    const item = suggestions.querySelector('.act-selected');
    if (!item || !event.target.matches?.('#compose textarea') || event.isComposing || event.shiftKey ||
        event.ctrlKey || event.metaKey || event.altKey) return;
    const key = event.key;
    if (!['Escape', 'Tab', 'Enter', 'ArrowDown', 'ArrowUp'].includes(key)) return;
    if (key === 'Enter' && item.dataset.name === event.target.value) return dismiss();
    event.preventDefault();
    event.stopPropagation();
    if (key === 'Escape') return dismiss();
    if (key === 'Enter' || key === 'Tab') return item.click();
    const next = key === 'ArrowDown' ? item.nextSibling || suggestions.firstChild : item.previousSibling || suggestions.lastChild;
    item.classList.remove('act-selected');
    next.classList.add('act-selected');
    next.scrollIntoView({ block: 'nearest' });
  }
  function blur(event) {
    if (!event.target.closest?.('#compose textarea, .act-suggestions')) dismiss();
  }
  document.addEventListener('input', suggest);
  document.addEventListener('keydown', complete, true);
  document.addEventListener('focusin', blur);

  const unsubscribe = ctx.subscribe((_, reason) => {
    if (reason === 'open' || reason === 'new') { dismiss(); close(); }
    if (reason === 'composer') {
      dismiss();
      if (ctx.composerTarget) document.getElementById('compose').before(suggestions);
      else root.append(suggestions);
    }
    if (['sessions', 'activity', 'connection', 'open', 'new', 'composer'].includes(reason)) update();
  });
  update();
  return () => {
    unsubscribe();
    document.removeEventListener('keydown', shortcut);
    document.removeEventListener('keydown', complete, true);
    document.removeEventListener('input', suggest);
    document.removeEventListener('focusin', blur);
    delete ctx.palette;
    delete ctx.showActivity;
    delete ctx.showRequests;
    close();
    hidePicker();
    if (picker) picker.onclick = null;
    dialog.remove();
    root.replaceChildren();
  };
}
