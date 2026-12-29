const test = require('node:test');
const assert = require('node:assert/strict');
const { inspectPeer } = require('./trust.cjs');

const leaf = {
  fingerprint256: 'AA', subjectaltname: 'DNS:clients.test',
  valid_from: '2020-01-01', valid_to: '2099-01-01',
};
function check(pin, overrides = {}, error = 'DEPTH_ZERO_SELF_SIGNED_CERT') {
  return inspectPeer('clients.test', { authorized: !error, authorizationError: error,
    getPeerCertificate: () => ({ ...leaf, ...overrides }) }, pin);
}

test('unknown issuer needs explicit approval; a saved pin applies even to publicly trusted replacements', () => {
  assert.equal(check().approved, false);
  assert.equal(check('AA').approved, true);
  assert.equal(check(undefined, {}, null).approved, true);
  assert.equal(check('BB', {}, null).error, 'changed');
});

test('a pin cannot override name, date or other validation failures', () => {
  for (const pin of [undefined, 'AA']) {
    assert.equal(check(pin, { subjectaltname: 'DNS:other.test' }).error, 'invalid');
    assert.equal(check(pin, { valid_to: '2021-01-01' }).error, 'invalid');
    assert.equal(check(pin, { valid_from: '2098-01-01' }).error, 'invalid');
    assert.equal(check(pin, {}, 'CERT_REVOKED').error, 'invalid');
  }
});
