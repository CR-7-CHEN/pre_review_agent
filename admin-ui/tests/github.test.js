import test from 'node:test';
import assert from 'node:assert/strict';
import { randomSecret } from '../src/github.js';

test('随机 Secret 为 64 位十六进制，且每次不同', () => {
  const fake = (bytes) => {
    for (let i = 0; i < bytes.length; i += 1) bytes[i] = Math.floor(Math.random() * 256);
    return bytes;
  };
  const a = randomSecret(fake);
  const b = randomSecret(fake);
  assert.match(a, /^[0-9a-f]{64}$/);
  assert.notEqual(a, b);
  assert.equal(randomSecret((bytes) => bytes.fill(255)), 'f'.repeat(64));
  assert.equal(randomSecret((bytes) => bytes.fill(1)), '01'.repeat(32));
});
