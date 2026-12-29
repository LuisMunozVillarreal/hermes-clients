import { chromium } from '../tests/browser/driver.mjs';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { pathToFileURL } from 'node:url';

// Run the module in a throwaway Chromium profile. No service, account or Node DOM shim.
function browser(name, exercise, flags = []) {
  test(name, { timeout: 20000 }, async t => {
    const dir = mkdtempSync(join(tmpdir(), 'clients-transcript-'));
    t.after(() => rmSync(dir, { recursive: true, force: true }));
    const source = file => readFileSync(new URL(file, import.meta.url), 'utf8');
    const moduleURL = js => 'data:text/javascript;base64,' + Buffer.from(js).toString('base64');
    const rich = moduleURL(`export function renderRich(el, text) {
      el.append(Object.assign(document.createElement('strong'), { textContent: text }));
      return () => window.disposed.push(text);
    }`);
    const transcript = source('./transcript.js').replace('./rich.js', rich)
      .replace('./client.js', moduleURL(source('./client.js')));
    const page = join(dir, 'test.html');
    writeFileSync(page, `<!doctype html><meta charset="utf-8"><style>
      * {box-sizing:border-box} #transcript {height:290px;width:320px}
      ${source('./rich.css')}
      ${source('./transcript.css')}
    </style><main id="transcript"></main><script type="module">
      import { mountTranscript } from '${moduleURL(transcript)}';
      window.disposed = [];
      const root = document.querySelector('main');
      const state = {current: {id:'s',writable:true}, messages: [], delta:''};
      const calls = [];
      let listener;
      const ctx = { state, subscribe(fn) {listener = fn; return () => listener = null},
        notify: (...args) => calls.push(args) };
      const emit = reason => listener?.(state, reason);
      const check = (ok, message) => { if (!ok) throw Error(message); };
      const button = (label, parent = root) => {
        const found = [...parent.querySelectorAll('button')].find(b => b.textContent === label);
        check(found, 'Missing button: ' + label);
        return found;
      };
      window.exercise = ${exercise};
    </script>`);
    // A virtual-time DOM dump can finish before Chromium decodes the audio.
    const instance = await chromium.launch({
      executablePath: process.env.CHROME_BIN || process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE || '/usr/bin/google-chrome',
      args: flags,
    });
    t.after(() => instance.close());
    const tab = await instance.newPage();
    await tab.goto(pathToFileURL(page).href + '?view=test');
    await tab.evaluate(() => window.exercise());
  });
}

browser('short history sits at the bottom and follows appended replies until scrolled up', () => {
  state.messages = [{id:'one',role:'user',text:'Hello'}];
  mountTranscript(root, ctx);
  const bottom = () => root.getBoundingClientRect().bottom;
  check(Math.abs(root.querySelector('article').getBoundingClientRect().bottom - bottom()) < 1, 'bottom aligned');
  const append = id => {
    state.messages.push({id,role:'assistant',text:'reply '.repeat(250)});
    emit('history');
  };
  append('two');
  check(root.scrollTop > 0 && Math.abs(root.querySelector('article:last-child').getBoundingClientRect().bottom - bottom()) < 1, 'follow appended history');
  root.scrollTop -= 30;
  const top = root.scrollTop;
  append('three');
  check(root.scrollTop === top, 'preserve scroll just above bottom');
});

browser('renders compact audio controls and starts a playable Ogg Opus attachment on demand', async () => {
  // 100 ms of mono silence encoded with ffmpeg/libopus.
  const ogg = 'T2dnUwACAAAAAAAAAAC/ENu7AAAAALAVpJUBE09wdXNIZWFkAQE4AYC7AAAAAABPZ2dTAAAAAAAAAAAAAL8Q27sBAAAAcfe68wE9T3B1c1RhZ3MMAAAATGF2ZjYxLjcuMTAzAQAAAB0AAABlbmNvZGVyPUxhdmM2MS4xOS4xMDEgbGlib3B1c09nZ1MABPgTAAAAAAAAvxDbuwIAAAAHXMtUBgMDAwMDA/j//vj//vj//vj//vj//vj//g==';
  const file = {id:'voice', name:'voice.ogg', type:'audio/ogg'};
  ctx.api = {download:async () => new Blob([Uint8Array.from(atob(ogg), c => c.charCodeAt(0))])};
  state.messages = [{id:'reply',role:'assistant',files:[file]}];
  const dispose = mountTranscript(root, ctx);
  const play = button('Play audio');
  const bar = root.querySelector('.turn-audio');
  check(bar && !root.querySelector('audio'), 'inline controls before download');
  check(root.scrollWidth === root.clientWidth, 'narrow player fits');
  root.style.width = '900px';
  check(bar.offsetWidth === 384 && bar.offsetHeight === 54, 'compact player');
  check(play.offsetWidth === 32 && play.offsetHeight === 32 &&
    getComputedStyle(play).backgroundColor === 'rgb(255, 196, 145)', 'peach play button');
  const speed = bar.querySelector('select');
  check(speed.value === '1' && speed.getAttribute('aria-label') === 'Playback speed', 'named speed control');
  speed.value = '1.25';
  speed.dispatchEvent(new Event('change'));
  play.focus();
  await play.onclick();
  const player = root.querySelector('audio');
  check(player && !player.controls && player.playbackRate === 1.25, 'custom controls apply selected speed');
  check(document.activeElement === play, 'retain keyboard focus');
  const response = await fetch(player.src);
  check(response.headers.get('Content-Type') === 'audio/ogg', 'Ogg media type');
  const decoder = new OfflineAudioContext(1, 4800, 48000);
  const decoded = await decoder.decodeAudioData(await response.arrayBuffer());
  check(decoded.duration > 0, 'decodable voice note');
  dispose();
});

