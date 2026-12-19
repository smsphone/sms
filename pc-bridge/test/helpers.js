// Общие помощники тестов: «телефон», «браузер», чтение SSE. Тестов здесь нет.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { startServer } from '../lib/app.js';
import { newKeyPair, sharedSecret, deriveKeys, seal, open, unb64u, b64u, sha256, AAD, headerKey, headerMac } from '../lib/crypto.js';

export const JSON_H = { 'Content-Type': 'application/json' };
export const CHROME_WIN = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36';
export const CONFIRM = '/api/v1/pair/confirm';

export const postTo = (base, p, body, headers = {}) => fetch(base + p, { method: 'POST', headers: { ...JSON_H, ...headers }, body: JSON.stringify(body) });

/** Заголовки телефона: id и подпись X-Phonepc-Auth = ts.b64url(HMAC(headerKey(K), "POST|path|ts|length")). */
export function phoneHeaders(deviceId, k, p, length, ts = Date.now()) {
  return { 'X-Phonepc-Device': deviceId, 'X-Phonepc-Auth': `${ts}.${b64u(headerMac(headerKey(k), 'POST', p, String(ts), length))}` };
}

/** «Телефон»: зашифрованный запрос и расшифровка ответа (AAD ответа содержит nonce запроса). */
export function phoneClient(base, deviceId, k) {
  const envelope = (p, msg) => ({ d: deviceId, ...seal(k, AAD.request(p), msg) });
  async function call(p, msg) {
    const env = envelope(p, msg);
    // Как настоящий телефон: id и подпись в заголовках, чтобы сервер принял большое тело (sync/messages).
    const length = Buffer.byteLength(JSON.stringify(env));
    const res = await postTo(base, p, env, phoneHeaders(deviceId, k, p, length));
    const body = await res.json();
    if (res.status !== 200) return { status: res.status, body };
    assert.equal(open(k, 'phonepc1 resp ' + p, body.n, body.c), null, 'ответ без nonce запроса не открывается');
    return { status: 200, body: JSON.parse(open(k, AAD.response(p, env.n), body.n, body.c).toString('utf8')), env };
  }
  return { envelope, call };
}

/** Полное подключение первого телефона: start (commit + код настройки) → reveal → confirm. */
export async function pairPhone(base, name, setup) {
  const phone = newKeyPair();
  let r = await postTo(base, '/api/v1/pair/start', { commit: b64u(sha256(phone.pub)), name, setup });
  assert.equal(r.status, 200);
  const { pairId, serverPub } = await r.json();
  const sPub = unb64u(serverPub);
  const { k, sas } = deriveKeys(sharedSecret(phone.ecdh, sPub), phone.pub, sPub);
  r = await postTo(base, '/api/v1/pair/reveal', { pairId, pub: b64u(phone.pub) });
  assert.equal(r.status, 200);
  const client = phoneClient(base, pairId, k);
  const res = await client.call(CONFIRM, { ts: Date.now(), name });
  assert.deepEqual(res.body, { ok: true, deviceId: pairId });
  return { pairId, k, sas, ...client };
}

/** Войти браузером: login/start → телефон approve → login/wait. */
export async function browserLogin(base, phoneCall, ua) {
  const headers = ua ? { 'User-Agent': ua } : {};
  let r = await postTo(base, '/api/v1/login/start', {}, headers);
  assert.equal(r.status, 200);
  const login = await r.json();
  const waitP = fetch(`${base}/api/v1/login/wait?sid=${encodeURIComponent(login.sid)}`, { headers });
  const res = await phoneCall('/api/v1/approve', { ts: Date.now(), code: login.code });
  assert.deepEqual(res.body, { ok: true });
  r = await waitP;
  assert.deepEqual(await r.json(), { approved: true, expired: false });
  return { cookie: cookieFrom(r), login };
}

export function cookieFrom(res) {
  const sc = res.headers.get('set-cookie');
  assert.ok(sc, 'нет Set-Cookie');
  assert.match(sc, /HttpOnly/);
  assert.match(sc, /SameSite=Strict/);
  assert.match(sc, /Path=\//);
  assert.match(sc, /Max-Age=2592000/);
  return sc.split(';')[0];
}

/** Читатель SSE: ждём нужное событие. */
export function sseReader(body) {
  const reader = body.getReader();
  const dec = new TextDecoder();
  let buf = '';
  return {
    async next(type, timeoutMs = 5000) {
      const deadline = Date.now() + timeoutMs;
      for (;;) {
        let i;
        while ((i = buf.indexOf('\n\n')) >= 0) {
          const block = buf.slice(0, i);
          buf = buf.slice(i + 2);
          const ev = /^event: (.+)$/m.exec(block)?.[1];
          const data = /^data: (.+)$/m.exec(block)?.[1];
          if (type === ':' && /^:/m.test(block)) return block;
          if (ev === type) return JSON.parse(data);
        }
        if (Date.now() > deadline) throw new Error('SSE: не дождались ' + type);
        const { value, done } = await reader.read();
        if (done) return null;
        buf += dec.decode(value, { stream: true });
      }
    },
    cancel: () => reader.cancel().catch(() => {}),
  };
}

// ---------- несколько телефонов ----------

/** Начать подключение телефона до pair/reveal включительно (setup — только для первого телефона). */
export async function startPhone(base, name, setup) {
  const phone = newKeyPair();
  let r = await postTo(base, '/api/v1/pair/start', { commit: b64u(sha256(phone.pub)), name, setup });
  assert.equal(r.status, 200);
  const { pairId, serverPub } = await r.json();
  const sPub = unb64u(serverPub);
  const { k, sas } = deriveKeys(sharedSecret(phone.ecdh, sPub), phone.pub, sPub);
  r = await postTo(base, '/api/v1/pair/reveal', { pairId, pub: b64u(phone.pub) });
  assert.equal(r.status, 200);
  return { pairId, k, sas, ...phoneClient(base, pairId, k) };
}


/** Код настройки в журнал тестов не печатаем. */
export const quiet = () => {};

/** Сервер на случайном порту с временной папкой данных; всё убирается после теста. setup() — текущий код настройки. */
export async function tempServer(t, opts = {}) {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-test-'));
  const srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet, ...opts });
  t.after(() => { srv.server.close(); fs.rmSync(dataDir, { recursive: true, force: true }); });
  const scheme = opts.tls ? 'https' : 'http';
  return { srv, dataDir, base: `${scheme}://127.0.0.1:${srv.port}`, setup: () => srv.app.setupCode() };
}

