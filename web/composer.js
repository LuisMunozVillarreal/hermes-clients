import { expired, openOutbox } from './outbox.js';

// Require sustained sound before arming, and never count time while the
// WebView or AudioContext was suspended as observed silence.
export function speechGate(seconds = 3) {
  let previous, onset, lastSound;
  return (now, rms) => {
    if (now - previous > 300) {
      onset = undefined;
      if (lastSound !== undefined) lastSound = now;
    }
    previous = now;
    if (rms >= 0.025) {
      onset ??= now;
      if (lastSound !== undefined || now - onset >= 120) lastSound = now;
    } else onset = undefined;
    return lastSound !== undefined && now - lastSound >= seconds * 1000;
  };
}
function button(text, action) {
  const el = document.createElement('button');
  el.type = 'button';
  el.textContent = text;
  el.onclick = action;
  return el;
}

function icon(name, path, cls = '') {
  return `<button type="button" class="compose-icon ${cls}" title="${name}" aria-label="${name}">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="${path}"/></svg></button>`;
}

const modes = {
  queue: ['Queue', 'M4 6h16M4 12h16M4 18h10'],
  steer: ['Steer', 'M6 21v-5a8 8 0 0 1 8-8h6m-5-5 5 5-5 5'],
  interrupt: ['Interrupt', 'M5 5h14v14H5z'],
};

function deliveryMenu(trigger, menu, choose) {
  const items = [...menu.querySelectorAll('button')];
  function open(index) {
    const rect = trigger.getBoundingClientRect();
    menu.showPopover({ source: trigger });
    const above = rect.top - menu.offsetHeight - 4;
    menu.style.left = `${Math.max(4, Math.min(rect.left, innerWidth - menu.offsetWidth - 4))}px`;
    menu.style.top = `${Math.max(4, above >= 4 ? above : Math.min(rect.bottom + 4, innerHeight - menu.offsetHeight - 4))}px`;
    items.at(index).focus({ preventScroll: true });
  }
  function close() {
    menu.hidePopover();
    trigger.focus({ preventScroll: true });
  }
  menu.onbeforetoggle = event => trigger.setAttribute('aria-expanded', String(event.newState === 'open'));
  trigger.popoverTargetElement = menu;
  trigger.setAttribute('aria-haspopup', 'menu');
  trigger.setAttribute('aria-controls', menu.id);
  trigger.setAttribute('aria-expanded', 'false');
  trigger.onclick = event => {
    event.preventDefault();
    if (menu.matches(':popover-open')) close();
    else open(items.findIndex(item => item.value === trigger.value));
  };
  trigger.onkeydown = event => {
    if (!['ArrowDown', 'ArrowUp'].includes(event.key)) return;
    event.preventDefault();
    open(event.key === 'ArrowUp' ? -1 : 0);
  };
  menu.onkeydown = event => {
    if (event.key === 'Tab') return close();
    const i = items.indexOf(document.activeElement);
    const next = { ArrowDown: (i + 1) % items.length, ArrowUp: i - 1, Home: 0, End: -1 }[event.key];
    if (next === undefined && event.key !== 'Escape') return;
    event.preventDefault();
    event.stopPropagation();
    if (event.key === 'Escape') close();
    else items.at(next).focus();
  };
  for (const item of items) item.onclick = () => {
    choose(item.value);
    close();
  };
  return () => {
    const [name, path] = modes[trigger.value];
    trigger.querySelector('path').setAttribute('d', path);
    trigger.setAttribute('aria-label', trigger.title = `When busy: ${name}`);
    for (const item of items) item.setAttribute('aria-checked', String(item.value === trigger.value));
  };
}