browser('audio waveform follows decoded volume and seeks the same clip across history refreshes', async () => {
  // Two seconds of 8-bit mono PCM, quiet in the first half and loud in the second.
  const bytes = new Uint8Array(44 + 16000);
  const view = new DataView(bytes.buffer);
  const tag = (offset, text) => bytes.set(new TextEncoder().encode(text), offset);
  tag(0, 'RIFF');
  view.setUint32(4, bytes.length - 8, true);
  tag(8, 'WAVEfmt ');
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, 8000, true);
  view.setUint32(28, 8000, true);
  view.setUint16(32, 1, true);
  view.setUint16(34, 8, true);
  tag(36, 'data');
  view.setUint32(40, bytes.length - 44, true);
  for (let i = 0; i < 16000; i++) bytes[44+i] = 128 + (i < 8000 ? 10 : 100) * Math.sin(i * Math.PI / 8);
  const clip = new Blob([bytes]);
  const files = ['first', 'second'].map(id => ({id, name:id+'.wav', type:'audio/wav'}));
  ctx.api = {download:async id => { calls.push(id); return clip; }};
  ctx.download = (blob, name) => calls.push({blob, name});
  state.messages = [{id:'voice',role:'user',files}];
  const dispose = mountTranscript(root, ctx);
  const card = root.querySelector('.turn-file');
  const seek = card.querySelector('input[type=range]');
  check(seek?.disabled && !calls.length && !card.querySelector('.turn-wave i'), 'no invented waveform or eager fetch');
  await button('Play audio', card).onclick();
  const audio = card.querySelector('audio');
  check(calls.join() === 'first', 'only requested clip loaded');
  const once = type => new Promise(resolve => audio.addEventListener(type, resolve, {once:true}));
  await once('play');
  check(!audio.paused && button('Pause audio', card).classList.contains('playing'), 'playing shows pause');
  button('Pause audio', card).click();
  await once('pause');
  check(audio.paused && button('Play audio', card), 'pause with the same control');
  if (!card.querySelector('.turn-wave i')) await new Promise(resolve => {
    const observer = new MutationObserver(() => {
      if (card.querySelector('.turn-wave i')) { observer.disconnect(); resolve(); }
    });
    observer.observe(card, {childList:true, subtree:true});
  });
  const bars = card.querySelectorAll('.turn-wave i');
  check(bars.length === 43 && bars[6].offsetHeight < bars[34].offsetHeight, 'decoded amplitude per time slice');
  check(card.querySelector('.turn-duration').textContent === '0:02', 'duration from clip');
  check(!seek.disabled && seek.getAttribute('aria-label') === 'Seek audio', 'keyboard seek available');
  seek.focus();
  seek.value = '1';
  seek.dispatchEvent(new Event('input'));
  check(document.activeElement === seek && audio.currentTime === 1, 'seek to one second');
  check(getComputedStyle(bars[6]).backgroundColor === 'rgb(255, 196, 145)' &&
    getComputedStyle(bars[34]).backgroundColor !== getComputedStyle(bars[6]).backgroundColor, 'partial peach progress');
  emit('history');
  check(audio.isConnected && bars[0].isConnected && seek.value === '1', 'seek and waveform retained');
  button('Play audio', card).click();
  await once('play');
  check(!audio.paused && calls.join() === 'first', 'resume without another download');
  await button('Download', card).onclick();
  check(calls.at(-1).blob === clip && calls.at(-1).name === 'first.wav', 'original audio download');
  dispose();
  check(audio.paused && !audio.hasAttribute('src'), 'released media');
}, ['--autoplay-policy=no-user-gesture-required']);

