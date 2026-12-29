import { workspaceLink } from './client.js';
import { renderRich } from './rich.js';

const acknowledgements = new Map([
  ['queued', {emoji:'🕓', label:'Message queued'}],
  ['processing', {emoji:'👀', label:'Hermes received your message and is processing it'}],
  ['completed', {emoji:'✅', label:'Hermes completed your request'}],
  ['failed', {emoji:'❌', label:'Request failed'}],
]);

function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text != null) node.textContent = text;
  return node;
}

function displayMessage(message) {
  if (message.role !== 'user' || !message.text) return message;
  const prefix = message.speaker && `[${message.speaker}]`;
  if (!prefix || !message.text.startsWith(prefix)) return message;
  const rest = message.text.slice(prefix.length);
  const text = /^(?: |\r?\n)[\s\S]*\S/.test(rest) ? rest.replace(/^(?: |\r?\n)/, '') : message.text;
  return text === message.text ? message : {...message, text};
}

function messageText(message) {
  return [message.text, ...(message.files || []).map(file =>
    [file.name, file.transcript].filter(Boolean).join(': '))].filter(Boolean).join('\n');
}

function unreadReply(messages, {firstUnreadId, readId, unread}) {
  const incoming = message => message.role === 'assistant' &&
    (message.text?.trim() || message.files?.length);
  const marked = messages.find(message => message.id === firstUnreadId && incoming(message));
  if (marked) return marked;
  const read = messages.findIndex(message => message.id === readId);
  if (read >= 0) {
    const next = messages.find((message, index) => index > read && incoming(message));
    if (next) return next;
  }
  const replies = messages.filter(incoming);
  return Number.isInteger(unread) ? replies.at(-unread) : replies[0];
}

function previewKind(type) {
  if (type === 'application/pdf') return 'pdf';
  if (/^application\/vnd\.openxmlformats-officedocument\.(wordprocessingml\.document|spreadsheetml\.sheet|presentationml\.presentation)$/.test(type)) return 'office';
  if (/^image\/(png|gif|jpeg|webp)$/.test(type)) return 'img';
  if (/^audio\/(webm|ogg|wav|mpeg|mp4|flac)(;|$)/i.test(type)) return 'audio';
  if (/^video\/(webm|mp4)$/.test(type)) return 'video';
  if (/^(text\/(plain|csv|markdown|tab-separated-values)|application\/json)$/.test(type)) return 'text';
  return null;
}

function playbackSpeed() {
  const select = element('select');
  select.setAttribute('aria-label', 'Playback speed');
  for (const rate of [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2]) {
    select.add(new Option(`${rate}×`, String(rate), rate === 1, rate === 1));
  }
  return select;
}

function audioTime(value) {
  const seconds = Math.floor(value);
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}

async function waveform(blob) {
  // Downsample for display only. Playback keeps the original, full-quality blob.
  const decoder = new OfflineAudioContext(1, 1, 8000);
  const buffer = await decoder.decodeAudioData(await blob.arrayBuffer());
  const peaks = new Float32Array(43);
  for (let channel = 0; channel < buffer.numberOfChannels; channel++) {
    const data = buffer.getChannelData(channel);
    for (let bin = 0; bin < peaks.length; bin++) {
      const end = Math.floor((bin + 1) * data.length / peaks.length);
      for (let i = Math.floor(bin * data.length / peaks.length); i < end; i++) {
        peaks[bin] = Math.max(peaks[bin], Math.abs(data[i]));
      }
    }
  }
  const max = Math.max(...peaks) || 1;
  const bars = Array.from(peaks, peak => {
    const bar = element('i');
    bar.style.height = `${3 + Math.round(24 * peak / max)}px`;
    return bar;
  });
  return {bars, seconds: buffer.duration};
}

