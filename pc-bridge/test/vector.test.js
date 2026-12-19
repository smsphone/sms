// Проверка вектора совместимости test/vector.json: пересчитываем всё с нуля
// и через node:crypto, и через WebCrypto. Этот же файл использует клиент на телефоне.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';

const v = JSON.parse(fs.readFileSync(fileURLToPath(new URL('./vector.json', import.meta.url)), 'utf8'));
const hex = (s) => Buffer.from(s, 'hex');
const b64 = (s) => Buffer.from(s, 'base64url');

test('vector.json: открытые ключи, Z, salt, K, код сверки (node:crypto)', () => {
  const phone = crypto.createECDH('prime256v1');
  phone.setPrivateKey(hex(v.phonePriv));
  const server = crypto.createECDH('prime256v1');
  server.setPrivateKey(hex(v.serverPriv));

  const phonePub = phone.getPublicKey(null, 'uncompressed');
  const serverPub = server.getPublicKey(null, 'uncompressed');
  assert.equal(phonePub.toString('base64url'), v.phonePub);
  assert.equal(serverPub.toString('base64url'), v.serverPub);

  const z = phone.computeSecret(serverPub);
  assert.equal(z.toString('hex'), v.z);
  assert.equal(server.computeSecret(phonePub).toString('hex'), v.z);

  const salt = Buffer.concat([phonePub, serverPub]);
  assert.equal(salt.toString('hex'), v.salt);
  const k = Buffer.from(crypto.hkdfSync('sha256', z, salt, 'phonepc1 key', 32));
  assert.equal(k.toString('hex'), v.k);
  const s = Buffer.from(crypto.hkdfSync('sha256', z, salt, 'phonepc1 sas', 4));
  assert.equal(s.toString('hex'), v.sasRaw);
  assert.equal(String(s.readUInt32BE(0) % 1000000).padStart(6, '0'), v.sas);
});

test('vector.json: конверт запроса /api/v1/events (node:crypto)', () => {
  assert.equal(v.aad, 'phonepc1 /api/v1/events');
  assert.equal(v.nonce, '000102030405060708090a0b');
  assert.equal(v.plaintext, '{"ts":1766140000000,"events":[]}');
  const c = crypto.createCipheriv('aes-256-gcm', hex(v.k), hex(v.nonce));
  c.setAAD(Buffer.from(v.aad));
  const ct = Buffer.concat([c.update(v.plaintext, 'utf8'), c.final(), c.getAuthTag()]);
  assert.equal(ct.toString('base64url'), v.ciphertextB64url);
  assert.equal(v.envelope.n, hex(v.nonce).toString('base64url'));
  assert.equal(v.envelope.c, v.ciphertextB64url);
  assert.equal(b64(v.envelope.d).length, 16);
});

function gcmOpen(n, c, aad) {
  const ct = b64(c);
  const d = crypto.createDecipheriv('aes-256-gcm', hex(v.k), b64(n));
  d.setAAD(Buffer.from(aad));
  d.setAuthTag(ct.subarray(ct.length - 16));
  return Buffer.concat([d.update(ct.subarray(0, ct.length - 16)), d.final()]).toString('utf8');
}

function gcmSeal(nonceHex, plaintext, aad) {
  const c = crypto.createCipheriv('aes-256-gcm', hex(v.k), hex(nonceHex));
  c.setAAD(Buffer.from(aad));
  return Buffer.concat([c.update(plaintext, 'utf8'), c.final(), c.getAuthTag()]).toString('base64url');
}

test('vector.json: commit = SHA-256(phonePub)', () => {
  const h = crypto.createHash('sha256').update(b64(v.phonePub)).digest();
  assert.equal(h.toString('base64url'), v.commit);
  assert.equal(h.toString('hex'), v.commitHex);
});

test('vector.json: запрос pair/confirm и ответ на него', () => {
  const pc = v.pairConfirm;
  assert.equal(pc.path, '/api/v1/pair/confirm');
  assert.equal(pc.aad, 'phonepc1 /api/v1/pair/confirm');
  assert.equal(pc.nonce, '303132333435363738393a3b');
  assert.equal(pc.plaintext, '{"ts":1766140000000,"name":"Test"}');
  assert.equal(pc.envelope.d, v.envelope.d);
  assert.equal(pc.envelope.n, hex(pc.nonce).toString('base64url'));
  assert.equal(gcmSeal(pc.nonce, pc.plaintext, pc.aad), pc.envelope.c);
  assert.equal(pc.response.aad, 'phonepc1 resp /api/v1/pair/confirm ' + pc.envelope.n);
  assert.equal(gcmOpen(pc.response.n, pc.response.c, pc.response.aad), pc.response.plaintext);
  assert.equal(JSON.parse(pc.response.plaintext).deviceId, pc.envelope.d);
  assert.equal(b64(pc.response.n).toString('hex'), pc.response.nonce);
});

test('vector.json: ответ на /api/v1/events привязан к nonce запроса', () => {
  const r = v.response;
  assert.equal(r.requestNonce, 'AAECAwQFBgcICQoL');
  assert.equal(r.requestNonce, v.envelope.n);
  assert.equal(r.aad, 'phonepc1 resp /api/v1/events AAECAwQFBgcICQoL');
  assert.equal(gcmOpen(r.n, r.c, r.aad), r.plaintext);
  assert.equal(b64(r.n).toString('hex'), r.nonce);
  assert.throws(() => gcmOpen(r.n, r.c, 'phonepc1 resp /api/v1/events'), 'без nonce запроса не расшифровывается');
});

test('vector.json: независимый пересчёт через WebCrypto', async () => {
  const subtle = crypto.webcrypto.subtle;
  const pub = b64(v.phonePub);
  const jwk = { kty: 'EC', crv: 'P-256', x: pub.subarray(1, 33).toString('base64url'), y: pub.subarray(33).toString('base64url'), d: hex(v.phonePriv).toString('base64url') };
  const priv = await subtle.importKey('jwk', jwk, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
  const serverPub = await subtle.importKey('raw', b64(v.serverPub), { name: 'ECDH', namedCurve: 'P-256' }, false, []);
  const z = Buffer.from(await subtle.deriveBits({ name: 'ECDH', public: serverPub }, priv, 256));
  assert.equal(z.toString('hex'), v.z);

  const ikm = await subtle.importKey('raw', z, 'HKDF', false, ['deriveBits']);
  const k = Buffer.from(await subtle.deriveBits({ name: 'HKDF', hash: 'SHA-256', salt: hex(v.salt), info: Buffer.from('phonepc1 key') }, ikm, 256));
  assert.equal(k.toString('hex'), v.k);

  const key = await subtle.importKey('raw', k, 'AES-GCM', false, ['encrypt']);
  const ct = Buffer.from(await subtle.encrypt({ name: 'AES-GCM', iv: hex(v.nonce), additionalData: Buffer.from(v.aad), tagLength: 128 }, key, Buffer.from(v.plaintext)));
  assert.equal(ct.toString('base64url'), v.ciphertextB64url);
});

test('vector.json совпадает с генератором tools/make-vector.js', async () => {
  const { buildVector } = await import('../tools/make-vector.js');
  assert.deepEqual(buildVector(), v);
});