browser('uses the visible firstUnreadId before readId and count', () => {
  Object.assign(state.current, {firstUnreadId:'6',readId:'1',unread:1});
  state.messages = Array.from({length:20}, (_,i) => ({id:String(i),role:'assistant',text:'Answer'}));
  mountTranscript(root, ctx);
  const target = root.querySelector('.turn-unread')?.parentNode;
  check(target?.dataset.id === '6', 'server boundary');
  check(Math.abs(target.getBoundingClientRect().top - root.getBoundingClientRect().top - 8) < 1, 'jump to boundary');
});

browser('no unread divider or jump for outgoing, system and tool-only history', () => {
  Object.assign(state.current, {firstUnreadId:'1',unread:1});
  state.messages = [
    {id:'1',role:'user',text:'Question'},
    {id:'2',role:'system',text:'System'},
    {id:'3',role:'tool',text:'Output'},
    {id:'4',role:'assistant',toolCalls:['lookup']},
  ];
  mountTranscript(root, ctx);
  check(!root.querySelector('.turn-unread'), 'no incoming replies');
});

browser('compact rows share the full transcript width with streaming text', () => {
  root.style.width = '1400px';
  state.messages = ['user','assistant'].map(role => ({id:role, role, text:'Line', time:Date.now()/1000, acknowledgement:'completed'}));
  state.delta = 'Next';
  mountTranscript(root, ctx);
  for (const row of root.querySelectorAll('article,.live-turn')) {
    check(row.offsetWidth >= root.clientWidth - 32, 'full width');
    const user = row.classList.contains('user');
    const color = user ? 'rgb(255, 196, 145)' : 'rgb(178, 196, 255)';
    const tint = user ? 'rgb(52, 42, 40)' : 'rgb(35, 41, 59)';
    check(getComputedStyle(row).backgroundImage.includes(tint), 'speaker tint');
    const stripe = getComputedStyle(row, '::before');
    check(stripe.width === '3px' && stripe.backgroundColor === color, 'speaker stripe');
    const header = row.querySelector('.turn-info');
    check(getComputedStyle(header).color === color, 'speaker name');
    const avatar = getComputedStyle(header, '::before');
    check(avatar.width === '36px' && avatar.borderRadius === '50%', 'round avatar');
    check(avatar.backgroundImage.includes(user ? 'f7a474' : '46518e'), 'speaker artwork');
    check(row.offsetHeight <= 56, 'compact single line including receipt');
    if (user) check(header.querySelector('.turn-acknowledgement'), 'receipt shares the author line');
    const body = row.querySelector('.turn-content');
    if (body) {
      body.classList.add('clients-rich');
      body.innerHTML = '<p>First</p><p>Second</p>';
      check(row.offsetHeight <= 85, 'compact paragraph rhythm');
    }
  }
});

browser('only removes the verified leading gateway speaker from user content and actions', () => {
  const text = '[speaker] Keep [speaker] here\n[other] hello';
  const body = 'Keep [speaker] here\n[other] hello';
  const inputs = [text, '[speaker](https://example.org)', '[speaker]: link', '[speaker]', '[other] hi', text];
  state.messages = inputs.map((text,i) => ({id:String(i),role:i === 5 ? 'assistant' : 'user',text,speaker:'speaker'}));
  Object.defineProperty(navigator, 'clipboard', {value:{writeText: value => calls.push(value)}});
  ctx.compose = text => calls.push(text);
  ctx.reply = message => calls.push(message.text);
  mountTranscript(root, ctx);
  check(root.querySelector('.turn-info').textContent.startsWith('You'), 'user label');
  root.querySelectorAll('strong').forEach((el,i) => check(el.textContent === (i ? inputs[i] : body), 'speaker ' + i));
  for (const label of ['Copy','Edit and resend','Reply','Select message','Copy selected']) button(label).click();
  check(calls.length === 4 && calls.every((x,i) => x === (i === 3 ? 'You: ' : '') + body), 'clean actions');
  check(state.messages[0].text === text, 'original history intact');
});

browser('tool-only replies disclose names without arguments and refresh with history', () => {
  const message = {id:'m', role:'assistant', toolCalls:['read_file','mcp__tools__run',
    {name:'secret',arguments:'private'}, 'terminal(private)', 'read_file']};
  state.messages = [message];
  mountTranscript(root, ctx);
  const details = root.querySelector('details');
  check(details && !details.open && details.querySelector('summary').innerText.includes('3'), 'collapsed count');
  details.querySelector('summary').click();
  check([...details.querySelectorAll('li')].map(li => li.textContent).join() === 'read_file,mcp__tools__run,read_file', 'ordered names');
  check(!/secret|private/.test(root.textContent), 'no arguments');
  emit('history');
  check(details.isConnected && details.open, 'preserve expansion');
  message.toolCalls = ['web_search'];
  emit('history');
  check(root.querySelector('details li').textContent === 'web_search', 'refresh names');
});

