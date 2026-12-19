// Проверки защиты: код настройки первого телефона (S1), браузер только по HTTPS (S2),
// права владельца (S5), подключение только как JSON и маленькие тела без опознания (S6).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import https from 'node:https';
import { execFileSync } from 'node:child_process';
import { newKeyPair, b64u, sha256 } from '../lib/crypto.js';
import { SETUP_MAX_WRONG } from '../lib/setup.js';
import { JSON_H, postTo, pairPhone, startPhone, browserLogin, tempServer, phoneHeaders, CONFIRM } from './helpers.js';

const commit = () => b64u(sha256(newKeyPair().pub));

// ---------- S1: код настройки ----------

test('S1: свободный сервер занимается только с кодом настройки (8 цифр); неверные попытки код не меняют', async (t) => {
  const { base, dataDir, setup } = await tempServer(t);
  const file = path.join(dataDir, 'setup-code');
  const code = setup();
  assert.match(code, /^\d{8}$/);
  assert.equal(fs.readFileSync(file, 'utf8').trim(), code);
  assert.equal(fs.statSync(file).mode & 0o777, 0o600);

  let r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'Телефон 1' });
  assert.equal(r.status, 403);
  assert.deepEqual(await r.json(), { error: 'setup_required' });

  // Неверные коды (меньше общего предела) код не меняют: владелец успеет ввести свой.
  const wrong = code === '00000000' ? '00000001' : '00000000';
  for (let i = 0; i < 7; i++) { // pair/start: не больше 10 в минуту с адреса
    r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'Телефон 1', setup: wrong });
    assert.equal(r.status, 403);
    assert.deepEqual(await r.json(), { error: 'setup_wrong' });
  }
  assert.equal(setup(), code, 'код не сменился');

  // Верный код (с пробелами, как его вводят с экрана) — подключение проходит, код израсходован.
  const p1 = await pairPhone(base, 'Телефон 1', code.slice(0, 4) + ' ' + code.slice(4));
  assert.equal(setup(), null);
  assert.equal(fs.existsSync(file), false);

  // Следующим телефонам код не нужен: их разрешает владелец.
  const p2 = await startPhone(base, 'Телефон 2');
  let res = await p1.call('/api/v1/devices/approve', { ts: Date.now(), pairId: p2.pairId });
  assert.deepEqual(res.body, { ok: true, state: 'waiting' });
  res = await p2.call(CONFIRM, { ts: Date.now(), name: 'Телефон 2' });
  assert.deepEqual(res.body, { ok: true, deviceId: p2.pairId });
});

test('S1: после 20 неверных кодов за час со всех адресов подключение закрыто, пока не удалят файл setup-code', async (t) => {
  const logs = [];
  // Доверенный прокси на этой машине: адрес клиента берётся из X-Forwarded-For — так проверяем «со всех адресов».
  const { base, dataDir, setup } = await tempServer(t, { loopback: () => true, trustProxy: 'loopback', log: (l) => logs.push(l) });
  const file = path.join(dataDir, 'setup-code');
  const code = setup();
  const wrong = code === '00000000' ? '00000001' : '00000000';
  const start = (setupValue, i) => postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'Телефон 1', setup: setupValue },
    { 'X-Forwarded-For': `192.168.0.${i}`, 'X-Forwarded-Proto': 'https' });
  for (let i = 0; i < SETUP_MAX_WRONG; i++) {
    const r = await start(wrong, i + 1);
    assert.deepEqual(await r.json(), { error: 'setup_wrong' });
  }
  assert.equal(setup(), code, 'неверные попытки код не меняют');
  let r = await start(code, 100);
  assert.equal(r.status, 403);
  assert.deepEqual(await r.json(), { error: 'setup_locked' }, 'после предела закрыт даже верный код');
  assert.ok(logs.some((l) => /заблокировано/.test(l) && l.includes(file)), 'в журнале сказано, что делать');

  fs.rmSync(file); // владелец удалил файл — новый код
  r = await start(code, 101);
  assert.deepEqual(await r.json(), { error: 'setup_wrong' }, 'старый код больше не действует');
  const fresh = setup();
  assert.notEqual(fresh, code);
  assert.equal(fs.readFileSync(file, 'utf8').trim(), fresh);
  r = await start(fresh, 102);
  assert.equal(r.status, 200);
});

