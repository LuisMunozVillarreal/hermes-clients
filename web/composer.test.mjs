import assert from 'node:assert/strict';
import { test } from 'node:test';
import { speechGate } from './composer.js';

test('initial silence or an isolated click cannot trigger a quick voice send', () => {
  const sample = speechGate();
  for (let ms = 0; ms <= 8000; ms += 50) {
    assert.equal(sample(ms, ms === 2000 ? 0.6 : 0), false);
  }
});

test('default three seconds of silence restart after more speech', () => {
  const sample = speechGate();
  for (let ms = 0; ms < 5300; ms += 50) {
    assert.equal(sample(ms, ms <= 200 || ms === 2300 ? 0.2 : 0), false);
  }
  assert.equal(sample(5300, 0), true);
});

test('a custom cutoff still requires speech and continuous sampling', () => {
  const sample = speechGate(1);
  for (let ms = 0; ms <= 200; ms += 50) sample(ms, 0.25);
  for (let ms = 2000; ms < 3000; ms += 50) assert.equal(sample(ms, 0), false);
  assert.equal(sample(3000, 0), true);
});