browser('switching chats during a recorder audio download cannot start orphan playback', async () => {
  state.messages = [{id:'m',role:'user',files:[{id:'clip',type:'audio/webm;codecs=opus'}]}];
  let finish;
  ctx.api = {download: id => {
    calls.push(id);
    return new Promise(resolve => { finish = resolve; });
  }};
  const create = URL.createObjectURL;
  URL.createObjectURL = blob => { calls.push('url'); return create(blob); };
  mountTranscript(root, ctx);
  const play = button('Play audio');
  const pending = play.onclick();
  play.click();
  check(calls.join() === 'clip' && play.getAttribute('aria-busy') === 'true', 'one pending request');
  state.current = {id:'other'};
  state.messages = [];
  emit('open');
  finish(new Blob(['late']));
  await pending;
  check(!play.isConnected && calls.join() === 'clip', 'no object URL after switch');
});

browser('missing audio keeps transcripts without exposing private errors or requesting empty ids', async () => {
  const files = [{type:'audio/ogg', transcript:'keep me'}, {id:'gone',type:'audio/webm', transcript:'still here'}];
  state.messages = [{id:'m', role:'user', files}];
  ctx.api = {download: async id => { calls.push(id); throw Error('private'); }};
  mountTranscript(root, ctx);
  const [missing, gone] = root.querySelectorAll('.turn-file');
  check(!missing.querySelector('button') && missing.innerText.includes('Audio unavailable'), 'no source');
  await button('Play audio', gone).onclick();
  check(gone.innerText.includes('Audio unavailable') && calls.join() === 'gone', 'failed request');
  check(!root.innerText.includes('private') && /keep me.*still here/s.test(root.innerText), 'captions remain');
});

browser('renders visible rich history once, updates the stream and cleans up on switch', () => {
  state.messages = [
    {id:'m', role:'assistant', text:'Hello', reasoning:'hidden'},
    {id:'t', role:'tool', text:'hidden'},
  ];
  const unmount = mountTranscript(root, ctx);
  const text = root.querySelector('strong');
  check(text?.textContent === 'Hello' && !root.textContent.includes('hidden'), 'visible messages only');
  state.delta = '<img src=x> live';
  emit('delta');
  check(!root.querySelector('img') && root.textContent.includes(state.delta), 'inert live update');
  state.delta = '';
  emit('history');
  check(!root.textContent.includes('live') && text.isConnected, 'keep the rich DOM');
  state.current = null;
  state.messages = [];
  emit('new');
  check(!text.isConnected && disposed.join() === 'Hello', 'clean up on switch');
  unmount();
  check(!listener && !root.childElementCount, 'clean up on unmount');
});

browser('scrolls to first unread, keeps a reading anchor on prepend, and targets search results', async () => {
  state.current.unread = true;
  state.current.readId = '4';
  state.before = '0';
  state.messages = Array.from({length:20}, (_, i) => ({id:String(i), role:'user', text:'Line ' + i}));
  state.messages[6] = {id:'6',role:'assistant',toolCalls:['lookup'],text:'  '};
  state.messages[7].role = 'assistant';
  ctx.loadOlder = async () => {
    state.messages.unshift({id:'older', role:'assistant', text:'Earlier'});
    state.before = null;
    emit('history');
  };
  mountTranscript(root, ctx);
  const turn = id => root.querySelector(`[data-id="${id}"]`);
  const y = node => node.getBoundingClientRect().top - root.getBoundingClientRect().top;
  check(y(turn(7)) >= 0 && y(turn(7)) < 100 && turn(7).innerText.includes('First unread'), 'first unread');
  state.current.unread = false;
  state.current.readId = '19';
  emit('sessions');
  root.scrollTop = 0;
  const top = y(turn(0));
  button('Load older messages').click();
  await Promise.resolve();
  check(turn('older') && Math.abs(y(turn(0)) - top) < 2, `retain anchor: ${top}, ${y(turn(0))}, scroll ${root.scrollTop}`);
  ctx.jumpId = '12';
  emit('history');
  ctx.jumpId = null;
  check(y(turn(12)) >= 0 && y(turn(12)) < 180 && turn(12).matches('[aria-current]'), 'highlight search result');
  const prev = root.scrollTop;
  state.delta = 'stream '.repeat(100);
  emit('delta');
  check(root.scrollTop === prev, 'stream respects reading position');
  root.scrollTop = root.scrollHeight;
  state.delta += ' more'.repeat(200);
  emit('delta');
  check(root.scrollHeight - root.scrollTop <= root.clientHeight + 1, 'stream follows latest');
});

