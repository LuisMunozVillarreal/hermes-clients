import { WorkspaceClient, browserOrigin } from './client.js';
import { openOutbox } from './outbox.js';
import { createSession } from './session.js';
import { mountNavigation } from './navigation.js';
import { mountTranscript } from './transcript.js';
import { mountComposer } from './composer.js';
import { mountActivity } from './activity.js';
import { conversationAlerts, playCue } from './alerts.js';

const $ = id => document.getElementById(id);
const host = window.bridgeHost;
const device = crypto.randomUUID();
const narrow = matchMedia('(max-width:740px)');
const pending = [];
let active, connecting, shutdown, timeout;
const browser = browserOrigin();
const desktop = location.protocol === 'bridge:';
const serverKey = 'bridge:hermes-server';
if (desktop) {
  $('edit-server').hidden = false;
  $('disconnect-detail').textContent = 'Editing disconnects this window. You can forget the address after disconnecting.';
  $('origin').value = localStorage.getItem(serverKey) || '';
  $('forget').hidden = !$('origin').value;
  $('origin').oninput = () => {
    // Never carry a recovered token over to a different server.
    $('key').value = '';
    $('forget').hidden = !$('origin').value.trim();
  };
  $('forget').onclick = async () => {
    const server = URL.parse($('origin').value.trim())?.origin;
    if (server?.startsWith('https://') && !(await host.certificate('forget', server)).forgotten) {
      $('problem').textContent = 'Could not forget the certificate.';
      return;
    }
    if (server === localStorage.getItem(serverKey)) localStorage.removeItem(serverKey);
    $('origin').value = $('key').value = $('problem').textContent = '';
    $('forget').hidden = true;
    $('origin').focus();
  };
}
if (browser) {
  const address = $('origin');
  address.value = browser;
  function updateLogin() {
    $('key').value = '';
    const sameOrigin = URL.parse(address.value)?.origin === browser;
    $('key').required = !sameOrigin;
    $('key-help').textContent = sameOrigin ? 'Leave blank to use your browser sign-in.' :
      'Enter the access token for this server. Your browser sign-in stays on this site.';
  }
  address.addEventListener('input', updateLogin);
  updateLogin();
}

// Phone sync has its own pairing and remains available without a chat session.
if (host?.openArchive) {
  for (const id of ['login-archive', 'archive']) {
    $(id).hidden = false;
    $(id).onclick = () => host.openArchive();
  }
}

function notify(text, error = false) {
  const toast = $('notice');
  toast.textContent = String(text);
  toast.hidden = false;
  toast.classList.toggle('error', error);
  clearTimeout(timeout);
  timeout = setTimeout(() => { toast.hidden = true; }, 5000);
}
const report = () => notify('Could not complete the request. Check the connection and refresh.', true);
function external(href) {
  const url = new URL(href);
  if (!['http:', 'https:'].includes(url.protocol)) return;
  if (host?.openExternal) return host.openExternal(url.href);
  window.open(url.href, '_blank', 'noopener,noreferrer');
}
function download(blob, name) {
  if (host?.download) return host.download(blob, name);
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = name.replace(/[/\\\x00-\x1f]/g, '_');
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 60000);
}
document.addEventListener('click', event => {
  const a = event.target.closest?.('a[href]');
  if (!a || event.defaultPrevented || a.hasAttribute('download')) return;
  if (a.getAttribute('href').startsWith('#')) return;
  if (browser && a.matches('.nav-link') && (event.ctrlKey || event.metaKey || event.shiftKey)) return;
  event.preventDefault();
  external(a.href);
});

