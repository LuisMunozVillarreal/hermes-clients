// Use the same completion criteria as the chat list. A message can finish
// while delegated work or a background process is still running.
export function readyForReview(s, work) {
  const finished = items => Array.isArray(items) && items.every(item =>
    /^(completed|finished|failed|exited|stopped|cancelled|killed|done)$/i.test(item.status));
  return s.unread > 0 && s.firstUnreadId && work?.running === false && work.status === 'idle' && !work.tool &&
    Array.isArray(work.requests) && !work.requests.length && finished(work.agents) && finished(work.processes);
}

export function conversationAlerts(state, notify) {
  const pending = new Set(), sent = new Map();
  const snoozed = chat => chat?.snooze > Date.now() / 1000;
  function receive({type, session, quiet, request}) {
    if (quiet || !session || snoozed(state.sessions.find(s => s.id === session))) return;
    if (type === 'done') pending.add(session);
    if (type === 'attention') {
      pending.delete(session);
      notify({session, cue:request ? 'request' : null});
    }
  }
  function refresh() {
    if (!state.online) return;
    for (const session of pending) {
      const chat = state.sessions.find(s => s.id === session);
      const work = state.activity.sessions[session];
      if (!chat?.unread || snoozed(chat) || chat.lastId === sent.get(session)) {
        pending.delete(session);
      } else if (readyForReview(chat, work)) {
        pending.delete(session);
        sent.set(session, chat.lastId);
        notify({session, cue:'done'});
      }
    }
  }
  return {receive, refresh, get waiting() { return pending.size > 0; }};
}

// Short falling pair for a reply; rising triplet for a decision. No network
// or media permissions. Use a ramp on both ends so the notes don't click.
export function playCue(audio, cue) {
  const tones = cue === 'done' ? [784, 523] : cue === 'request' ? [523, 659, 880] : [];
  const start = audio.currentTime;
  tones.forEach((hz, index) => {
    const note = audio.createOscillator(), gain = audio.createGain();
    const at = start + index * 0.135;
    note.frequency.value = hz;
    gain.gain.setValueAtTime(0, at);
    gain.gain.linearRampToValueAtTime(0.12, at + 0.012);
    gain.gain.exponentialRampToValueAtTime(0.0001, at + 0.22);
    note.connect(gain).connect(audio.destination);
    note.start(at);
    note.stop(at + 0.23);
  });
}