browser('compact message menu supports context click, keyboard and native text selection', () => {
  state.messages = Array.from({length:30}, (_, i) => ({id:String(i), role:'user', text:'Message ' + i}));
  mountTranscript(root, ctx);
  const row = root.querySelector('[data-id="15"]');
  row.scrollIntoView({block:'center'});
  const text = row.querySelector('strong');
  const context = () => text.dispatchEvent(new MouseEvent('contextmenu', {
    bubbles:true, cancelable:true, clientX:innerWidth - 2, clientY:innerHeight - 2,
  }));
  const checkBox = row.querySelector('input');
  check(!checkBox.offsetWidth && !button('Copy', row).offsetWidth, 'idle actions hidden');
  const trigger = row.querySelector('button[aria-label="Message actions"]');
  check(trigger?.offsetWidth && trigger.tabIndex === 0, 'accessible trigger');
  getSelection().selectAllChildren(text);
  check(context() && String(getSelection()) === 'Message 15', 'native text menu');
  getSelection().removeAllRanges();
  check(!context(), 'right click opens actions');
  const menu = row.querySelector('[role=menu]');
  const box = menu.getBoundingClientRect();
  check(box.width && box.right <= innerWidth && box.bottom <= innerHeight, 'menu fits');
  const key = key => document.activeElement.dispatchEvent(new KeyboardEvent('keydown', {key,bubbles:true}));
  const first = document.activeElement;
  key('ArrowDown');
  check(menu.contains(first) && menu.contains(document.activeElement) && first !== document.activeElement, 'arrow navigation');
  key('Escape');
  check(!menu.offsetWidth && document.activeElement === trigger, 'escape restores focus');
  trigger.click();
  check(button('Copy', row).offsetWidth, 'trigger shows actions');
  button('Select message', row).click();
  check(checkBox.checked && checkBox.offsetWidth && !menu.offsetWidth, 'selection mode');
  checkBox.click();
  check(!checkBox.offsetWidth, 'exit on last deselection');
});

browser('touch hold opens message actions without stealing scroll, controls or selected text', async () => {
  state.messages = [{id:'1', role:'assistant', text:'Hold this message'}];
  mountTranscript(root, ctx);
  const text = root.querySelector('strong');
  const trigger = root.querySelector('.turn-trigger');
  const menu = root.querySelector('[role=menu]');
  const wait = () => new Promise(resolve => setTimeout(resolve, 550));
  const touch = (type, target = text, x = 40) => target.dispatchEvent(new PointerEvent(type,
    {pointerType:'touch', isPrimary:true, bubbles:true, clientX:x, clientY:60}));
  const release = target => {
    touch('pointerup', target);
    return target.dispatchEvent(new TouchEvent('touchend', {bubbles:true, cancelable:true}));
  };
  touch('pointerdown');
  touch('pointermove', text, 70);
  await wait();
  check(release(text) && !menu.offsetWidth, 'drag does not open actions');
  getSelection().selectAllChildren(text);
  touch('pointerdown');
  await wait();
  check(release(text) && !menu.offsetWidth && String(getSelection()) === text.textContent, 'keep selection');
  getSelection().removeAllRanges();
  touch('pointerdown');
  await wait();
  check(menu.matches(':popover-open') && menu.contains(document.activeElement), 'hold opens actions');
  check(!release(text), 'prevent light dismiss on release');
  const select = button('Select message');
  touch('pointerdown', select);
  check(release(select), 'allow the next tap on a menu action');
  select.click();
  check(!menu.offsetWidth && root.querySelector('input').checked, 'tap selects message');
  touch('pointerdown', trigger);
  check(release(trigger), 'allow normal trigger tap');
});

browser('selection toolbar keeps the reading position and selected text', () => {
  state.messages = Array.from({length:40}, (_, i) => ({id:String(i), role:'assistant', text:'Line ' + i}));
  mountTranscript(root, ctx);
  const row = root.querySelector('[data-id="20"]');
  row.scrollIntoView({block:'center'});
  const text = row.querySelector('strong');
  const y = () => text.getBoundingClientRect().top;
  const before = y();
  getSelection().selectAllChildren(text);
  row.querySelector('[aria-label="Message actions"]').click();
  button('Select message', row).click();
  check(Math.abs(y() - before) < 1, 'no jump entering selection');
  row.nextElementSibling.querySelector('input').click();
  button('Clear selection').click();
  check(Math.abs(y() - before) < 1, 'no jump clearing selection');
  check(String(getSelection()) === 'Line 20', 'text selection retained');
});