async function dispatch(action) {
  const ctx = active;
  if (action.type === 'connections') {
    if (ctx) $('settings').click();
    else $('origin').focus();
    return;
  }
  if (action.type === 'alertsChanged') return ctx?.syncAlerts?.();
  if (action.type === 'chime') return ctx?.chime?.(action.cue);
  if (!ctx) {
    if (pending.length < 16 && action.type !== 'voiceStart' && action.type !== 'voiceStop') pending.push(action);
    return;
  }
  switch (action.type) {
    case 'open': return ctx.open(action.session, action.message);
    case 'new': await ctx.open(null); $('compose').querySelector('textarea')?.focus(); break;
    case 'activity': return ctx.showActivity();
    case 'quickVoice': await ctx.open(null); return ctx.quickVoice();
    case 'voiceStart': $('desk').classList.add('reading'); return ctx.record(true);
    case 'voiceStop': return ctx.record(false);
    case 'text': $('desk').classList.add('reading'); return ctx.compose(action.text);
    case 'file': {
      $('desk').classList.add('reading');
      const bytes = Uint8Array.from(atob(action.base64), c => c.charCodeAt(0));
      return ctx.attach(new File([bytes], action.name, {type:action.mime}));
    }
  }
}
host?.onAction?.(action => dispatch(action).catch(report));

