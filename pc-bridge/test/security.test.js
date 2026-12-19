// Проверки защиты: код настройки первого телефона (S1), браузер только по HTTPS (S2),
// права владельца (S5), подключение только как JSON и маленькие тела без опознания (S6).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import https from 'node:https';
import { execFileSync } from 'node:child_process';
import { newKeyPair, b64u, sha256 } from '../lib/crypto.js';
import { SETUP_TRIES } from '../lib/setup.js';
import { JSON_H, postTo, pairPhone, startPhone, browserLogin, tempServer, CONFIRM } from './helpers.js';

const commit = () => b64u(sha256(newKeyPair().pub));

// ---------- S1: код настройки ----------

test('S1: свободный сервер занимается только с кодом настройки', async (t) => {
  const { base, dataDir, setup } = await tempServer(t);
  const file = path.join(dataDir, 'setup-code');
  const code = setup();
  assert.match(code, /^\d{6}$/);
  assert.equal(fs.readFileSync(file, 'utf8').trim(), code);
  assert.equal(fs.statSync(file).mode & 0o777, 0o600);

  let r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'Телефон 1' });
  assert.equal(r.status, 403);
  assert.deepEqual(await r.json(), { error: 'setup_required' });

  // Неверный код: SETUP_TRIES попыток, потом код меняется (и в файле тоже).
  const wrong = code === '000000' ? '000001' : '000000';
  for (let i = 0; i < SETUP_TRIES; i++) {
    r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'Телефон 1', setup: wrong });
    assert.equal(r.status, 403);
    assert.deepEqual(await r.json(), { error: 'setup_wrong' });
  }
  const rotated = setup();
  assert.notEqual(rotated, code, 'после 5 неверных попыток код сменился');
  assert.equal(fs.readFileSync(file, 'utf8').trim(), rotated);
  r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'Телефон 1', setup: code });
  assert.equal(r.status, 403, 'старый код больше не действует');

  // Верный код (с пробелами, как его вводят с экрана) — подключение проходит, код израсходован.
  const p1 = await pairPhone(base, 'Телефон 1', rotated.slice(0, 3) + ' ' + rotated.slice(3));
  assert.equal(setup(), null);
  assert.equal(fs.existsSync(file), false);

  // Следующим телефонам код не нужен: их разрешает владелец.
  const p2 = await startPhone(base, 'Телефон 2');
  let res = await p1.call('/api/v1/devices/approve', { ts: Date.now(), pairId: p2.pairId });
  assert.deepEqual(res.body, { ok: true, state: 'waiting' });
  res = await p2.call(CONFIRM, { ts: Date.now(), name: 'Телефон 2' });
  assert.deepEqual(res.body, { ok: true, deviceId: p2.pairId });
});

test('S1: код настройки появляется при старте пустого сервера и после удаления последнего телефона', async (t) => {
  const { base, setup } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  assert.equal(setup(), null);
  const res = await p1.call('/api/v1/unpair', { ts: Date.now() });
  assert.deepEqual(res.body, { ok: true });
  assert.match(setup(), /^\d{6}$/);
  const r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'Телефон 2' });
  assert.deepEqual(await r.json(), { error: 'setup_required' });
});

// ---------- S2: браузер только по HTTPS ----------

/** Вход браузера с заданными заголовками (через прокси и т.п.). Возвращает ответ login/wait. */
async function loginWith(base, phoneCall, headers) {
  let r = await postTo(base, '/api/v1/login/start', {}, headers);
  assert.equal(r.status, 200);
  const login = await r.json();
  const waitP = fetch(`${base}/api/v1/login/wait?sid=${encodeURIComponent(login.sid)}`, { headers });
  const res = await phoneCall('/api/v1/approve', { ts: Date.now(), code: login.code });
  assert.deepEqual(res.body, { ok: true });
  r = await waitP;
  assert.deepEqual(await r.json(), { approved: true, expired: false });
  return r;
}