browser('routes explicit actions and copies or exports only selected visible content in order', async () => {
  state.messages = [
    {id:'1', role:'user', text:'Question', private:'hidden'},
    {id:'2', role:'assistant', text:'Answer'},
    {id:'3', role:'assistant', text:'omit'},
  ];
  Object.defineProperty(navigator, 'clipboard', {value:{writeText: value => calls.push(value)}});
  ctx.meta = (session, patch) => calls.push({session,...patch});
  ctx.reply = message => calls.push(message.id);
  ctx.compose = text => calls.push(text);
  ctx.newBranch = id => calls.push(id);
  ctx.download = (blob, name) => calls.push({blob, name});
  mountTranscript(root, ctx);
  button('Reply').click();
  button('Edit and resend').click();
  button('Branch here').click();
  button('Copy').click();
  check(calls.slice(0,4).join() === '1,Question,1,Question', 'reply, draft, branch, copy');
  button('Bookmark').click();
  button('👍').click();
  check(calls[4]?.session === 's' && calls[4].bookmark?.on && calls[4].bookmark.id === '1', 'bookmark');
  check(calls[5]?.reaction?.emoji === '👍' && calls[5].reaction.on, 'reaction');
  state.current.bookmarks = ['1'];
  state.current.reactions = {'1':['👍']};
  emit('sessions');
  await Promise.resolve();
  check(button('Bookmarked').getAttribute('aria-pressed') === 'true', 'bookmark state');
  button('👍').click();
  check(calls.at(-1).reaction?.on === false, 'toggle off');
  const checks = root.querySelectorAll('input[type=checkbox]');
  checks[1].click();
  checks[0].click();
  button('Copy selected').click();
  const copied = calls.at(-1);
  check(/Question.*Answer/s.test(copied) && !/hidden|omit/.test(copied), 'copy in order');
  button('Export selected').click();
  const {blob, name} = calls.at(-1);
  check(await blob.text() === copied && name.endsWith('.txt'), 'export same text');
  button('Clear selection').click();
  check(!root.querySelector('input:checked') && root.querySelector('.turn-selection').hidden, 'selection cleared');
});

browser('history updates user acknowledgements in place, separately from personal reactions', () => {
  const message = {id:'1', role:'user', text:'Question'};
  state.messages = [message, {id:'2', role:'assistant', text:'Reply', acknowledgement:'completed'}];
  state.current.reactions = {'1':['👍']};
  mountTranscript(root, ctx);
  const row = root.querySelector('.turn.user');
  const badge = () => root.querySelector('.turn-acknowledgement');
  check(!badge(), 'no inferred acknowledgement or assistant badge');
  for (const [acknowledgement, emoji, label] of [
    ['queued', '🕓', /queued/i],
    ['processing', '👀', /received.*processing/i],
    ['completed', '✅', /completed/i],
    ['failed', '❌', /failed/i],
  ]) {
    state.messages[0] = {...message, acknowledgement};
    emit('history');
    const mark = badge();
    check(row.isConnected && row.contains(mark) && mark.textContent === emoji && mark.offsetWidth, acknowledgement);
    check(mark.getAttribute('role') === 'img' && label.test(mark.getAttribute('aria-label')), 'label for ' + acknowledgement);
    check(row.querySelector('.turn-reacted').textContent === '👍' && button('👍', row).getAttribute('aria-pressed') === 'true', 'personal reaction');
  }
  for (const acknowledgement of ['unknown', 'constructor', ['completed'], undefined]) {
    state.messages[0] = {...message, acknowledgement};
    emit('history');
    check(!badge(), 'no stale or unrecognized acknowledgement');
  }
});

browser('message menus do not offer text to speech', () => {
  state.messages = [{id:'1', role:'user', text:'Question'}, {id:'2', role:'assistant', text:'Answer'}];
  mountTranscript(root, ctx);
  check(![...root.querySelectorAll('[role=menuitem]')].some(item => item.textContent === 'Read aloud'), 'unexpected Read aloud action');
});

browser('hands only safe links to the host', () => {
  state.messages = [{id:'1', role:'assistant', text:'Link'}];
  ctx.external = url => calls.push(url);
  mountTranscript(root, ctx);
  const link = document.createElement('a');
  root.querySelector('article').append(link);
  let escaped = false;
  window.addEventListener('click', event => {
    if (event.target === link && !event.defaultPrevented) { escaped = true; event.preventDefault(); }
  });
  for (const href of ['https://example.org/page', 'file:///x', 'javascript:void(0)', '/relative', 'https://name@example.org']) {
    link.href = href;
    const event = new MouseEvent('click', {bubbles:true, cancelable:true});
    link.dispatchEvent(event);
    check(!escaped && event.defaultPrevented, 'no default navigation');
  }
  check(calls.join() === 'https://example.org/page', 'safe external only');
});