test('S1: код настройки появляется при старте пустого сервера и после удаления последнего телефона', async (t) => {
  const { base, setup } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  assert.equal(setup(), null);
  const res = await p1.call('/api/v1/unpair', { ts: Date.now() });
  assert.deepEqual(res.body, { ok: true });
  assert.match(setup(), /^\d{8}$/);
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
  const { base, setup } = await tempServer(t, { loopback: () => true, trustProxy: 'loopback' });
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

// ---------- сессия браузера получает права подтвердившего её телефона ----------

test('S5: браузер, вход которого подтвердил не владелец, не разрешает, не отклоняет и не отключает телефоны', async (t) => {
  const { base, setup } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  const owner = await browserLogin(base, p1.call);
  const p2 = await startPhone(base, 'Телефон 2');
  await p2.call(CONFIRM, { ts: Date.now(), name: 'Телефон 2' });
  let r = await postTo(base, '/api/v1/devices/approve', { pairId: p2.pairId }, { cookie: owner.cookie });
  assert.equal(r.status, 200, 'сессия от владельца — полные права');

  // Обход: второй телефон подтверждает вход браузера и пытается через него управлять телефонами.
  const viaP2 = await browserLogin(base, p2.call);
  r = await fetch(base + '/api/v1/devices', { headers: { cookie: viaP2.cookie } });
  assert.equal((await r.json()).manage, false);
  const p3 = await startPhone(base, 'Телефон 3');
  await p3.call(CONFIRM, { ts: Date.now(), name: 'Телефон 3' });
  for (const route of ['/api/v1/devices/approve', '/api/v1/devices/reject']) {
    r = await postTo(base, route, { pairId: p3.pairId }, { cookie: viaP2.cookie });
    assert.equal(r.status, 403, route);
    assert.deepEqual(await r.json(), { error: 'owner' });
  }
  r = await fetch(base + '/api/v1/devices/' + encodeURIComponent(p1.pairId), { method: 'DELETE', headers: { cookie: viaP2.cookie } });
  assert.equal(r.status, 403);
  // Читать ленту и подтверждённое — можно.
  r = await fetch(base + '/api/v1/events', { headers: { cookie: viaP2.cookie } });
  assert.equal(r.status, 200);

  // Сессия владельца по-прежнему всё может.
  r = await fetch(base + '/api/v1/devices', { headers: { cookie: owner.cookie } });
  assert.equal((await r.json()).manage, true);
  r = await postTo(base, '/api/v1/devices/reject', { pairId: p3.pairId }, { cookie: owner.cookie });
  assert.equal(r.status, 200);
  r = await fetch(base + '/api/v1/devices/' + encodeURIComponent(p2.pairId), { method: 'DELETE', headers: { cookie: owner.cookie } });
  assert.equal(r.status, 200);
});

// ---------- подпись заголовка перед большим телом ----------

/** Сырой POST: заголовки уходят сразу, тело — частями по команде. */
function rawPost(base, p, headers) {
  const u = new URL(base + p);
  const req = http.request({ host: u.hostname, port: u.port, path: p, method: 'POST', headers: { 'Content-Type': 'application/json', ...headers } });
  const response = new Promise((resolve, reject) => {
    req.on('response', (res) => {
      let text = '';
      res.on('data', (c) => { text += c; });
      res.on('end', () => resolve({ status: res.statusCode, text, headers: res.headers }));
    });
    req.on('error', reject);
  });
  req.flushHeaders();
  return { req, response };
}

test('S6: неверная подпись X-Phonepc-Auth — 401 сразу, тело не читается', async (t) => {
  const { base, setup } = await tempServer(t);
  const phone = await pairPhone(base, 'Телефон 1', setup());
  const length = 5 * 1024 * 1024;
  const bogus = { 'X-Phonepc-Device': phone.pairId, 'X-Phonepc-Auth': `${Date.now()}.${'A'.repeat(43)}`, 'Content-Length': String(length) };
  const { req, response } = rawPost(base, '/api/v1/sync/messages', bogus);
  req.on('error', () => {});
  // Тело не отправляем вовсе: если бы сервер его ждал, ответа бы не было.
  const r = await Promise.race([response, new Promise((_, rej) => setTimeout(() => rej(new Error('сервер ждёт тело')), 2000))]);
  assert.equal(r.status, 401);
  assert.equal(r.headers.connection, 'close');
  req.destroy();

  // Верная подпись, но старое время — тоже 401.
  const old = phoneHeaders(phone.pairId, phone.k, '/api/v1/sync/messages', length, Date.now() - 11 * 60000);
  const late = rawPost(base, '/api/v1/sync/messages', { ...old, 'Content-Length': String(length) });
  late.req.on('error', () => {});
  assert.equal((await late.response).status, 401);
  late.req.destroy();

  // Подпись чужого пути не подходит.
  const other = phoneHeaders(phone.pairId, phone.k, '/api/v1/events', length);
  const wrongPath = rawPost(base, '/api/v1/sync/messages', { ...other, 'Content-Length': String(length) });
  wrongPath.req.on('error', () => {});
  assert.equal((await wrongPath.response).status, 401);
  wrongPath.req.destroy();
});

test('S6: второе большое тело того же телефона, пока читается первое, — 429', async (t) => {
  const { base, setup } = await tempServer(t);
  const phone = await pairPhone(base, 'Телефон 1', setup());
  const p = '/api/v1/sync/messages';
  const env = phone.envelope(p, { ts: Date.now(), reset: true, messages: [], pad: 'x'.repeat(100 * 1024), done: true });
  const body = JSON.stringify(env);
  const length = Buffer.byteLength(body);
  const first = rawPost(base, p, { ...phoneHeaders(phone.pairId, phone.k, p, length), 'Content-Length': String(length) });
  first.req.write(body.slice(0, 50 * 1024)); // половина тела: сервер ещё читает
  await new Promise((r) => setTimeout(r, 100));

  const second = rawPost(base, p, { ...phoneHeaders(phone.pairId, phone.k, p, length), 'Content-Length': String(length) });
  second.req.on('error', () => {});
  const r2 = await second.response;
  assert.equal(r2.status, 429);
  assert.deepEqual(JSON.parse(r2.text), { error: 'busy' });
  second.req.destroy();

  first.req.end(body.slice(50 * 1024));
  const r1 = await first.response;
  assert.equal(r1.status, 200, 'первое тело дочитано и принято');

  // После него большое тело снова принимается.
  const res = await phone.call(p, { ts: Date.now(), messages: [], pad: 'x'.repeat(100 * 1024) });
  assert.equal(res.status, 200);
});

test('S6: тело больше лимита обрывается, а не читается до конца', async (t) => {
  const { base, setup } = await tempServer(t);
  const phone = await pairPhone(base, 'Телефон 1', setup());
  // Content-Length не указан (chunked): лимит без подписи — 8 КБ, дальше сервер отвечает 413 и закрывает соединение.
  const { req, response } = rawPost(base, '/api/v1/events', { 'X-Phonepc-Device': phone.pairId, 'Transfer-Encoding': 'chunked' });
  req.on('error', () => {});
  req.write('x'.repeat(16 * 1024));
  const r = await Promise.race([response, new Promise((_, rej) => setTimeout(() => rej(new Error('нет ответа')), 2000))]);
  assert.equal(r.status, 413);
  assert.equal(r.headers.connection, 'close');
  req.destroy();
});

// ---------- TRUST_PROXY и DNS rebinding ----------

test('TRUST_PROXY: по умолчанию заголовкам прокси не верим даже с этой машины', async (t) => {
  const { base, setup } = await tempServer(t, { loopback: () => true });
  await pairPhone(base, 'Телефон 1', setup());
  const viaHttps = { 'X-Forwarded-Proto': 'https', 'X-Forwarded-For': '192.168.0.20' };
  let r = await fetch(base + '/', { headers: viaHttps });
  assert.equal(r.status, 403, 'TRUST_PROXY=off: X-Forwarded-Proto не считается HTTPS');
  assert.match(await r.text(), /TRUST_PROXY=loopback/);
  r = await fetch(base + '/', {});
  assert.equal(r.status, 200, 'напрямую с этой машины — можно');
});

test('DNS rebinding: без ALLOWED_HOSTS — только IP-адрес или localhost в Host', async (t) => {
  const { base, setup } = await tempServer(t);
  const u = new URL(base);
  const withHost = (host, p, method = 'GET', body) => new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port: u.port, path: p, method, headers: { Host: host, 'Content-Type': 'application/json' } }, (res) => {
      res.resume();
      res.on('end', () => resolve(res.statusCode));
    });
    req.on('error', reject);
    req.end(body);
  });
  assert.equal(await withHost(`127.0.0.1:${u.port}`, '/api/v1/state'), 200);
  assert.equal(await withHost(`localhost:${u.port}`, '/api/v1/state'), 200);
  assert.equal(await withHost(`[::1]:${u.port}`, '/api/v1/state'), 200);
  assert.equal(await withHost(`192.168.0.10:${u.port}`, '/api/v1/state'), 200);
  const body = JSON.stringify({ commit: commit(), name: 'Телефон 1', setup: setup() });
  assert.equal(await withHost('attacker.example', '/api/v1/pair/start', 'POST', body), 421, 'pair/* с чужим именем');
  assert.equal(await withHost('attacker.example', '/'), 421);
  assert.equal(await withHost('attacker.example', '/logos/logos/x.png'), 421);

  const named = await tempServer(t, { allowedHosts: ['server.example.ts.net'] });
  const nu = new URL(named.base);
  const st = (host) => new Promise((resolve) => {
    http.get({ host: '127.0.0.1', port: nu.port, path: '/api/v1/state', headers: { Host: host } }, (res) => { res.resume(); resolve(res.statusCode); });
  });
  assert.equal(await st('server.example.ts.net'), 200);
  assert.equal(await st('127.0.0.1'), 421, 'со списком — только имена из списка');
});