test('S2: по обычному HTTP из сети браузеру нельзя, телефону можно', async (t) => {
  // loopback: () => false — так выглядит запрос с другого компьютера в сети.
  const { base, setup } = await tempServer(t, { loopback: () => false });
  let r = await fetch(base + '/');
  assert.equal(r.status, 403);
  assert.match(r.headers.get('content-type'), /text\/html/);
  const page = await r.text();
  assert.match(page, /Откройте страницу по HTTPS/);
  assert.match(page, /TLS_CERT/);
  assert.doesNotMatch(page, /<script|<style|style=/, 'страница без встроенных скриптов и стилей');
  r = await fetch(base + '/index.html');
  assert.equal(r.status, 403);
  r = await fetch(base + '/app.js');
  assert.equal(r.status, 200, 'скрипты без данных отдаются');

  r = await fetch(base + '/api/v1/state');
  assert.equal(r.status, 403);
  assert.deepEqual(await r.json(), { error: 'https_required' });

  // Телефон работает по HTTP: его запросы зашифрованы самим приложением.
  const phone = await pairPhone(base, 'Телефон 1', setup());
  const res = await phone.call('/api/v1/hello', { ts: Date.now() });
  assert.equal(res.status, 200);
  assert.equal(res.body.ok, true);
  const phoneDevices = await phone.call('/api/v1/devices', { ts: Date.now() });
  assert.equal(phoneDevices.status, 200, 'общий путь /devices: телефону можно');

  r = await postTo(base, '/api/v1/login/start', {});
  assert.equal(r.status, 403);
  assert.deepEqual(await r.json(), { error: 'https_required' });
  r = await fetch(base + '/api/v1/login/wait?sid=x');
  assert.equal(r.status, 403);
  r = await fetch(base + '/api/v1/events');
  assert.equal(r.status, 403);
  r = await postTo(base, '/api/v1/devices/approve', { pairId: 'x' });
  assert.equal(r.status, 403, 'браузерный вариант общего пути — тоже только по HTTPS');
  r = await postTo(base, '/api/v1/logout', {});
  assert.equal(r.status, 403);
});

test('S2: через прокси на этой машине с X-Forwarded-Proto: https — можно, cookie с Secure', async (t) => {
  const { base, setup } = await tempServer(t, { loopback: () => true });
  const phone = await pairPhone(base, 'Телефон 1', setup());
  const viaHttps = { 'X-Forwarded-Proto': 'https', 'X-Forwarded-For': '192.168.0.20' };
  let r = await fetch(base + '/', { headers: viaHttps });
  assert.equal(r.status, 200);
  r = await loginWith(base, phone.call, viaHttps);
  assert.match(r.headers.get('set-cookie'), /; Secure/);

  const viaHttp = { 'X-Forwarded-Proto': 'http', 'X-Forwarded-For': '192.168.0.20' };
  r = await fetch(base + '/', { headers: viaHttp });
  assert.equal(r.status, 403, 'прокси с обычным HTTP — нельзя');
  r = await fetch(base + '/api/v1/state', { headers: { 'X-Forwarded-For': '192.168.0.20' } });
  assert.equal(r.status, 403, 'прокси без X-Forwarded-Proto — нельзя');
});

test('S2: напрямую с этой машины можно и по HTTP (без Secure); BROWSER_HTTP=allow разрешает HTTP', async (t) => {
  const local = await tempServer(t);
  let r = await fetch(local.base + '/');
  assert.equal(r.status, 200);
  const phone = await pairPhone(local.base, 'Телефон 1', local.setup());
  r = await loginWith(local.base, phone.call, {});
  assert.doesNotMatch(r.headers.get('set-cookie'), /Secure/);

  const open = await tempServer(t, { loopback: () => false, browserHttp: 'allow' });
  r = await fetch(open.base + '/');
  assert.equal(r.status, 200);
  r = await fetch(open.base + '/api/v1/state');
  assert.equal(r.status, 200);
});

/** Самоподписанный сертификат для 127.0.0.1 (openssl); нет openssl — null. */
function selfSigned(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-tls-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  try {
    execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1', '-nodes',
      '-subj', '/CN=127.0.0.1', '-days', '1', '-keyout', path.join(dir, 'key.pem'), '-out', path.join(dir, 'cert.pem')], { stdio: 'ignore' });
  } catch { return null; }
  return { cert: fs.readFileSync(path.join(dir, 'cert.pem')), key: fs.readFileSync(path.join(dir, 'key.pem')) };
}