browser('previews attachments on request, controls audio, downloads the original and releases URLs', async () => {
  const files = [
    {id:'a', name:'note.ogg', type:'audio/ogg', transcript:'voice transcript'},
    {id:'b', name:'memo.txt', type:'text/plain', size:12},
    {id:'c', name:'chart.png', type:'image/png'},
    {id:'d', name:'unsafe.html', type:'text/html'},
  ];
  state.messages = [{id:'1', role:'user', text:'', files}];
  const data = new Blob(['<img src=x>']);
  ctx.api = {download: async id => { calls.push(id); return data; }};
  ctx.download = (blob, name) => calls.push({blob, name});
  const revoked = [];
  const revoke = URL.revokeObjectURL;
  URL.revokeObjectURL = url => { revoked.push(url); revoke(url); };
  const dispose = mountTranscript(root, ctx);
  check(!calls.length && root.innerText.includes('voice transcript'), 'transcript without media fetch');
  const cards = root.querySelectorAll('.turn-file');
  check(cards.length === 4 && cards[3].querySelectorAll('button').length === 1, 'active file download only');
  const preview = async i => {
    const trigger = button('Preview', cards[i]);
    trigger.click();
    await new Promise(resolve => {
      if (!trigger.disabled) return resolve();
      const observer = new MutationObserver(() => { observer.disconnect(); resolve(); });
      observer.observe(trigger, {attributes:true, attributeFilter:['disabled']});
    });
  };
  let played;
  HTMLMediaElement.prototype.play = async function () { played = this; };
  await button('Play audio', cards[0]).onclick();
  check(played && played === cards[0].querySelector('audio'), 'one click starts inline playback');
  const audio = root.querySelector('audio');
  const speed = cards[0].querySelector('select');
  check(audio.src.startsWith('blob:') && calls[0] === 'a', 'audio via authenticated blob');
  speed.value = '1.5';
  speed.dispatchEvent(new Event('change'));
  state.messages[0] = {...state.messages[0], acknowledgement:'processing'};
  emit('history');
  check(audio.isConnected && audio.playbackRate === 1.5, 'preserve playback rate');
  await preview(1);
  check(cards[1].innerText.includes('<img src=x>') && !cards[1].querySelector('img'), 'inert text document');
  await preview(2);
  const image = cards[2].querySelector('img');
  check(image?.src.startsWith('blob:'), 'image blob');
  const url = image.src;
  button('Hide preview', cards[2]).click();
  check(revoked.includes(url), 'release hidden preview');
  button('Download', cards[3]).click();
  await Promise.resolve();
  check(calls.at(-1)?.blob === data && calls.at(-1).name === 'unsafe.html', 'original bytes and filename');
  const playing = audio.src;
  dispose();
  check(revoked.includes(playing), 'release audio on disconnect');
});

browser('requests private PDF pages on demand, ignores late results and rejects active content', async () => {
  state.messages = [{id:'m', role:'assistant', files:[{id:'paper', name:'read.pdf', type:'application/pdf'}]}];
  const pages = [1, 2].map(width => Object.assign(document.createElement('canvas'), {width}).toDataURL());
  let finish;
  ctx.api = {get: async (path, {id, page}) => {
    calls.push([path,id,page].join());
    if (page === 3) return new Promise(resolve => { finish = resolve; });
    return {image:pages[page - 1], page};
  }};
  mountTranscript(root, ctx);
  check(!calls.length, 'no automatic render');
  await button('Preview').onclick();
  check(calls[0] === '/preview,paper,1' && button('Previous').disabled, 'one-based selection');
  const image = () => root.querySelector('.turn-preview img');
  check(image()?.src === pages[0], 'first raster page');
  await button('Next').onclick();
  emit('history');
  check(calls[1] === '/preview,paper,2' && image()?.src === pages[1] && root.innerText.includes('Page 2'), 'next page');
  check(root.scrollWidth === root.clientWidth, 'fits narrow screen');
  await button('Previous').onclick();
  check(image()?.src === pages[0], 'previous page');
  await button('Next').onclick();
  const request = button('Next').onclick();
  check(button('Previous').disabled, 'serialize page changes');
  await button('Hide preview').onclick();
  finish({image:pages[0]});
  await request;
  check(!image() && button('Preview'), 'late page cannot reopen hidden preview');
  for (const url of ['data:image/svg+xml,<svg/>', 'https://example.invalid/tracker']) {
    ctx.api.get = async () => ({image:url});
    await button('Preview').onclick();
    check(!root.querySelector('img,iframe,object,embed') && calls.at(-1)[1] === true, 'only local rasters');
  }
});