function showCounts({online, sessions, activity}) {
  const rows = Object.values(activity.sessions);
  const requests = rows.flatMap(r => r.requests ?? []);
  const approvals = requests.filter(r => r.kind === 'approval').length;
  const running = field => rows.flatMap(r => r[field] ?? []).filter(r => r.status === 'running').length;
  const unread = sessions.filter(r => r.unread && !r.closed).length;
  const label = requests.length ? `Activity (${requests.length})` : 'Activity';
  $('global').textContent = label;
  const inbox = $('inbox');
  inbox.classList.toggle('pending', requests.length > 0);
  inbox.title = requests.length ? `${label} and requests` : 'Activity and requests';
  inbox.setAttribute('aria-label', inbox.title);
  $('current-status').textContent = $('connection').textContent = online ? 'Connected' : 'Reconnecting…';
  $('connection').classList.toggle('off', !online);
  document.title = (unread ? `(${unread}) ` : '') + 'Hermes Clients';
  host?.update?.({connected:online, unread, running:rows.filter(r => r.running).length,
    agents:running('agents'), processes:running('processes'), approvals, questions:requests.length-approvals});
}
function deepLink() {
  const params = new URLSearchParams(location.hash.slice(1));
  return {session:params.get('session'), message:params.get('message')};
}
function reading() {
  return document.visibilityState === 'visible' && document.hasFocus() && (!narrow.matches || $('desk').classList.contains('reading'));
}
function mount(ctx, hello, token) {
  const {api,state} = ctx;
  let stopped = false, seq = hello.seq, pendingRefresh, readingTimer, refreshing = false, repeat = false;
  const ac = new AbortController();
  const on = (target, name, fn) => target.addEventListener(name, fn, {signal:ac.signal});
  const disposers = [];
  const tools = $('title-tools');
  if (desktop && tools) {
    const top = $('title').parentElement;
    const controls = [...top.children];
    tools.append(...controls.filter(el => el !== $('title')));
    top.hidden = true;
    disposers.push(() => {
      top.append(...controls);
      top.hidden = false;
    });
  }
  Object.assign(ctx, {root:$('desk'), external, download, onVoiceSent:() => host?.voiceSent?.()});
  shutdown = () => {
    host?.remember?.(null);
    stopped = true;
    clearInterval(pulse);
    clearInterval(changeCheck);
    clearTimeout(pendingRefresh);
    clearTimeout(readingTimer);
    ac.abort();
    for (const cleanup of disposers.reverse()) if (typeof cleanup === 'function') cleanup();
    ctx.close();
    host?.update?.({connected:false, unread:0, running:0, agents:0, processes:0, approvals:0, questions:0});
    for (const id of ['navigation','activity','transcript','compose']) $(id).replaceChildren();
    $('title').textContent = 'New chat';
    $('typing').hidden = true;
    $('model-effort').hidden = true;
    $('preferences').close();
    $('desk').hidden = true;
    $('login').hidden = false;
    $('notice').hidden = true;
    document.title = 'Hermes Clients';
    active = shutdown = null;
  };
  function presence(refreshActivity = false) {
    const session = reading() ? state.current?.id ?? null : null;
    if (state.online) api.post('/presence', {session,device}).then(() => {
      if (refreshActivity && session && !stopped && state.current?.id === session) return ctx.activity();
    }).catch(() => {});
  }
  function trackRead() {
    clearTimeout(readingTimer);
    readingTimer = setTimeout(() => {
      const {id, unread, lastId, readId} = state.current ?? {};
      const transcript = $('transcript');
      if (id && unread && lastId && lastId !== readId && reading() && !state.keepUnread &&
          transcript.scrollHeight - transcript.clientHeight - transcript.scrollTop < 64 && state.messages.at(-1)?.id === lastId) {
        ctx.meta(id,{readId:lastId}).catch(report);
      }
    }, 750);
  }
  function scheduleRefresh() {
    if (stopped) return;
    if (refreshing) { repeat = true; return; }
    if (pendingRefresh) return;
    pendingRefresh = setTimeout(async () => {
      pendingRefresh = null;
      refreshing = true;
      const previous = state.activity;
      try {
        await ctx.refresh();
        if (!stopped && previous !== state.activity) notices.refresh();
      } catch { if (!stopped) report(); }
      finally { refreshing = false; if (repeat) { repeat = false; scheduleRefresh(); } }
    }, 300);
  }
  let audio;
  function unlockAudio() {
    if (!$('alerts').checked || host?.configureAlerts || !window.AudioContext) return;
    try {
      audio ??= new AudioContext();
      if (audio.state === 'suspended') audio.resume().catch(() => {});
    } catch { /* Visual notifications still work without an audio device. */ }
  }
  on(document, 'pointerdown', unlockAudio);
  on(document, 'keydown', unlockAudio);
  disposers.push(() => audio?.close().catch(() => {}));
  ctx.chime = cue => {
    if (!$('alerts').checked || !cue) return;
    unlockAudio();
    if (audio?.state === 'running') playCue(audio, cue);
  };
  function muted(session) {
    return !$('alerts').checked || host?.configureAlerts || (reading() && state.current?.id === session);
  }
  const notices = conversationAlerts(state, ({session, cue}) => {
    if (muted(session)) return;
    const title = 'Hermes Clients';
    const body = cue === 'done' ? 'A chat is ready for review.' :
      cue === 'request' ? 'Hermes is waiting for your answer.' : 'A chat needs your attention.';
    if (host?.notify) host.notify({title, body, session, cue});
    else if (window.Notification?.permission === 'granted') {
      try {
        const notification = new Notification(title, {body, tag:`hermes-clients-${session}`, silent:!!cue});
        notification.onclick = () => { window.focus(); ctx.open(session).catch(report); };
      } catch {
        // Some mobile browsers only support banners through a service worker.
        notify(body);
      }
      ctx.chime(cue);
    }
  });
  function accept(event) {
    if (stopped) return;
    seq = event.seq;
    if (event.type === 'delta') {
      if (state.current?.id === event.session) {
        state.delta += event.text;
        ctx.publish('delta');
      }
      return;
    }
    if (!muted(event.session) && (event.type === 'done' || event.type === 'attention')) notices.receive(event);
    if (event.type === 'reset' || (event.type === 'done' && event.session === state.current?.id)) {
      state.delta = '';
      ctx.publish('delta');
    }
    scheduleRefresh();
  }
  async function stream() {
    let delay = 1000;
    while (!stopped) {
      try {
        await api.events(seq, device, accept, () => {
          delay = 1000;
          if (!state.online) {
            state.online = true;
            ctx.publish('connection');
            scheduleRefresh();
            Promise.resolve(ctx.flush()).catch(report);
          }
          presence();
        });
      } catch (error) {
        if (error.status === 401 || error.status === 403) {
          notify(error.message, true);
          state.online = false;
          ctx.publish('connection');
          return;
        }
      }
      if (stopped) break;
      state.online = false;
      ctx.publish('connection');
      await new Promise(resolve => setTimeout(resolve, delay));
      delay = Math.min(delay * 2, 15000);
    }
  }
  let checkingActivity = false;
  const changeCheck = setInterval(() => {
    if (state.online && !refreshing && !pendingRefresh && document.visibilityState === 'visible') {
      // The full pulse reports persistent failures.
      if (checkingActivity) return;
      checkingActivity = true;
      ctx.checkChanges().then(() => stopped ? null : ctx.activity())
        .then(() => { if (!stopped && !refreshing && !pendingRefresh) notices.refresh(); })
        .catch(() => {}).finally(() => { checkingActivity = false; });
    }
  }, 3000);
  const pulse = setInterval(() => {
    if (!state.online) return;
    presence();
    if (document.visibilityState === 'visible' || notices.waiting) scheduleRefresh();
  }, 20000);
  $('desk').hidden = false;
  $('desk').classList.remove('reading');
  $('login').hidden = true;
  $('address').textContent = api.origin;
  const silence = $('voice-silence');
  const voiceHelp = $('voice-help');
  const hint = 'Quick voice waits for speech before counting the pause.';
  silence.disabled = true;
  silence.value = '3';
  voiceHelp.textContent = hint;
  openOutbox(ctx.identity).then(async box => {
    if (stopped) return box.close();
    disposers.push(() => box.close());
    const saved = await box.silence();
    if (stopped) return;
    let seconds = Number.isInteger(saved) && saved >= 1 && saved <= 30 ? saved : 3;
    silence.value = String(seconds);
    silence.disabled = false;
    on(silence, 'change', async () => {
      if (!silence.checkValidity()) {
        silence.value = String(seconds);
        voiceHelp.textContent = 'Choose a whole number from 1 to 30 seconds.';
        return;
      }
      const value = silence.valueAsNumber;
      silence.disabled = true;
      try {
        await box.setSilence(value);
        seconds = value;
        if (!stopped) voiceHelp.textContent = hint;
      } catch {
        if (!stopped) {
          silence.value = String(seconds);
          voiceHelp.textContent = 'Could not save this setting.';
        }
      } finally { if (!stopped) silence.disabled = false; }
    });
  }).catch(() => { if (!stopped) voiceHelp.textContent = 'Voice settings are unavailable.'; });
  const preference = 'bridge-alerts:' + ctx.identity;
  const alerts = $('alerts');
  let alertRevision = 0, savingAlerts = false;
  alerts.disabled = false;
  alerts.checked = !host?.alertsEnabled && localStorage.getItem(preference) === 'true';
  const browserAlerts = browser && !host?.notify && !host?.configureAlerts;
  const alertHelp = host?.configureAlerts ?
    'Android keeps an encrypted Hermes server access token for background alerts until you turn them off. Alerts continue after disconnecting.' :
    'While this window is open, two falling notes mean ready for review. Three rising notes mean Hermes needs your answer.';
  ctx.syncAlerts = async () => {
    if (stopped || savingAlerts) return;
    if (browserAlerts) {
      const permission = window.Notification?.permission;
      if (permission !== 'granted') {
        alerts.checked = false;
        localStorage.removeItem(preference);
      }
      alerts.disabled = !window.Notification?.requestPermission;
      $('alert-detail').textContent = alerts.disabled ? 'Notifications are unavailable in this browser.' :
        permission === 'denied' ? 'Notifications are blocked. Allow them in your browser settings, then enable alerts here.' : alertHelp;
      return;
    }
    if (!host?.alertsEnabled) return;
    const revision = ++alertRevision;
    alerts.disabled = true;
    try {
      const enabled = await host.alertsEnabled(ctx.identity);
      if (!stopped && revision === alertRevision) alerts.checked = enabled;
    } catch {
      if (!stopped && revision === alertRevision) notify('Could not check Android notifications.', true);
    } finally {
      if (!stopped && revision === alertRevision) alerts.disabled = false;
    }
  };
  $('alert-detail').textContent = alertHelp;
  ctx.syncAlerts();
  on(window,'focus',ctx.syncAlerts);
  on(document,'visibilitychange',() => { if (!document.hidden) ctx.syncAlerts(); });
  on(alerts, 'change', async () => {
    const enabled = alerts.checked;
    if (enabled) unlockAudio();
    savingAlerts = alerts.disabled = true;
    ++alertRevision;
    try {
      if (host?.configureAlerts) await host.configureAlerts({url:api.origin, token:enabled ? token : '', identity:ctx.identity, enabled, device});
      else if (enabled && !host?.notify && (await window.Notification?.requestPermission()) !== 'granted') throw Error();
      if (!host?.alertsEnabled) localStorage.setItem(preference, String(enabled));
    } catch {
      if (!stopped) { alerts.checked = !enabled; notify('Notifications could not be changed.', true); }
    } finally {
      if (!stopped) { savingAlerts = alerts.disabled = false; ctx.syncAlerts(); }
    }
  });
  // A blank hash is the chat list on phones. A new draft has its own
  // entry until its first accepted send replaces it with the assigned ID.
  function restoreLocation() {
    const {session, message} = deepLink();
    if (!session && !browser) return;
    const list = !session && location.hash !== '#new';
    ctx.open(session, message, list ? 'list' : 'restore').catch(report);
  }
  ctx.subscribe((data, reason, detail) => {
    if (['open','new'].includes(reason)) {
      const params = new URLSearchParams();
      if (data.current) params.set('session', data.current.id);
      if (detail.jumpId != null) params.set('message', detail.jumpId);
      const hash = data.current ? '#' + params : browser ? '#new' : '#';
      if (['push','replace'].includes(detail.navigation) && hash !== location.hash) {
        if (browser && detail.navigation === 'push') history.pushState(null, '', hash);
        else history.replaceState(null, '', hash);
      }
      $('desk').classList.toggle('reading', detail.navigation !== 'list');
      presence(true);
    }
    if (['sessions','open','new'].includes(reason)) $('title').textContent = data.current?.title || 'New chat';
    if (['sessions','activity','connection'].includes(reason)) showCounts(data);
    const work = data.current && data.activity.sessions[data.current.id];
    const activeTurn = data.delta || (work?.running && !['queued','waiting'].includes(work.status));
    $('typing').hidden = !(data.online && data.current && activeTurn && !work?.requests?.length);
    if (reason === 'history') trackRead();
  });
  for (const [id, fn] of [['compose',mountComposer],['transcript',mountTranscript],['activity',mountActivity],['navigation',mountNavigation]]) {
    disposers.push(fn($(id),ctx));
  }
  on($('start'),'click', () => dispatch({type:'new'}).catch(report));
  on($('back'),'click', () => {
    const list = location.pathname + location.search;
    if (browser) {
      history.pushState(null, '', list);
      restoreLocation();
    } else {
      $('desk').classList.remove('reading');
      history.replaceState(null, '', list);
      presence();
    }
  });
  on($('reload'),'click', () => ctx.refresh().catch(report));
  function disconnect() {
    history.replaceState(null,'','#');
    shutdown();
    $('key').focus();
  }
  on($('disconnect'),'click', disconnect);
  on($('edit-server'),'click', () => {
    disconnect();
    $('origin').focus();
    $('origin').select();
  });
  on($('commands'),'click', () => ctx.palette());
  on($('settings'),'click', () => { ctx.syncAlerts(); $('preferences').showModal(); });
  if (browser) on(document, 'keydown', event => {
    if (event.key !== ',' || !(event.ctrlKey || event.metaKey) || event.shiftKey || event.altKey ||
        event.isComposing || event.defaultPrevented || document.querySelector('dialog[open]')) return;
    event.preventDefault();
    $('settings').click();
  });
  for (const id of ['inbox','global']) on($(id),'click', () => ctx.showActivity());
  on($('transcript'),'scroll',trackRead);
  on(window,'blur',() => { presence(); trackRead(); });
  on(window,'focus',() => { presence(); trackRead(); scheduleRefresh(); });
  on(document,'visibilitychange',() => { presence(); if (!document.hidden) scheduleRefresh(); });
  on(window,'hashchange',restoreLocation);
  on(window,'offline',() => { state.online = false; ctx.publish('connection'); });
  on(window,'online',async () => {
    try {
      const live = await api.get('/hello');
      if (stopped || live.identity !== hello.identity) return;
      if (!state.online) {
        state.online = true;
        ctx.publish('connection');
        await ctx.flush();
      }
      scheduleRefresh();
    } catch { /* The authenticated stream will reconnect. */ }
  });
  ctx.publish('sessions');
  ctx.publish('activity');
  ctx.publish('connection');
  stream().catch(report);
}