/** HTTPS-запрос к своему самоподписанному серверу. */
function httpsRequest(base, p, { method = 'GET', headers = {}, body } = {}) {
  return new Promise((resolve, reject) => {
    const req = https.request(base + p, { method, headers, rejectUnauthorized: false }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, text: Buffer.concat(chunks).toString('utf8') }));
    });
    req.on('error', reject);
    req.end(body);
  });
}

test('S2: встроенный TLS — страница из сети открывается, cookie с Secure', async (t) => {
  const tls = selfSigned(t);
  if (!tls) { t.skip('нет openssl'); return; }
  const { base, setup } = await tempServer(t, { tls, loopback: () => false });
  assert.match(base, /^https:/);
  let r = await httpsRequest(base, '/');
  assert.equal(r.status, 200);
  r = await httpsRequest(base, '/api/v1/state');
  assert.equal(r.status, 200);
  const code = setup();
  r = await httpsRequest(base, '/api/v1/pair/start', { method: 'POST', headers: JSON_H, body: JSON.stringify({ commit: commit(), name: 'Телефон 1', setup: code }) });
  assert.equal(r.status, 200, 'телефон может и по HTTPS');
});

test('S2: встроенный TLS и HTTP на одном app (как server.js)', async (t) => {
  const tls = selfSigned(t);
  if (!tls) { t.skip('нет openssl'); return; }
  const { createApp, listen } = await import('../lib/app.js');
  // Как server.js: один app слушает и HTTP (для телефона), и HTTPS (для браузера).
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-test-'));
  const app = createApp({ dataDir, log: () => {}, loopback: () => false });
  const plain = await listen(app, { port: 0, host: '127.0.0.1' });
  const secure = await listen(app, { port: 0, host: '127.0.0.1', tls });
  t.after(() => { plain.server.close(); secure.server.close(); fs.rmSync(dataDir, { recursive: true, force: true }); });
  const httpBase = `http://127.0.0.1:${plain.port}`;
  const httpsBase = `https://127.0.0.1:${secure.port}`;

  const phone = await pairPhone(httpBase, 'Телефон 1', app.setupCode());
  let r = await httpsRequest(httpsBase, '/api/v1/login/start', { method: 'POST', headers: JSON_H, body: '{}' });
  assert.equal(r.status, 200);
  const login = JSON.parse(r.text);
  const waitP = httpsRequest(httpsBase, `/api/v1/login/wait?sid=${encodeURIComponent(login.sid)}`);
  const res = await phone.call('/api/v1/approve', { ts: Date.now(), code: login.code });
  assert.deepEqual(res.body, { ok: true });
  r = await waitP;
  assert.deepEqual(JSON.parse(r.text), { approved: true, expired: false });
  assert.match(String(r.headers['set-cookie']), /; Secure/);
  const cookie = String(r.headers['set-cookie']).split(';')[0];
  r = await httpsRequest(httpsBase, '/api/v1/events', { headers: { cookie } });
  assert.equal(r.status, 200);
  const viaHttp = await fetch(httpBase + '/api/v1/events', { headers: { cookie } });
  assert.equal(viaHttp.status, 403, 'та же cookie по HTTP не принимается');
});

// ---------- S5: права владельца ----------

test('S5: себя отключает любой телефон, чужие — только владелец или браузер', async (t) => {
  const { base, setup } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  const { cookie } = await browserLogin(base, p1.call);
  const add = async (name) => {
    const p = await startPhone(base, name);
    await p.call(CONFIRM, { ts: Date.now(), name });
    const r = await postTo(base, '/api/v1/devices/approve', { pairId: p.pairId }, { cookie });
    assert.equal(r.status, 200, 'браузер с сессией разрешает');
    return p;
  };
  const p2 = await add('Телефон 2');
  const p3 = await add('Телефон 3');
  let res = await p2.call('/api/v1/devices/remove', { ts: Date.now(), id: p3.pairId });
  assert.deepEqual(res.body, { ok: false, error: 'owner' });
  res = await p2.call('/api/v1/devices/remove', { ts: Date.now(), id: p2.pairId });
  assert.deepEqual(res.body, { ok: true }, 'себя — можно');
  const r = await fetch(`${base}/api/v1/devices/${encodeURIComponent(p3.pairId)}`, { method: 'DELETE', headers: { cookie } });
  assert.deepEqual(await r.json(), { ok: true }, 'браузер — можно');
  // Владелец ушёл — владельцем становится следующий по порядку подключения.
  const p4 = await add('Телефон 4');
  res = await p1.call('/api/v1/unpair', { ts: Date.now() });
  assert.deepEqual(res.body, { ok: true });
  res = await p4.call('/api/v1/devices', { ts: Date.now() });
  assert.deepEqual(res.body.devices.map((d) => [d.id, d.owner]), [[p4.pairId, true]]);
});

