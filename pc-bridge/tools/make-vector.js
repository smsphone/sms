#!/usr/bin/env node
// Генерирует test/vector.json — детерминированный вектор совместимости phonepc1 для клиента на телефоне.
// Запуск: node tools/make-vector.js  (результат всегда один и тот же).
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { newKeyPair, sharedSecret, deriveKeys, seal, b64u, sha256, AAD, headerKey, headerMac } from '../lib/crypto.js';

// Закрытые ключи — SHA-256 от фиксированных строк (оба меньше порядка кривой).
const label = (s) => crypto.createHash('sha256').update(s).digest('hex');

export function buildVector() {
  const phone = newKeyPair(label('phonepc1 test vector phone'));
  const server = newKeyPair(label('phonepc1 test vector server'));
  const z = sharedSecret(server.ecdh, phone.pub);
  const { salt, k, sasRaw, sas } = deriveKeys(z, phone.pub, server.pub);

  const deviceId = b64u(Buffer.from('000102030405060708090a0b0c0d0e0f', 'hex'));
  const path_ = '/api/v1/events';
  const nonce = '000102030405060708090a0b';
  const plaintext = '{"ts":1766140000000,"events":[]}';
  const aad = AAD.request(path_);
  const env = seal(k, aad, plaintext, Buffer.from(nonce, 'hex'));

  // Подтверждение подключения с телефона: d = pairId, ключ K заявки.
  const confirmPath = '/api/v1/pair/confirm';
  const confirmNonce = '303132333435363738393a3b';
  const confirmPlain = '{"ts":1766140000000,"name":"Test"}';
  const confirm = seal(k, AAD.request(confirmPath), confirmPlain, Buffer.from(confirmNonce, 'hex'));
  const confirmRespNonce = '404142434445464748494a4b';
  const confirmRespPlain = `{"ok":true,"deviceId":"${deviceId}"}`;
  const confirmResp = seal(k, AAD.response(confirmPath, confirm.n), confirmRespPlain, Buffer.from(confirmRespNonce, 'hex'));

  // Ответ на запрос /api/v1/events из envelope: AAD содержит nonce запроса.
  const respNonce = '202122232425262728292a2b';
  const respPlain = '{"ok":true,"accepted":0}';
  const resp = seal(k, AAD.response(path_, env.n), respPlain, Buffer.from(respNonce, 'hex'));

  return {
    comment: 'phonepc1 interop vector. Keys/bytes are hex; pubs and ciphertexts are base64url without padding (as on the wire). ciphertext = AES-256-GCM(ciphertext||tag16). commit = SHA-256(phonePub). Response AAD = \'phonepc1 resp \' + path + \' \' + request n.',
    phonePriv: phone.priv.toString('hex'),
    phonePub: b64u(phone.pub),
    serverPriv: server.priv.toString('hex'),
    serverPub: b64u(server.pub),
    z: z.toString('hex'),
    salt: salt.toString('hex'),
    k: k.toString('hex'),
    sasRaw: sasRaw.toString('hex'),
    sas,
    commit: b64u(sha256(phone.pub)),
    commitHex: sha256(phone.pub).toString('hex'),
    path: path_,
    nonce,
    aad,
    plaintext,
    ciphertextB64url: env.c,
    envelope: { d: deviceId, n: env.n, c: env.c },
    pairConfirm: {
      path: confirmPath, aad: AAD.request(confirmPath), nonce: confirmNonce, plaintext: confirmPlain,
      envelope: { d: deviceId, n: confirm.n, c: confirm.c },
      response: { aad: AAD.response(confirmPath, confirm.n), nonce: confirmRespNonce, plaintext: confirmRespPlain, n: confirmResp.n, c: confirmResp.c },
    },
    response: { requestNonce: env.n, aad: AAD.response(path_, env.n), nonce: respNonce, plaintext: respPlain, n: resp.n, c: resp.c },
    // Заголовок X-Phonepc-Auth: ts + "." + b64url(HMAC-SHA256(HKDF(K, "", "phonepc1 header"), "POST|path|ts|length")).
    header: {
      method: 'POST', path: '/api/v1/sync/messages', ts: '1766140000000', length: 123456,
      hk: headerKey(k).toString('hex'),
      value: '1766140000000.' + b64u(headerMac(headerKey(k), 'POST', '/api/v1/sync/messages', '1766140000000', 123456)),
    },
  };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const out = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'test', 'vector.json');
  fs.writeFileSync(out, JSON.stringify(buildVector(), null, 2) + '\n');
  console.log('записано:', out);
}