function audioPlayer(card, file, download) {
  const bar = element('div', 'turn-audio');
  bar.setAttribute('role', 'group');
  bar.setAttribute('aria-label', file.name || 'Audio');
  const play = element('button', 'turn-play', 'Play audio');
  play.type = 'button';
  const track = element('div', 'turn-wave');
  const seek = element('input');
  seek.type = 'range';
  seek.step = '0.1';
  seek.value = '0';
  seek.disabled = true;
  seek.setAttribute('aria-label', 'Seek audio');
  track.append(seek);
  const duration = element('span', 'turn-duration', '--:--');
  const speed = playbackSpeed();
  const status = element('div', 'turn-audio-status');
  status.setAttribute('role', 'status');
  bar.append(play, track, duration, speed);
  card.append(bar, status);

  let media;
  let decodedSeconds;
  let bars = [];
  function update() {
    if (!media) return;
    // Some recorder WebMs report Infinity until playback reaches the end.
    const seconds = Number.isFinite(media.duration) ? media.duration : decodedSeconds;
    if (!seconds) return;
    const progress = Math.min(1, media.currentTime / seconds);
    if (seek.disabled || seek.max !== String(seconds)) {
      seek.disabled = false;
      seek.max = String(seconds);
      duration.textContent = audioTime(seconds);
    }
    seek.value = String(media.currentTime);
    seek.setAttribute('aria-valuetext', `${audioTime(media.currentTime)} of ${duration.textContent}`);
    track.style.setProperty('--progress', `${progress * 100}%`);
    bars.forEach((bar, i) => bar.classList.toggle('played', i < progress * bars.length));
  }
  seek.oninput = () => {
    media.currentTime = seek.valueAsNumber;
    update();
  };
  function clear() {
    if (!media) return;
    media.pause();
    URL.revokeObjectURL(media.src);
    media.removeAttribute('src');
    media.load();
    media.remove();
    media = null;
    decodedSeconds = null;
    bars = [];
    track.replaceChildren(seek);
    track.style.removeProperty('--progress');
    seek.disabled = true;
    seek.value = '0';
    seek.removeAttribute('aria-valuetext');
    duration.textContent = '--:--';
    play.textContent = 'Play audio';
    play.classList.remove('playing');
  }
  function unavailable() {
    clear();
    status.textContent = 'Audio unavailable.';
  }
  function applySpeed() {
    if (media) media.defaultPlaybackRate = media.playbackRate = Number(speed.value);
  }
  speed.onchange = applySpeed;
  play.onclick = async () => {
    if (play.hasAttribute('aria-busy')) return;
    if (!media) {
      play.setAttribute('aria-busy', 'true');
      status.textContent = '';
      try {
        const blob = await download(file.id);
        if (!card.isConnected) return;
        media = element('audio');
        media.src = URL.createObjectURL(blob.slice(0, blob.size, file.type));
        applySpeed();
        bar.append(media);
        media.ondurationchange = media.ontimeupdate = update;
        // Don't decode large attachments into PCM in memory. A plain seek track
        // also works when this browser can play a codec but Web Audio can't.
        if (blob.size <= 16 * 1024 * 1024) {
          const source = media;
          waveform(blob).then(result => {
            if (media !== source) return;
            decodedSeconds = result.seconds;
            bars = result.bars;
            track.append(...bars);
            update();
          }).catch(() => {});
        }
        media.onerror = event => { if (event.target === media) unavailable(); };
        media.onplay = media.onpause = media.onended = event => {
          if (event.target !== media) return;
          const playing = !media.paused && !media.ended;
          play.textContent = playing ? 'Pause audio' : 'Play audio';
          play.classList.toggle('playing', playing);
        };
      } catch {
        unavailable();
        return;
      } finally {
        play.removeAttribute('aria-busy');
      }
    }
    // A browser can require a second gesture after the asynchronous download.
    if (media.paused) media.play().catch(() => {});
    else media.pause();
  };
  return clear;
}