browser('Office previews are inert text and never fetch a document for embedding', async () => {
  const types = ['wordprocessingml.document', 'spreadsheetml.sheet', 'presentationml.presentation'];
  const files = types.map((suffix, i) => ({id:String(i), name:['a.docx','b.xlsx','c.pptx'][i],
    type:'application/vnd.openxmlformats-officedocument.' + suffix}));
  state.messages = [{id:'m', role:'user', files}];
  const text = '<img src=x> [link](https://example.invalid)';
  ctx.api = {get: async (path, {id,page}) => { calls.push([path,id,page].join()); return {text,truncated:true}; }};
  mountTranscript(root, ctx);
  for (const [i,card] of root.querySelectorAll('.turn-file').entries()) {
    await button('Preview',card).onclick();
    check(calls[i] === `/preview,${i},1`, 'request by id only');
    check(card.querySelector('pre')?.textContent === text && !card.querySelector('img,a,iframe'), 'plain text');
    check(card.innerText.includes('shortened'), 'truncation notice');
    await button('Hide preview',card).onclick();
    check(!card.querySelector('pre'), 'clear the text');
  }
});

browser('locates the unread boundary by count when the read marker is unavailable', () => {
  state.current.unread = 2;
  state.messages = [
    {id:'1',role:'assistant',text:'First'},
    {id:'2',role:'system',text:'System'},
    {id:'3',role:'assistant',toolCalls:['read_file']},
    {id:'4',role:'user',text:'Question'},
    {id:'5',role:'assistant',files:[{name:'file.txt'}]},
    {id:'6',role:'user',text:'Thanks'},
  ];
  mountTranscript(root, ctx);
  const unread = () => root.querySelector('.turn-unread')?.parentNode.dataset.id;
  check(unread() === '1', 'count only visible incoming replies');
  state.current.unread = 1;
  state.current.readId = '5';
  const all = state.messages;
  state.messages = [];
  emit('open');
  state.messages = all;
  emit('history');
  check(unread() === '5', 'mark unread then reopen same chat');
});

browser('copies message links without connection parameters and opens older bookmarks', async () => {
  ctx.api = {origin: 'https://webapp.invalid'};
  state.current.id = 'a b';
  state.current.bookmarks = ['old/id', 'reply?'];
  state.messages = [{id:'reply?', role:'assistant', text:'Latest'}];
  Object.defineProperty(navigator, 'clipboard', {value:{writeText: value => calls.push(value)}});
  ctx.open = (...args) => calls.push(args);
  mountTranscript(root, ctx);
  button('Copy link').click();
  const url = new URL(calls[0]);
  const params = new URLSearchParams(url.hash.slice(1));
  check(url.origin === ctx.api.origin && url.pathname === '/api/plugins/hermes-clients/ui/workspace.html', 'Webapp URL');
  check(!url.search && params.get('session') === 'a b' && params.get('message') === 'reply?', 'deep link');
  const bookmarks = root.querySelector('select[aria-label="Jump to bookmark"]');
  check(bookmarks?.options.length === 3 && !bookmarks.hidden, 'all bookmarks');
  bookmarks.value = 'old/id';
  bookmarks.dispatchEvent(new Event('change'));
  check(calls.at(-1).join() === 'a b,old/id', 'open exact bookmark');
  state.current.bookmarks = [];
  emit('sessions');
  check(bookmarks.hidden, 'no stale options');
});

browser('leaves read-only history intact on file failure and ignores late downloads', async () => {
  state.current.writable = false;
  state.messages = [{id:'x', role:'user', text:'Item', files:[{id:'f', type:'text/plain', name:'doc.txt'}]}];
  let finish;
  ctx.api = {download: async () => { throw Error('private detail'); }};
  ctx.download = () => calls.push('downloaded');
  mountTranscript(root, ctx);
  check(button('Reply').hidden && button('Edit and resend').hidden, 'read-only conversation');
  button('Preview').click();
  await Promise.resolve();
  await Promise.resolve();
  check(calls.length === 1 && calls[0][1] && !calls[0][0].includes('private detail'), 'generic preview failure');
  ctx.api.download = () => new Promise(resolve => { finish = resolve; });
  button('Download').click();
  state.current = null;
  state.messages = [];
  emit('new');
  finish(new Blob(['late']));
  await Promise.resolve();
  check(calls.length === 1, 'no stale download');
});
