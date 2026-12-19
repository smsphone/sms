import { test } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import {
  newKeyPair, sharedSecret, deriveKeys, seal, open, b64u, unb64u, safeEqual, AAD,
} from '../lib/crypto.js';

test('ECDH: обе стороны получают одинаковые Z, K и код сверки', () => {
  const phone = newKeyPair();
  const server = newKeyPair();
  assert.equal(phone.pub.length, 65);
  assert.equal(phone.pub[0], 4);
  const z1 = sharedSecret(phone.ecdh, server.pub);
  const z2 = sharedSecret(server.ecdh, phone.pub);
  assert.deepEqual(z1, z2);
  const a = deriveKeys(z1, phone.pub, server.pub);
  const b = deriveKeys(z2, phone.pub, server.pub);
  assert.deepEqual(a.k, b.k);
  assert.equal(a.k.length, 32);
  assert.match(a.sas, /^\d{6}$/);
  assert.equal(a.sas, b.sas);
});

test('конверт: туда и обратно, подмена и чужой AAD отклоняются', () => {
  const k = crypto.randomBytes(32);
  const env = seal(k, AAD.request('/api/v1/events'), { ts: 1, events: [] });
  assert.equal(unb64u(env.n).length, 12);
  const plain = open(k, AAD.request('/api/v1/events'), env.n, env.c);
  assert.deepEqual(JSON.parse(plain.toString('utf8')), { ts: 1, events: [] });

  assert.equal(open(k, AAD.request('/api/v1/hello'), env.n, env.c), null, 'другой путь');
  assert.equal(open(k, AAD.response('/api/v1/events', env.n), env.n, env.c), null, 'AAD ответа');
  assert.equal(open(crypto.randomBytes(32), AAD.request('/api/v1/events'), env.n, env.c), null, 'чужой ключ');
  const ct = unb64u(env.c);
  ct[0] ^= 1;
  assert.equal(open(k, AAD.request('/api/v1/events'), env.n, b64u(ct)), null, 'испорченный шифротекст');
  assert.equal(open(k, AAD.request('/api/v1/events'), 'AAAA', env.c), null, 'короткий nonce');
  assert.equal(open(k, AAD.request('/api/v1/events'), env.n, '!!!'), null, 'не base64url');
});

test('неверная точка отклоняется', () => {
  const server = newKeyPair();
  const bad = Buffer.alloc(65, 1);
  bad[0] = 4;
  assert.throws(() => sharedSecret(server.ecdh, bad));
  assert.throws(() => sharedSecret(server.ecdh, Buffer.alloc(33, 2)));
});

test('WebCrypto даёт те же Z и K, что node:crypto (независимая проверка)', async () => {
  const phone = newKeyPair();
  const server = newKeyPair();
  const subtle = crypto.webcrypto.subtle;
  const jwk = (kp) => ({
    kty: 'EC', crv: 'P-256',
    x: b64u(kp.pub.subarray(1, 33)), y: b64u(kp.pub.subarray(33)), d: b64u(kp.priv),
  });
  const priv = await subtle.importKey('jwk', jwk(phone), { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
  const pub = await subtle.importKey('raw', server.pub, { name: 'ECDH', namedCurve: 'P-256' }, false, []);
  const z = Buffer.from(await subtle.deriveBits({ name: 'ECDH', public: pub }, priv, 256));
  assert.deepEqual(z, sharedSecret(server.ecdh, phone.pub));

  const salt = Buffer.concat([phone.pub, server.pub]);
  const ikm = await subtle.importKey('raw', z, 'HKDF', false, ['deriveBits']);
  const k = Buffer.from(await subtle.deriveBits({ name: 'HKDF', hash: 'SHA-256', salt, info: Buffer.from('phonepc1 key') }, ikm, 256));
  assert.deepEqual(k, deriveKeys(z, phone.pub, server.pub).k);
});

test('safeEqual', () => {
  assert.equal(safeEqual('abc', 'abc'), true);
  assert.equal(safeEqual('abc', 'abd'), false);
  assert.equal(safeEqual('abc', 'abcd'), false);
  assert.equal(safeEqual('abc', undefined), false);
});