$('cancel').onclick = () => connecting?.close();
$('connect').onsubmit = event => {
  event.preventDefault();
  return connect($('origin').value.trim(), $('key').value);
};
function certificateError(code) {
  return ({ changed: 'Server certificate changed. Verify the replacement before forgetting the old certificate.',
    invalid: 'Invalid certificate. Check the server name and certificate validity dates.',
    cancelled: 'Connection cancelled. No token was sent.' })[code] || 'Could not verify the server. Check the address and network.';
}
async function connect(origin, token) {
  let problem;
  if (connecting || active) return;
  $('problem').textContent = '';
  function restoreForRetry() {
    if (!desktop) return;
    $('origin').value = origin;
    $('key').value = token;
    $('forget').hidden = !origin;
  }
  $('server-status').textContent = 'Connecting…';
  $('origin').readOnly = $('key').readOnly = $('forget').disabled = $('join').disabled = true;
  $('cancel').hidden = false;
  try {
    $('key').value = '';
    let pin;
    const transport = async (url, options) => {
      if (!pin) return fetch(url, options);
      const response = await fetch('bridge://app' + url.pathname + url.search, {
        ...options, headers: { ...options.headers, 'X-Bridge-Origin': url.origin, 'X-Bridge-Pin': pin },
      });
      if (response.headers.has('X-Bridge-TLS')) {
        problem = certificateError(response.headers.get('X-Bridge-TLS'));
        if (active?.api === client) {
          shutdown();
          restoreForRetry();
          $('problem').textContent = problem;
        }
      }
      return response;
    };
    const client = connecting = new WorkspaceClient(origin, token.trim(), desktop ? transport : undefined);
    if (desktop && client.origin.startsWith('https://')) {
      const result = await host.certificate('prepare', client.origin);
      pin = result.pin;
      if (pin || result.error === 'changed') $('forget').hidden = false;
      if (result.error) {
        problem = certificateError(result.error);
        throw Error();
      }
    }
    const hello = await connecting.get('/hello');
    if (hello.version !== 1 || typeof hello.identity !== 'string' || !hello.identity) throw Error();
    const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(connecting.origin + ':' + hello.identity));
    const identity = Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2,'0')).join('');
    const ctx = createSession(connecting, identity, notify);
    await ctx.refresh();
    const {session,message} = deepLink();
    active = ctx;
    mount(ctx, hello, token);
    if (desktop) {
      // Remember only the validated origin, never credentials or failed edits.
      $('origin').value = ctx.api.origin;
      try {
        localStorage.setItem(serverKey, ctx.api.origin);
        $('forget').hidden = false;
      } catch { notify('Could not save the server address.', true); }
    }
    host?.remember?.({origin:ctx.api.origin, token});
    if (session || (browser && location.hash === '#new')) await ctx.open(session,message,'restore').catch(report);
    for (const action of pending.splice(0)) await dispatch(action).catch(report);
  } catch (error) {
    shutdown?.();
    connecting?.close();
    restoreForRetry();
    if (browser && $('origin').value.trim() === origin && (error.status === 0 || error.status >= 500)) {
      $('key').value = token;
    }
    $('problem').textContent = problem || ([401, 403, 404, 503].includes(error.status) ? error.message :
      'Unable to connect. Check the server address, access token and Hermes Clients plugin permissions.');
  } finally {
    connecting = null;
    $('server-status').textContent = 'Disconnected';
    $('origin').readOnly = $('key').readOnly = $('forget').disabled = $('join').disabled = false;
    $('cancel').hidden = true;
    $('opening').hidden = true;
    $('connect').hidden = false;
  }
}

// Development reloads reuse only a validated connection from the same window.
if (desktop && host?.resume) {
  const saved = await host.resume();
  if (saved) await connect(saved.origin, saved.token);
}
// Only the hosted plugin can reuse a Webapp session. Never auto-submit form values.
if (browser && location.pathname === '/api/plugins/hermes-clients/ui/workspace.html') {
  $('connect').hidden = true;
  $('opening').hidden = false;
  connect(browser, '');
}