const dock = `<div class="composer-dock">
  <div class="compose-status" role="status"></div>
  <details hidden><summary></summary><div class="compose-list"></div></details>
  <div class="compose-row compose-list compose-chips"></div>
  <div class="compose-row compose-options" hidden>
    <input type="datetime-local" aria-label="Delivery time (local time)">
    <button type="button">Clear time</button>
  </div>
  <div class="compose-help" role="status" hidden></div>
  <div class="compose-voice-hint" role="status"></div>
  <div id="compose-modes" class="compose-mode-menu" role="menu" aria-label="When busy" popover>
    ${Object.entries(modes).map(([value, [name, path]]) => `
      <button type="button" role="menuitemradio" tabindex="-1" value="${value}">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="${path}"/></svg>${name}</button>`).join('')}
  </div>
  <div class="compose-row compose-main">
    <input type="file" multiple hidden>
    ${icon('Attach files', 'M21 11l-9 9a6 6 0 0 1-8.5-8.5l9-9a4 4 0 0 1 5.7 5.7l-9 9a2 2 0 0 1-2.8-2.8L15 6', 'compose-add')}
    ${icon('When busy', modes.queue[1], 'compose-mode')}
    <textarea rows="1" placeholder="Message" aria-label="Message"></textarea>
    <div class="compose-recording" hidden>
      <time role="timer"></time><canvas width="240" height="48" aria-hidden="true"></canvas>
      ${icon('Pause', 'M8 5v14M16 5v14', 'compose-pause')}
      ${icon('Cancel', 'M6 6l12 12M18 6 6 18', 'compose-cancel')}
    </div>
    ${icon('Record voice message', 'M9 5a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0ZM5 10v1a7 7 0 0 0 14 0v-1M12 18v4M9 22h6', 'compose-mic')}
    ${icon('Send', 'M12 20V4M5 11l7-7 7 7', 'compose-primary')}
  </div>
</div>`;

const blank = () => ({ text: '', files: [] });

