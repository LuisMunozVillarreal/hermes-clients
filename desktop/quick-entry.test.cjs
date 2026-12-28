const assert = require('node:assert/strict');
const test = require('node:test');
const { quickEntry } = require('./quick-entry.cjs');

for (const minimized of [true, false]) {
  test(`Quick Entry brings forward a ${minimized ? 'minimized' : 'background'} window before composing`, () => {
    const calls = [];
    quickEntry({
      isMinimized: () => minimized,
      restore: () => calls.push('restore'),
      show: () => calls.push('show'),
      focus: () => calls.push('focus'),
      webContents: { send: (...args) => calls.push(args) },
    });
    assert.deepEqual(calls, [
      ...(minimized ? ['restore'] : []), 'show', 'focus', ['bridge:compose'],
    ]);
  });
}
