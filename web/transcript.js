import { workspaceLink } from './client.js';
import { renderRich } from './rich.js';

function element(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text != null) node.textContent = text;
  return node;
}

function messageText(message) {
  return [message.text, ...(message.files || []).map(file =>
    [file.name, file.transcript].filter(Boolean).join(': '))].filter(Boolean).join('\n');
}

function previewKind(type) {
  if (type === 'application/pdf') return 'pdf';
  if (/^application\/vnd\.openxmlformats-officedocument\.(wordprocessingml\.document|spreadsheetml\.sheet|presentationml\.presentation)$/.test(type)) return 'office';
  if (/^image\/(png|gif|jpeg|webp)$/.test(type)) return 'img';
  if (/^audio\/(webm|ogg|wav|mpeg|mp4|flac)$/.test(type)) return 'audio';
  if (/^video\/(webm|mp4)$/.test(type)) return 'video';
  if (/^(text\/(plain|csv|markdown|tab-separated-values)|application\/json)$/.test(type)) return 'text';
  return null;
}

function playbackSpeed(player) {
  const label = element('label', '', 'Speed ');
  const select = element('select');
  for (const rate of [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2]) {
    select.add(new Option(`${rate}×`, String(rate), rate === 1, rate === 1));
  }
  select.onchange = () => { player.playbackRate = Number(select.value); };
  label.append(select);
  return label;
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

  function attachment(parent, file) {
    const card = element('div', 'turn-file');
    const title = element('div', 'turn-file-title');
    title.append(element('bdi', '', file.name));
    if (Number.isFinite(file.size)) title.append(element('small', '', `${file.size.toLocaleString()} bytes`));
    const preview = element('div', 'turn-preview');
    const kind = previewKind(file.type);
    let url;
    function clear() {
      preview.querySelector('audio, video')?.pause();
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
          media.setAttribute('aria-label', file.name);
          preview.append(playbackSpeed(media));
        }
      }
      toggle.textContent = 'Hide preview';
    }, 'Could not preview the file.'));
    title.append(button('Download', async () => {
      const blob = await ctx.api.download(file.id);
      if (card.isConnected) await ctx.download(blob, file.name);
    }, 'Could not download the file.'));
    card.append(title, preview);
    if (file.transcript) {
      const caption = element('div', 'turn-caption');
      caption.append(element('b', '', 'Transcript'), file.transcript);
      card.append(caption);
    }
    parent.append(card);
    return clear;
  }

  const list = element('div', 'turns');
  const live = element('div', 'live-turn');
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
      `${m.role === 'user' ? 'You' : 'Hermes'}: ${messageText(m)}`).join('\n\n');
  }
  function updateSelection() {
    selection.hidden = !selected.size;
    count.textContent = `${selected.size} selected`;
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

  let reading;
  function stopReading() {
    if (!reading) return;
    reading.control.textContent = 'Read aloud';
    reading = null;
    speechSynthesis.cancel();
  }

  function readAloud(control, text) {
    if (reading?.control === control) return stopReading();
    stopReading();
    const utterance = new SpeechSynthesisUtterance(text);
    function finish() {
      if (reading?.utterance !== utterance) return;
      reading = null;
      control.textContent = 'Read aloud';
    }
    utterance.onend = finish;
    utterance.onerror = () => {
      if (reading?.utterance === utterance) ctx.notify('Could not read this message aloud.', true);
      finish();
    };
    speechSynthesis.speak(utterance);
    reading = { control, utterance };
    control.textContent = 'Stop reading';
  }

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
    node.append(header, content);
    const cleanup = renderRich(content, message.text || '');
    const files = (message.files || []).map(file => attachment(node, file));
    const actions = element('div', 'turn-actions');
    const reply = button('Reply', () => ctx.reply(message));
    const bookmark = button('Bookmark', () => ctx.meta(session, {
      bookmark: { id, on: !ctx.state.current.bookmarks?.includes(id) },
    }));
    const more = element('details', 'turn-more');
    const extras = element('div', 'turn-actions');
    const edit = button('Edit and resend', () => ctx.compose(message.text));
    const read = button('Read aloud', target => readAloud(target, messageText(message)),
      'Speech is unavailable on this device.');
    const link = button('Copy link', () => copy(workspaceLink(ctx.api.origin, session, id)),
      'Could not copy the message link.');
    extras.append(edit, read, link, button('Branch here', () => ctx.newBranch(id)));
    const reactions = element('div', 'turn-actions');
    const emojis = ['👍', '❤️', '😂', '🎉', '👎'];
    for (const emoji of emojis) {
      reactions.append(button(emoji, target => ctx.meta(session, {
        reaction: { id, emoji, on: target.getAttribute('aria-pressed') !== 'true' },
      })));
    }
    more.append(element('summary', '', 'More'), extras, reactions);
    const reacted = element('span', 'turn-reacted');
    actions.append(reply, button('Copy', () => copy(messageText(message)), 'Could not copy the message.'),
      bookmark, more, reacted);
    node.append(actions);
    return {
      node, key, check, text: messageText(message),
      update(current) {
        reply.hidden = !current?.writable;
        edit.hidden = reply.hidden || message.role !== 'user' || !message.text;
        const marked = current?.bookmarks?.includes(id) ?? false;
        bookmark.textContent = marked ? 'Bookmarked' : 'Bookmark';
        bookmark.setAttribute('aria-pressed', String(marked));
        const active = current?.reactions?.[id];
        const mine = Array.isArray(active) ? active : [];
        reacted.textContent = mine.join(' ');
        for (const item of reactions.children) {
          item.setAttribute('aria-pressed', String(mine.includes(item.textContent)));
        }
      },
      remove() {
        if (reading?.control === read) stopReading();
        cleanup();
        for (const clear of files) clear();
        node.remove();
      },
    };
  }

  function render(state, reason) {
    if (!['history', 'sessions', 'open', 'new', 'delta'].includes(reason)) return;
    const changed = session !== state.current?.id || reason === 'open' || reason === 'new';
    const follow = changed || root.scrollHeight - root.scrollTop - root.clientHeight < 48;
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
        const key = JSON.stringify([message.role, message.time, message.text, message.files]);
        let row = rows.get(message.id);
        if (row?.key !== key) {
          if (row && next === row.node) next = next.nextSibling;
          row?.remove();
          row = createRow(message, key);
          rows.set(message.id, row);
        }
        row.update(state.current);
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
    live.textContent = state.delta || '';
    if (reason === 'history' && rows.size) {
      if (ctx.jumpId != null) pending = ctx.jumpId;
      const current = state.current;
      if (firstPage && current?.unread) {
        const read = rows.get(current.readId)?.node;
        const first = read?.nextElementSibling ?? (Number.isInteger(current.unread)
          ? list.children[rows.size - current.unread] : list.firstElementChild);
        if (first) first.prepend(unread);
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