export function mountComposer(root, ctx) {
  root.innerHTML = dock;
  const $ = selector => root.querySelector(selector);
  const input = $('textarea'), help = $('.compose-help');
  const mode = $('.compose-mode');
  const menu = $('.compose-mode-menu');
  const identity = ctx.identity ?? ctx.state.identity;
  const modeKey = `bridge.delivery:${identity}`;
  mode.value = 'queue';
  try {
    const saved = localStorage.getItem(modeKey);
    if (Object.hasOwn(modes, saved)) mode.value = saved;
  } catch { /* Storage may be unavailable. */ }
  function chooseMode(value) {
    mode.value = value;
    try { localStorage.setItem(modeKey, value); } catch { /* Keep the in-memory choice. */ }
    controls();
  }
  const updateMode = deliveryMenu(mode, menu, chooseMode);
  const when = $('[type=datetime-local]'), picker = $('[type=file]'), send = $('.compose-primary');
  const details = $('details'), status = $('.compose-status'), chips = $('.compose-chips');
  const storageError = () => {
    if (disposed) return;
    ctx.notify('Local storage failed. Check the outbox before resending.', true);
  };
  let disposed = false, box, current, activeId, recording;
  const ready = openOutbox(identity).then(store => {
    if (disposed) return store.close();
    box = store;
  }).catch(storageError);
  const session = () => ctx.composerTarget?.key ?? ctx.state.current?.id ?? null;
  const locked = () => !ctx.composerTarget && (ctx.state.current?.writable === false || ctx.state.current?.closed);
  const isBusy = () => !!ctx.state.activity.sessions[current.route ? current.route.session : current.id]?.running;
  function controls() {
    const disabled = !current.draft || current.pending || locked();
    input.disabled = when.disabled = !!disabled;
    $('.compose-add').disabled = !!disabled;
    $('.compose-mic').disabled = !!disabled || !!current.route?.voiceBusy;
    send.disabled = !!disabled || !!recording || !(input.value.trim() || current.draft.files.length);
    const busy = isBusy();
    updateMode();
    help.hidden = input.value !== '/' || !!ctx.palette;
    help.textContent = (current.route ? '/quickvoice' : '/quickvoice · /schedule') + (busy ? ' · /queue · /steer · /interrupt' : '');
    if (box) status.textContent = locked() ? 'This chat is read-only.'
      : !ctx.state.online && current.route ? 'Offline. Draft saved locally.'
      : !ctx.state.online ? 'Offline. Messages will wait in the outbox.' : '';
    send.title = busy ? mode.value : 'Send';
  }

  function renderDraft() {
    const draft = current.draft ?? blank();
    input.value = draft.text;
    when.value = draft.when ?? '';
    when.parentElement.hidden = draft.when == null;
    chips.replaceChildren();
    function chip(text, remove) {
      const row = document.createElement('div');
      row.className = 'compose-chip';
      const label = document.createElement('span');
      label.textContent = text;
      const clear = button('×', () => {
        if (current.pending || locked()) return;
        remove();
        save();
        renderDraft();
      });
      clear.setAttribute('aria-label', `Remove ${text}`);
      row.append(label, clear);
      chips.append(row);
    }
    if (draft.replyTo) chip(`Reply to ${draft.replyTo}`, () => delete draft.replyTo);
    for (const attachment of draft.files) {
      chip(attachment.file.name, () => { draft.files = draft.files.filter(item => item !== attachment); });
    }
    controls();
  }
  function save() {
    const { draft, id } = current;
    const empty = !draft.text && !draft.files.length && !draft.replyTo && !draft.when;
    return box.save(id, empty ? null : draft).catch(storageError);
  }
  function switchChat() {
    recording?.stop('cancel');
    menu.hidePopover();
    const target = current = { id: session(), route: ctx.composerTarget };
    renderDraft();
    target.loaded = ready.then(async () => {
      if (disposed || current !== target || !box) return;
      const draft = await box.load(target.id);
      if (disposed || current !== target) return;
      target.draft = draft ?? blank();
      renderDraft();
    }).catch(storageError);
  }
  async function edit(change, focus = false) {
    const target = current;
    await target.loaded;
    await target.pending?.catch(() => {});
    if (disposed || target !== current || !target.draft || locked()) return;
    change(target.draft);
    renderDraft();
    if (focus) input.focus();
    await save();
  }
  ctx.compose = text => edit(draft => { draft.text = text; }, true);
  ctx.reply = message => edit(draft => { draft.replyTo = message.id; }, true);
  ctx.attach = (file, voice = false) => edit(draft => { draft.files.push({ file, voice }); });
  input.oninput = () => {
    current.draft.text = input.value;
    controls();
    save();
  };
  when.oninput = () => { current.draft.when = when.value; save(); };
  $('.compose-options button').onclick = () => edit(draft => { delete draft.when; });
  $('.compose-add').onclick = () => picker.click();
  picker.onchange = () => {
    for (const file of picker.files) ctx.attach(file);
    picker.value = '';
  };
  const events = new AbortController();
  function listen(name, handler) { root.addEventListener(name, handler, { signal: events.signal }); }
  listen('dragover', event => {
    if (event.dataTransfer.types.includes('Files')) {
      event.preventDefault();
      root.classList.add('dragging');
    }
  });
  listen('dragleave', () => root.classList.remove('dragging'));
  for (const type of ['paste', 'drop']) listen(type, event => {
    root.classList.remove('dragging');
    const files = (event.dataTransfer ?? event.clipboardData).files;
    if (!files.length) return;
    event.preventDefault();
    for (const file of files) ctx.attach(file);
  });

  async function refreshOutbox(active = activeId) {
    activeId = active;
    const items = await box.list();
    if (disposed) return;
    const list = details.querySelector('.compose-list');
    list.replaceChildren();
    let waiting = false, review = false;
    for (const item of items) {
      const row = document.createElement('div');
      row.className = 'compose-row';
      const label = document.createElement('span');
      const busy = item.id === activeId && ['uploading', 'sending'].includes(item.status);
      const uncertain = ['uncertain', 'sending'].includes(item.status) && !busy;
      const chat = ctx.state.sessions.find(s => s.id === item.session)?.title ?? item.session ?? 'New chat';
      const state = uncertain ? 'Delivery uncertain. Check chat first.' : item.status;
      const preview = item.text.slice(0, 100) || item.files[0]?.file.name;
      label.textContent = `${chat}: ${state} · ${preview}`;
      row.append(label);
      async function resolve(action) {
        try {
          await box.resolve(item, action);
          await ctx.flush();
        } catch { storageError(); }
      }
      if (!busy && item.status !== 'queued') {
        review = true;
        const retry = button(expired(item) ? 'Send now' : 'Retry', () => {
          if (!uncertain) return resolve('retry');
          retry.textContent = 'Send again anyway';
          retry.onclick = () => resolve('retry');
        });
        row.append(retry);
      }
      if (!busy) {
        waiting = true;
        row.append(button('Discard', () => resolve('discard')));
      }
      list.append(row);
    }
    // A single in-flight online delivery needs no outbox controls.
    details.hidden = !items.length || (ctx.state.online && !waiting);
    $('summary').textContent = `Outbox (${items.length})${review ? ' · Review needed' : ''}`;
  }
  function notifyVoice(item) {
    if (item.files.some(file => file.voice)) {
      Promise.resolve().then(() => ctx.onVoiceSent?.()).catch(() => {
        if (!disposed) ctx.notify('Voice accepted. Device notification failed.', true);
      });
    }
  }
  ctx.flush = async () => {
    await ready;
    if (disposed || !box) return;
    // A previous drain can still be waiting for an upload or receipt.
    if (activeId) await refreshOutbox().catch(storageError);
    if (disposed) return;
    // A voice upload can outlast the turn selected in the composer.
    const { id } = current;
    const started = ctx.state.activity.sessions[id]?.started;
    const dispatch = payload => {
      const work = ctx.state.activity.sessions[payload.session];
      if (!payload.at && (!work?.running || (payload.session === id && work.started !== started))) {
        payload.mode = 'queue';
      }
      return ctx.send(payload);
    };
    await box.flush({ state: ctx.state, api: ctx.api, send: dispatch }, refreshOutbox, (receipt, item) => {
      if (disposed) return;
      if (!receipt.warning && receipt.status === 'scheduled') ctx.notify('Scheduled');
      notifyVoice(item);
    }).catch(storageError);
  };
  // Coordinator requests must never enter the Chats outbox, even offline.
  async function sendToRoute(route, draft, mode) {
    try {
      const sent = await route.send({ text: draft.text.trim(), files: draft.files, mode, requestId: crypto.randomUUID() });
      if (sent && !disposed) notifyVoice(draft);
      return sent;
    } catch (error) {
      if (!disposed) ctx.notify(error.message || 'Could not send to Coordinator.', true);
      return false;
    }
  }
  async function submit() {
    if (send.disabled) return;
    const target = current;
    const { draft, id } = target;
    const text = draft.text.trim();
    const local = /^\/(quickvoice|schedule|queue|steer|interrupt)(?:\s+([\s\S]*))?$/.exec(text);
    const busy = isBusy();
    let outgoing = draft, delivery = busy ? mode.value : 'queue';
    if (local) {
      const [, name, message = ''] = local;
      if (target.route && name === 'schedule') return ctx.notify('Scheduling is available in Chats.', true);
      if (name === 'schedule' || name === 'quickvoice') {
        draft.text = message;
        if (name === 'schedule') draft.when ??= '';
        renderDraft();
        save();
        if (name === 'quickvoice') return ctx.quickVoice();
        return when.focus();
      }
      if (!message) {
        chooseMode(name);
        draft.text = '';
        renderDraft();
        save();
        input.focus();
        return;
      }
      if (!busy) return ctx.notify('This chat is not busy.', true);
      outgoing = { ...draft, text: message };
      delivery = name;
    }
    if (draft.files.length > 16) return ctx.notify('Attach at most 16 files per message.', true);
    if (draft.text.length > 65536) return ctx.notify('Split the message into shorter parts.', true);
    const at = draft.when ? new Date(draft.when).getTime() / 1000 : undefined;
    if (draft.when && !(at > Date.now() / 1000)) return ctx.notify('Select a future time.', true);
    const command = !local && text.startsWith('/');
    if (command && !ctx.state.online) return ctx.notify('Commands require a connection.', true);
    if (command && (draft.files.length || draft.replyTo || at)) {
      return ctx.notify('Remove attachments, replies and scheduling before running a command.', true);
    }
    const destination = target.route ? target.route.session : id;
    if (command && target.route && !destination) return ctx.notify('Send a Coordinator message first.', true);
    target.pending = command ? ctx.action({ session: destination, action: 'command', text })
      : target.route ? sendToRoute(target.route, outgoing, delivery)
      : box.enqueue(id, outgoing, delivery, at);
    controls();
    try {
      const result = await target.pending;
      if (disposed) return;
      if (!command && target.route && !result) return;
      if (command || target.route) {
        if (command) ctx.notify(result?.text || 'Command received.');
        if (current === target) await box.save(id, null);
      }
      if (current === target && !disposed) {
        target.draft = blank();
        renderDraft();
      }
      ctx.flush();
    } catch (error) {
      if (command && !disposed) ctx.notify(error?.uncertain
        ? 'Command delivery uncertain. Check before repeating.' : 'Command failed.', true);
      else storageError();
    } finally {
      target.pending = null;
      if (!disposed && current === target) {
        controls();
        if (target.route && document.activeElement === document.body) input.focus();
      }
    }
  }
  send.onclick = submit;
  input.onkeydown = event => {
    if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      submit();
    }
  };
  const mic = $('.compose-mic'), meter = $('.compose-recording');
  const modelPicker = document.getElementById('model-effort');
  if (modelPicker) mic.before(modelPicker);
  ctx.quickVoice = () => startRecording('quick');
  async function startRecording(source) {
    if (disposed || recording || current.route?.voiceBusy || locked() || current.pending) return;
    const target = current;
    let delay = 0;
    if (source === 'quick') {
      await ready;
      if (disposed || current !== target || recording || !box) return;
      let seconds;
      try { seconds = await box.silence(); }
      catch { return storageError(); }
      if (disposed || current !== target || recording || current.route?.voiceBusy || locked() || current.pending) return;
      delay = Number.isInteger(seconds) && seconds >= 1 && seconds <= 30 ? seconds : 3;
    }
    const note = capture(meter, $('.compose-voice-hint'), delay, async (outcome, file) => {
      if (disposed || recording !== note) return;
      recording = null;
      target.route?.recording(false);
      mic.setAttribute('aria-label', mic.title = 'Record voice message');
      controls();
      if (outcome === 'error') return ctx.notify('Could not record. Check microphone permission.', true);
      if (!file || current !== target || locked()) return;
      if (outcome === 'stage') return ctx.attach(file, true);
      await ready;
      if (disposed || !box || current !== target) return;
      try {
        // Sending a recording must not submit or clear the existing draft.
        const delivery = isBusy() ? mode.value : 'queue';
        if (target.route) {
          target.pending = sendToRoute(target.route, { text: '', files: [{ file, voice: true }] }, delivery);
          controls();
          await target.pending;
          target.pending = null;
          if (!disposed && current === target) controls();
          return;
        }
        await box.enqueue(target.id, { text: '', files: [{ file, voice: true }] }, delivery, undefined, false);
        if (!disposed) ctx.flush();
      } catch { storageError(); }
    });
    note.source = source;
    recording = note;
    target.route?.recording(true);
    mic.setAttribute('aria-label', mic.title = source === 'click' ? 'Send voice message' : 'Send now');
    controls();
    await note.start();
  }
  ctx.record = async start => {
    if (start) return startRecording('shortcut');
    if (recording?.source === 'shortcut') recording.stop('stage');
  };
  const cancel = () => recording?.stop('cancel');
  $('.compose-cancel').onclick = cancel;
  mic.onclick = () => {
    if (!recording) return startRecording('click');
    recording.stop('send');
  };
  mic.onkeydown = event => {
    if (event.repeat && event.key === 'Enter') event.preventDefault();
  };
  listen('keydown', event => { if (event.key === 'Escape') cancel(); });
  const interrupted = () => recording?.stop('stage');
  window.addEventListener('pagehide', interrupted, { signal: events.signal });
  document.addEventListener('visibilitychange', () => { if (document.hidden) interrupted(); }, { signal: events.signal });

  const unsubscribe = ctx.subscribe((_, reason) => {
    if (session() !== current.id) switchChat();
    else if (reason !== 'delta') controls();
    if (reason === 'connection') ctx.flush();
  });
  switchChat();
  ctx.flush();
  return () => {
    disposed = true;
    cancel();
    unsubscribe();
    events.abort();
    box?.close();
    // Keep the workspace-owned button available for the next connection.
    if (modelPicker) {
      modelPicker.hidden = true;
      root.before(modelPicker);
    }
    root.replaceChildren();
  };
}