function messageMenu(node, menu) {
  const trigger = element('button', 'turn-button turn-trigger', '⋯');
  trigger.type = 'button';
  trigger.title = 'Message actions';
  trigger.setAttribute('aria-label', trigger.title);
  trigger.setAttribute('aria-haspopup', 'menu');
  trigger.setAttribute('aria-expanded', 'false');
  menu.popover = 'auto';
  menu.setAttribute('role', 'menu');
  menu.setAttribute('aria-label', trigger.title);
  for (const item of menu.querySelectorAll('button')) {
    item.setAttribute('role', 'menuitem');
    item.tabIndex = -1;
  }
  const items = () => [...menu.querySelectorAll('button:not([hidden]):enabled')];
  function open(event, last = false) {
    const rect = trigger.getBoundingClientRect();
    menu.showPopover();
    const x = event?.clientX ?? rect.right - menu.offsetWidth;
    const y = event?.clientY ?? rect.bottom;
    menu.style.left = `${Math.max(4, Math.min(x, innerWidth - menu.offsetWidth - 4))}px`;
    menu.style.top = `${Math.max(4, Math.min(y, innerHeight - menu.offsetHeight - 4))}px`;
    items().at(last ? -1 : 0)?.focus({preventScroll:true});
  }
  function close() {
    menu.hidePopover();
    trigger.focus({preventScroll:true});
  }
  menu.onbeforetoggle = event => trigger.setAttribute('aria-expanded', String(event.newState === 'open'));
  trigger.popoverTargetElement = menu;
  trigger.onclick = event => {
    event.preventDefault();
    if (menu.matches(':popover-open')) close();
    else open();
  };
  trigger.onkeydown = event => {
    if (!['ArrowDown', 'ArrowUp'].includes(event.key)) return;
    event.preventDefault();
    open(null, event.key === 'ArrowUp');
  };
  const canOpen = event => !event.defaultPrevented && getSelection().isCollapsed &&
    !event.target.closest('a, button, input, select, textarea, audio, video, img, [contenteditable], [role=menu]');
  let origin, timer, held = false;
  function cancelPress() {
    clearTimeout(timer);
    origin = null;
  }
  node.oncontextmenu = event => {
    if (!canOpen(event)) return;
    event.preventDefault();
    if (origin) {
      held = true;
      cancelPress();
    }
    if (!held || !menu.matches(':popover-open')) open(event);
  };
  if (!window.bridgeHost) {
    node.onpointerdown = event => {
      cancelPress();
      held = false;
      if (event.pointerType !== 'touch' || !event.isPrimary || !canOpen(event) || event.target.closest('label, summary')) return;
      origin = event;
      timer = setTimeout(() => {
        if (node.isConnected && canOpen(event)) {
          held = true;
          open(event);
        }
        cancelPress();
      }, 500);
    };
    node.onpointermove = event => {
      if (origin && Math.hypot(event.clientX - origin.clientX, event.clientY - origin.clientY) > 10) cancelPress();
    };
    node.onpointerup = node.onpointercancel = node.onpointerleave = cancelPress;
    // The compatibility click would immediately dismiss the popover.
    node.addEventListener('touchend', event => {
      if (held && event.cancelable) event.preventDefault();
    }, {passive:false});
  }
  // Close before actions like Reply move focus to the composer.
  menu.addEventListener('click', event => {
    if (event.target.closest('button') && menu.matches(':popover-open')) close();
  }, true);
  menu.onkeydown = event => {
    const { key } = event;
    if (key === 'Tab') return close();
    if (!['Escape', 'ArrowUp', 'ArrowDown', 'Home', 'End'].includes(key)) return;
    event.preventDefault();
    event.stopPropagation();
    if (key === 'Escape') return close();
    const buttons = items();
    const next = buttons.indexOf(event.target) + (key === 'ArrowUp' ? -1 : 1);
    buttons.at(key === 'Home' ? 0 : key === 'End' ? -1 : next % buttons.length)?.focus();
  };
  return trigger;
}

