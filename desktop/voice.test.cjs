const test = require('node:test');
const assert = require('node:assert/strict');
const { EventEmitter } = require('node:events');
const { holdVoice, voiceShortcut } = require('./voice.cjs');

test('rebinding uses only allowed hold keys, keeps the previous binding on conflict and can turn off', () => {
  const registered = new Map(), events = [];
  const shortcuts = {
    register(combo, callback) {
      if (combo === 'Control+Alt+B') return false;
      registered.set(combo, callback);
      return true;
    },
    unregister: combo => registered.delete(combo),
  };
  const voice = holdVoice(key => {
    events.push(key);
    return Object.assign(new EventEmitter(), { kill: () => events.push('kill') });
  });
  const binding = voiceShortcut(shortcuts, key => voice.start(type => events.push(type), assert.fail, key), voice.stop);
  assert.ok(binding.set('V'));
  for (const invalid of ['T', 'Control+Alt+X', 'V;exit', 'B']) assert.equal(binding.set(invalid), false);
  assert.deepEqual([...registered.keys()], ['Control+Alt+V']);
  const old = registered.get('Control+Alt+V');
  old();
  assert.ok(binding.set('M'));
  old();
  assert.deepEqual([...registered.keys()], ['Control+Alt+M']);
  registered.get('Control+Alt+M')();
  assert.ok(binding.set('Off'));
  assert.equal(registered.size, 0);
  assert.deepEqual(events, ['V', 'voiceStart', 'kill', 'voiceStop', 'M', 'voiceStart', 'kill', 'voiceStop']);
});

test('a global hold starts once and ends in the same window on release or helper failure', () => {
  const events = [];
  const child = new EventEmitter();
  child.kill = () => events.push('kill');
  const voice = holdVoice(() => child);
  voice.start(type => events.push(type), () => events.push('unavailable'));
  voice.start(() => events.push('repeat'), () => events.push('unavailable'));
  assert.deepEqual(events, ['voiceStart']);
  child.emit('exit', 0);
  voice.stop();
  assert.deepEqual(events, ['voiceStart', 'voiceStop']);
  voice.start(type => events.push(type), () => events.push('unavailable'));
  child.emit('error', Error());
  child.emit('exit', 1);
  assert.deepEqual(events.slice(2), ['voiceStart', 'voiceStop', 'unavailable']);
});

test('canceling the hold kills its helper and stops once', () => {
  const events = [];
  const child = new EventEmitter();
  child.kill = () => events.push('kill');
  const voice = holdVoice(() => child);
  voice.start(type => events.push(type), () => events.push('unavailable'));
  voice.stop();
  child.emit('exit', null);
  assert.deepEqual(events, ['voiceStart', 'kill', 'voiceStop']);
});