// Every bar measures part of the same live audio frame. Retain only a short
// release envelope so each bar falls back to zero without scrolling history.
function liveMeter(pen, samples) {
  const { width, height } = pen.canvas;
  const levels = new Float32Array(16);
  const stride = samples.length / levels.length, step = width / levels.length;
  pen.fillStyle = getComputedStyle(pen.canvas).color;
  return analyser => {
    if (analyser) analyser.getFloatTimeDomainData(samples);
    else samples.fill(0);
    pen.clearRect(0, 0, width, height);
    let total = 0;
    for (let i = 0; i < levels.length; i++) {
      let energy = 0;
      for (let j = i * stride; j < (i + 1) * stride; j++) energy += samples[j] * samples[j];
      total += energy;
      const rms = Math.sqrt(energy / stride);
      const level = Math.max(levels[i] * .65, Math.min(height, (rms - .005) * 300));
      levels[i] = level < 1 ? 0 : level;
      if (levels[i]) pen.fillRect(i * step + 2, (height - level) / 2, step - 4, level);
    }
    return Math.sqrt(total / samples.length);
  };
}

// The recording owns its resources, including a permission request that
// may complete after the user releases the button or leaves this chat.
function capture(meter, label, delay, complete) {
  const time = meter.querySelector('time');
  const canvas = meter.querySelector('canvas'), pen = canvas.getContext('2d');
  const pause = meter.querySelector('.compose-pause');
  function pauseIcon(paused) {
    pause.setAttribute('aria-label', pause.title = paused ? 'Resume' : 'Pause');
    pause.querySelector('path').setAttribute('d', paused ? 'M7 4l12 8-12 8Z' : 'M8 5v14M16 5v14');
  }
  const chunks = [];
  let stream, recorder, context, timer, outcome;
  function release() {
    clearInterval(timer);
    stream?.getTracks().forEach(track => track.stop());
    context?.close().catch(() => {});
    context = null;
  }
  function finish() {
    release();
    pause.onclick = null;
    label.textContent = '';
    meter.hidden = true;
    if (outcome === 'cancel') return complete('cancel');
    if (!chunks.length) return complete('error');
    if (!outcome || outcome === 'error') outcome = 'stage';
    const type = recorder.mimeType || chunks[0].type;
    const extension = type.includes('mp4') ? 'm4a' : type.includes('ogg') ? 'ogg' : 'webm';
    return complete(outcome, new File(chunks, `voice-${Date.now()}.${extension}`, { type }));
  }
  function stop(reason) {
    if (outcome || (reason === 'send' && !recorder)) return;
    outcome = reason;
    if (!recorder || recorder.state === 'inactive') return finish();
    recorder.stop();
    release();
  }
  async function start() {
    meter.hidden = false;
    pause.disabled = true;
    pauseIcon(false);
    label.textContent = 'Starting microphone…';
    time.textContent = '00:00';
    pen.clearRect(0, 0, canvas.width, canvas.height);
    try {
      context = new AudioContext();
      context.resume().catch(() => {});
      stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      if (outcome) return release();
      const analyser = context.createAnalyser();
      analyser.fftSize = 2048;
      context.createMediaStreamSource(stream).connect(analyser);
      const draw = liveMeter(pen, new Float32Array(analyser.fftSize));
      recorder = new MediaRecorder(stream);
      recorder.ondataavailable = event => { if (event.data.size) chunks.push(event.data); };
      recorder.onerror = () => stop('error');
      recorder.onstop = finish;
      recorder.start(1000);
      let startTime = performance.now(), pausedAt;
      let shouldSend = speechGate(delay);
      label.textContent = delay ? `Auto-send after ${delay} s of silence` : '';
      pause.disabled = false;
      pause.onclick = () => {
        if (outcome || recorder.state === 'inactive') return;
        if (recorder.state === 'recording') {
          recorder.pause();
          pausedAt = performance.now();
          pauseIcon(true);
        } else {
          recorder.resume();
          startTime += performance.now() - pausedAt;
          shouldSend = speechGate(delay);
          pauseIcon(false);
        }
      };
      let displayed = 0;
      timer = setInterval(() => {
        const active = recorder.state === 'recording';
        const live = active && context.state === 'running';
        const rms = draw(live ? analyser : null);
        if (!active) return;
        const elapsed = performance.now() - startTime;
        const seconds = Math.floor(elapsed / 1000);
        if (seconds !== displayed) {
          displayed = seconds;
          time.textContent = [Math.floor(seconds / 60), seconds % 60].map(n => String(n).padStart(2, '0')).join(':');
        }
        if (live && delay && shouldSend(elapsed, rms)) stop('send');
      }, 33);
      navigator.vibrate?.(35);
    } catch { stop('error'); }
  }
  return { start, stop };
}