// ---------- S6: подключение только как JSON, маленькие тела без опознания ----------

test('S6: pair/* — только JSON и не с чужих сайтов; без опознания тело до 8 КБ', async (t) => {
  const { base, setup } = await tempServer(t);
  const body = JSON.stringify({ commit: commit(), name: 'Телефон 1', setup: setup() });
  for (const p of ['/api/v1/pair/start', '/api/v1/pair/reveal', CONFIRM]) {
    let r = await fetch(base + p, { method: 'POST', headers: { 'Content-Type': 'text/plain' }, body });
    assert.equal(r.status, 415, p + ': text/plain');
    r = await fetch(base + p, { method: 'POST', headers: { ...JSON_H, 'Sec-Fetch-Site': 'cross-site' }, body });
    assert.equal(r.status, 403, p + ': с чужого сайта');
    r = await fetch(base + p, { method: 'POST', headers: JSON_H, body: JSON.stringify({ pad: 'x'.repeat(9 * 1024) }) });
    assert.equal(r.status, 413, p + ': больше 8 КБ');
  }
  let r = await postTo(base, '/api/v1/login/start', { pad: 'x'.repeat(9 * 1024) });
  assert.equal(r.status, 413);
  r = await postTo(base, '/api/v1/hello', { d: 'x', n: 'x', c: 'x'.repeat(9 * 1024) });
  assert.equal(r.status, 413, 'чужой телефонный запрос — тоже до 8 КБ');
  r = await postTo(base, '/api/v1/sync/messages', { d: 'x', n: 'x', c: 'x'.repeat(100 * 1024) }, { 'X-Phonepc-Device': 'nope' });
  assert.equal(r.status, 413, 'неизвестный id в заголовке не открывает большой лимит');
});

test('S6: опознанный телефон шлёт большие тела; id в заголовке должен совпадать с конвертом', async (t) => {
  const { base, setup } = await tempServer(t);
  const phone = await pairPhone(base, 'Телефон 1', setup());
  const text = 'т'.repeat(15000);
  const events = Array.from({ length: 5 }, (_, i) => ({ id: 'big-' + i, kind: 'sms', at: Date.now(), from: '+70000000001', text }));
  let res = await phone.call('/api/v1/events', { ts: Date.now(), events });
  assert.deepEqual(res.body, { ok: true, accepted: 5 }, 'около 150 КБ с заголовком — принято');

  // Без заголовка то же тело не принимается.
  let r = await postTo(base, '/api/v1/events', phone.envelope('/api/v1/events', { ts: Date.now(), events }));
  assert.equal(r.status, 413);

  const msgs = Array.from({ length: 300 }, (_, i) => ({ mid: String(i), thread: 1, address: '+70000000001', name: null, body: 'т'.repeat(2000), at: Date.now() + i, type: 'in', read: true, sim: null }));
  res = await phone.call('/api/v1/sync/messages', { ts: Date.now(), reset: true, messages: msgs, done: true });
  assert.deepEqual(res.body, { ok: true, stored: 300 }, 'sync около 1 МБ — принято');

  const other = await startPhone(base, 'Телефон 2');
  r = await postTo(base, '/api/v1/hello', phone.envelope('/api/v1/hello', { ts: Date.now() }), { 'X-Phonepc-Device': other.pairId });
  assert.equal(r.status, 401, 'заголовок не совпал с d');
});