export function mountTranscript(root, ctx) {
  function button(label, action, error = 'Could not complete that action.') {
    const node = element('button', 'turn-button', label);
    node.type = 'button';
    node.onclick = async () => {
      node.disabled = true;
      try { await action(node); }
      catch { if (node.isConnected) ctx.notify(error, true); }
      finally { node.disabled = false; }
    };
    return node;
  }

  function filePreview(card, title, file, kind) {
    title.append(element('bdi', '', file.name));
    if (Number.isFinite(file.size)) title.append(element('small', '', `${file.size.toLocaleString()} bytes`));
    const preview = element('div', 'turn-preview');
    let url;
    function clear() {
      preview.querySelector('video')?.pause();
      preview.replaceChildren();
      if (url) URL.revokeObjectURL(url);
      url = null;
    }
    function showText(text, truncated) {
      preview.append(element('pre', '', text));
      if (truncated) preview.append('Preview shortened. Download to read the full file.');
    }
    async function showPage(page, current) {
      const result = await ctx.api.get('/preview', {id: file.id, page});
      if (!card.isConnected || (current && !preview.contains(current))) return;
      if (kind === 'office') {
        if (typeof result.text !== 'string') throw Error();
        return showText(result.text || 'No text to preview.', result.truncated);
      }
      if (typeof result.image !== 'string' || !result.image.startsWith('data:image/png;base64,iVBORw0KGgo')) throw Error();
      const image = element('img', 'turn-page');
      image.src = result.image;
      image.alt = `${file.name}, page ${page}`;
      const controls = element('div', 'turn-pages');
      const previous = button('Previous', () => move(-1), 'Could not load the previous page.');
      const next = button('Next', () => move(1), 'The next page is unavailable.');
      previous.disabled = page === 1;
      async function move(step) {
        previous.disabled = next.disabled = true;
        try { await showPage(page + step, controls); }
        finally { previous.disabled = page === 1; next.disabled = false; }
      }
      const label = element('span', '', `Page ${page}`);
      label.setAttribute('role', 'status');
      controls.append(previous, label, next);
      preview.replaceChildren(controls, image);
    }
    if (kind) title.append(button('Preview', async toggle => {
      if (preview.hasChildNodes()) {
        clear();
        toggle.textContent = 'Preview';
        return;
      }
      if (kind === 'pdf' || kind === 'office') {
        await showPage(1);
        if (card.isConnected) toggle.textContent = 'Hide preview';
        return;
      }
      const blob = await ctx.api.download(file.id);
      if (!card.isConnected) return;
      if (kind === 'text') {
        const limit = 64 * 1024;
        const text = await blob.slice(0, limit).text();
        if (!card.isConnected) return;
        showText(text, blob.size > limit);
      } else {
        const media = element(kind);
        url = URL.createObjectURL(blob.slice(0, blob.size, file.type));
        media.src = url;
        media.onerror = () => {
          if (preview.contains(media)) preview.append('Preview unavailable. Download to open the file.');
        };
        preview.append(media);
        if (kind === 'img') media.alt = file.name;
        else {
          media.controls = true;
          media.preload = 'metadata';
          media.setAttribute('aria-label', file.name || 'Video');
          const label = element('label', '', 'Speed ');
          const speed = playbackSpeed();
          speed.onchange = () => { media.playbackRate = Number(speed.value); };
          label.append(speed);
          preview.append(label);
        }
      }
      toggle.textContent = 'Hide preview';
    }, 'Could not preview the file.'));
    card.append(title, preview);
    return clear;
  }

  function attachment(parent, file) {
    const kind = previewKind(file.type);
    const card = element('div', 'turn-file');
    let actions = card;
    let dispose = () => {};
    if (kind === 'audio') {
      card.classList.add('turn-voice');
      if (file.id) dispose = audioPlayer(card, file, id => ctx.api.download(id));
      else card.append('Audio unavailable.');
    } else {
      actions = element('div', 'turn-file-title');
      dispose = filePreview(card, actions, file, kind);
    }
    if (file.id) actions.append(button('Download', async () => {
      const blob = await ctx.api.download(file.id);
      if (card.isConnected) await ctx.download(blob, file.name);
    }, 'Could not download the file.'));
    if (file.transcript) {
      const caption = element('div', 'turn-caption');
      caption.append(element('b', '', 'Transcript'), file.transcript);
      card.append(caption);
    }
    parent.append(card);
    return dispose;
  }

  const list = element('div', 'turns');
  const live = element('div', 'live-turn');
  const liveContent = element('div', 'live-content');
  live.append(element('div', 'turn-info', 'Hermes'), liveContent);
  live.setAttribute('aria-label', 'Hermes is replying');
  const older = button('Load older messages', () => ctx.loadOlder(), 'Could not load older messages.');
  const unread = element('div', 'turn-unread', 'First unread');
  let firstPage = true;
  let pending;
  const selection = element('div', 'turn-selection');
  const count = element('span');
  const selected = new Set();
  const copy = text => navigator.clipboard.writeText(text);
  function selectionText() {
    return ctx.state.messages.filter(m => selected.has(m.id)).map(m =>
      `${m.role === 'user' ? 'You' : 'Hermes'}: ${messageText(displayMessage(m))}`).join('\n\n');
  }
  function updateSelection() {
    const label = `${selected.size} selected`;
    if (count.textContent === label) return;
    // The sticky toolbar still occupies space in normal flow and may wrap.
    const top = list.getBoundingClientRect().top;
    selection.hidden = !selected.size;
    count.textContent = label;
    root.scrollTop += list.getBoundingClientRect().top - top;
  }
  selection.append(count,
    button('Copy selected', () => copy(selectionText()), 'Could not copy the selection.'),
    button('Export selected', () => ctx.download(
      new Blob([selectionText()], {type: 'text/plain;charset=utf-8'}), 'messages.txt')),
    button('Clear selection', () => {
      selected.clear();
      for (const row of rows.values()) row.check.checked = false;
      updateSelection();
    }));
  const bookmarks = element('select', 'turn-bookmarks');
  bookmarks.setAttribute('aria-label', 'Jump to bookmark');
  bookmarks.onchange = async () => {
    const id = bookmarks.value;
    bookmarks.selectedIndex = 0;
    if (!id) return;
    try { await ctx.open(session, id); }
    catch { ctx.notify('Could not open the bookmark.', true); }
  };
  function updateBookmarks(ids) {
    bookmarks.hidden = !ids?.length;
    bookmarks.replaceChildren(new Option('Jump to bookmark', ''));
    ids?.forEach((id, index) => {
      const text = rows.get(id)?.text.slice(0, 60);
      bookmarks.add(new Option(text || `Bookmark ${index + 1}`, id));
    });
  }
  root.replaceChildren(selection, older, list, live, bookmarks);
  const rows = new Map();
  let session;

  async function external(event) {
    const link = event.target.closest('a[href]');
    if (!link || event.defaultPrevented) return;
    event.preventDefault();
    const href = link.getAttribute('href');
    if (event.button > 1 || !/^https?:\/\//i.test(href)) return;
    try {
      const url = new URL(href);
      if (!url.username && !url.password) await ctx.external(url.href);
    } catch { ctx.notify('Could not open this link.', true); }
  }
  root.addEventListener('click', external);
  root.addEventListener('auxclick', external);

  function createRow(message, key) {
    const node = element('article', `turn ${message.role}`);
    node.dataset.id = message.id;
    const author = message.role === 'user' ? 'You' : 'Hermes';
    const header = element('div', 'turn-info', author);
    const date = new Date(message.time * 1000);
    if (message.time != null && Number.isFinite(date.getTime())) {
      const time = element('time', '', date.toLocaleString([], {dateStyle:'medium', timeStyle:'short'}));
      time.dateTime = date.toISOString();
      header.append(time);
    }
    const { id } = message;
    const check = element('input');
    check.type = 'checkbox';
    check.checked = selected.has(id);
    check.setAttribute('aria-label', `Select message from ${author}`);
    check.onchange = () => {
      if (check.checked) selected.add(id);
      else selected.delete(id);
      updateSelection();
    };
    const select = element('label');
    select.title = 'Select for copying or export';
    select.append(check);
    header.append(select);
    const content = element('div', 'turn-content');
    node.append(header);
    if (message.role === 'assistant' && Array.isArray(message.toolCalls)) {
      const names = message.toolCalls.filter(name => typeof name === 'string' && /^[\w.:-]+$/.test(name));
      if (names.length) {
        const details = element('details', 'turn-tools');
        const list = element('ol');
        for (const name of names) list.append(element('li', '', name));
        details.append(element('summary', '', `${names.length} tool call${names.length === 1 ? '' : 's'}`), list);
        node.append(details);
      }
    }
    node.append(content);
    const cleanup = renderRich(content, message.text || '');
    const files = (message.files || []).map(file => attachment(node, file));
    const actions = element('div', 'turn-actions');
    const reply = button('Reply', () => ctx.reply(message));
    const bookmark = button('Bookmark', () => ctx.meta(session, {
      bookmark: { id, on: !ctx.state.current.bookmarks?.includes(id) },
    }));
    const toggle = button('Select message', () => check.click());
    const edit = button('Edit and resend', () => ctx.compose(message.text));
    const link = button('Copy link', () => copy(workspaceLink(ctx.api.origin, session, id)),
      'Could not copy the message link.');
    const reactions = element('div', 'turn-reactions');
    const emojis = ['👍', '❤️', '😂', '🎉', '👎'];
    for (const emoji of emojis) {
      reactions.append(button(emoji, target => ctx.meta(session, {
        reaction: { id, emoji, on: target.getAttribute('aria-pressed') !== 'true' },
      })));
    }
    const reacted = element('span', 'turn-reacted');
    let badge;
    actions.append(reply, button('Copy', () => copy(messageText(message)), 'Could not copy the message.'),
      toggle, bookmark, edit, link, button('Branch here', () => ctx.newBranch(id)), reactions);
    actions.addEventListener('beforetoggle', () => {
      toggle.textContent = check.checked ? 'Deselect message' : 'Select message';
    });
    header.append(messageMenu(node, actions));
    node.append(reacted, actions);
    return {
      node, key, check, text: messageText(message),
      update(current, acknowledgement) {
        reply.hidden = !current?.writable;
        edit.hidden = reply.hidden || message.role !== 'user' || !message.text;
        const marked = current?.bookmarks?.includes(id) ?? false;
        bookmark.textContent = marked ? 'Bookmarked' : 'Bookmark';
        bookmark.setAttribute('aria-pressed', String(marked));
        const status = message.role === 'user' && acknowledgements.get(acknowledgement);
        if (!status) {
          badge?.remove();
          badge = null;
        } else if (badge?.textContent !== status.emoji) {
          if (!badge) {
            badge = element('span', 'turn-acknowledgement');
            badge.setAttribute('role', 'img');
            select.before(badge);
          }
          badge.textContent = status.emoji;
          badge.title = status.label;
          badge.setAttribute('aria-label', status.label);
        }
        const active = current?.reactions?.[id];
        const mine = Array.isArray(active) ? active : [];
        reacted.textContent = mine.join(' ');
        for (const item of reactions.children) {
          item.setAttribute('aria-pressed', String(mine.includes(item.textContent)));
        }
      },
      remove() {
        cleanup();
        for (const clear of files) clear();
        node.remove();
      },
    };
  }

  function render(state, reason) {
    if (!['history', 'sessions', 'open', 'new', 'delta'].includes(reason)) return;
    const changed = session !== state.current?.id || reason === 'open' || reason === 'new';
    const follow = changed || root.scrollHeight - root.scrollTop - root.clientHeight <= 1;
    if (changed) {
      for (const row of rows.values()) row.remove();
      rows.clear();
      selected.clear();
      unread.remove();
      session = state.current?.id;
      firstPage = true;
      pending = null;
    }
    const anchor = reason === 'history' && list.firstElementChild;
    const top = anchor && anchor.getBoundingClientRect().top;
    if (reason !== 'delta' || changed) {
      older.hidden = !state.before;
      // Keep mounted previews, audio playback, text selection and focus across refreshes.
      const keep = new Set();
      let next = list.firstChild;
      for (const message of state.messages) {
        if (!['user', 'assistant'].includes(message.role) || keep.has(message.id)) continue;
        keep.add(message.id);
        const key = JSON.stringify([message.role, message.time, message.text, message.files, message.toolCalls]);
        let row = rows.get(message.id);
        if (row?.key !== key) {
          if (row && next === row.node) next = next.nextSibling;
          row?.remove();
          row = createRow(displayMessage(message), key);
          rows.set(message.id, row);
        }
        row.update(state.current, message.acknowledgement);
        if (row.node !== next) list.insertBefore(row.node, next);
        next = row.node.nextSibling;
      }
      for (const [id, row] of rows) {
        if (!keep.has(id)) { row.remove(); rows.delete(id); selected.delete(id); }
      }
      updateSelection();
      updateBookmarks(state.current?.bookmarks);
    }
    live.hidden = !state.delta;
    liveContent.textContent = state.delta || '';
    if (reason === 'history' && rows.size) {
      if (ctx.jumpId != null) pending = ctx.jumpId;
      const current = state.current;
      if (firstPage && current?.unread) {
        const first = unreadReply(state.messages, current);
        if (first) rows.get(first.id)?.node.prepend(unread);
      }
      const hit = rows.get(pending)?.node;
      const target = hit || (firstPage && list.contains(unread) && unread.parentNode);
      firstPage = false;
      if (hit) {
        list.querySelector('.turn[aria-current]')?.removeAttribute('aria-current');
        hit.setAttribute('aria-current', 'true');
        pending = null;
      }
      if (target) {
        root.scrollTop += target.getBoundingClientRect().top - root.getBoundingClientRect().top - 8;
        return;
      }
      if (anchor?.isConnected && list.firstElementChild !== anchor) {
        root.scrollTop += anchor.getBoundingClientRect().top - top;
        return;
      }
    }
    if (follow) root.scrollTop = root.scrollHeight;
  }

  render(ctx.state, 'history');
  const unsubscribe = ctx.subscribe(render);
  return () => {
    unsubscribe();
    root.removeEventListener('click', external);
    root.removeEventListener('auxclick', external);
    for (const row of rows.values()) row.remove();
    root.replaceChildren();
  };
}
