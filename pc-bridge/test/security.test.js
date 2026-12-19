// Проверки защиты: код настройки первого телефона (S1), браузер только по HTTPS (S2),
// права владельца (S5), подключение только как JSON и маленькие тела без опознания (S6).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import https from 'node:https';
import { execFileSync, execFile, spawnSync } from 'node:child_process';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { newKeyPair, b64u, sha256 } from '../lib/crypto.js';
import { SETUP_IP_TRIES, ipKey } from '../lib/setup.js';
import { SetupCode } from '../lib/setup.js';
import { JSON_H, postTo, pairPhone, startPhone, browserLogin, tempServer, phoneHeaders, phoneClient, sseReader, quiet, CONFIRM } from './helpers.js';
import { startServer, createApp, claimAdminSocket, adminConnection } from '../lib/app.js';

const commit = () => b64u(sha256(newKeyPair().pub));

// ---------- S1: код настройки ----------

test('S1: свободный сервер занимается только с кодом настройки (8 цифр); код идёт только в зашифрованном pair/confirm', async (t) => {
  const { base, dataDir, setup } = await tempServer(t);
  const file = path.join(dataDir, 'setup-code');
  const code = setup();
  assert.match(code, /^\d{8}$/);
  assert.equal(fs.readFileSync(file, 'utf8').trim(), code);
  assert.equal(fs.statSync(file).mode & 0o777, 0o600);

  // Старое приложение слало код в открытом pair/start — такой запрос не принимается.
  let r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'Телефон 1', setup: code });
  assert.equal(r.status, 426);
  assert.deepEqual(await r.json(), { error: 'update_app' });

  // Без кода заявка не подтверждается и сгорает.
  let p = await startPhone(base, 'Телефон 1');
  assert.equal(p.needSetup, true, 'pair/start сообщает, что нужен код');
  let res = await p.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1' });
  assert.equal(res.status, 403);
  assert.deepEqual(res.body, { error: 'setup_required' });
  res = await p.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1', setup: code });
  assert.equal(res.status, 410, 'после неудачи заявка удалена: нужен новый pair/start');

  // Неверные коды (меньше предела адреса) код не меняют; каждая неверная попытка сжигает свою заявку.
  const wrong = code === '00000000' ? '00000001' : '00000000';
  for (let i = 0; i < SETUP_IP_TRIES - 1; i++) { // 5-я неверная заперла бы этот адрес
    p = await startPhone(base, 'Телефон 1');
    res = await p.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1', setup: wrong });
    assert.equal(res.status, 403);
    assert.deepEqual(res.body, { error: 'setup_wrong' });
    res = await p.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1', setup: code });
    assert.equal(res.status, 410, 'верный код на сгоревшей заявке не помогает');
  }
  assert.equal(setup(), code, 'код не сменился');

  // Верный код (с пробелами, как его вводят с экрана) — подключение проходит, код израсходован.
  // Код ни разу не уходит открытым текстом: в pair/start и pair/reveal его нет, а pair/confirm зашифрован.
  const sent = [];
  const realFetch = globalThis.fetch;
  globalThis.fetch = (url, opts = {}) => { sent.push(String(opts.body || '')); return realFetch(url, opts); };
  let p1;
  try { p1 = await pairPhone(base, 'Телефон 1', code.slice(0, 4) + ' ' + code.slice(4)); } finally { globalThis.fetch = realFetch; }
  assert.ok(sent.length >= 3);
  for (const body of sent) assert.ok(!body.includes(code) && !body.includes(code.slice(0, 4) + ' ' + code.slice(4)), 'код не виден в запросе');
  assert.ok(sent.every((b) => !/setup/.test(b)), 'поля setup в открытых запросах нет');
  assert.equal(setup(), null);
  assert.equal(fs.existsSync(file), false);

  // Следующим телефонам код не нужен: их разрешает владелец.
  const p2 = await startPhone(base, 'Телефон 2');
  assert.equal(p2.needSetup, false);
  res = await p1.call('/api/v1/devices/approve', { ts: Date.now(), pairId: p2.pairId });
  assert.deepEqual(res.body, { ok: true, state: 'waiting' });
  res = await p2.call(CONFIRM, { ts: Date.now(), name: 'Телефон 2' });
  assert.deepEqual(res.body, { ok: true, deviceId: p2.pairId });
});

test('S1: гонка за свободный сервер — подслушавший подключение без кода его не займёт', async (t) => {
  const { base, setup } = await tempServer(t, { loopback: () => true, trustProxy: 'loopback' });
  const owner = { 'X-Forwarded-For': '192.168.0.20', 'X-Forwarded-Proto': 'https' };
  const sniffer = { 'X-Forwarded-For': '192.168.0.66', 'X-Forwarded-Proto': 'https' };
  const mine = await startPhone(base, 'Телефон 1', owner);
  // Подслушавший видит pair/start владельца (кода в нём нет) и заявку с кодом сверки в state; он подключает свой телефон
  // и первым жмёт «Коды совпадают» — без кода настройки это не работает, его заявка сгорает.
  const st = await (await fetch(base + '/api/v1/state', { headers: sniffer })).json();
  assert.deepEqual(st.pending.map((x) => x.pairId), [mine.pairId]);
  const evil = await startPhone(base, 'Телефон 1', sniffer);
  let res = await evil.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1' }, sniffer);
  assert.equal(res.status, 403);
  assert.deepEqual(res.body, { error: 'setup_required' });
  res = await evil.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1', setup: '12345678' }, sniffer);
  assert.equal(res.status, 410, 'сгоревшая заявка');
  // Чужую заявку подтвердить нельзя: ключа K у подслушавшего нет.
  res = await phoneClient(base, mine.pairId, evil.k).call(CONFIRM, { ts: Date.now(), name: 'x', setup: '12345678' }, sniffer);
  assert.equal(res.status, 401);
  // Владелец с кодом подключается.
  res = await mine.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1', setup: setup() }, owner);
  assert.deepEqual(res.body, { ok: true, deviceId: mine.pairId });
});

test('S1: 5 неверных кодов в pair/confirm запирают только этот адрес на 15 минут; владелец с другого адреса входит', async (t) => {
  // Доверенный прокси на этой машине: адрес клиента берётся из X-Forwarded-For — так «меняем» адрес в тесте.
  const { base, setup } = await tempServer(t, { loopback: () => true, trustProxy: 'loopback' });
  const code = setup();
  const wrong = code === '00000000' ? '00000001' : '00000000';
  const attempt = async (value, from) => {
    const headers = { 'X-Forwarded-For': from, 'X-Forwarded-Proto': 'https' };
    const p = await startPhone(base, 'Телефон 1', headers);
    return p.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1', setup: value }, headers);
  };
  for (let i = 0; i < SETUP_IP_TRIES; i++) assert.deepEqual((await attempt(wrong, '192.168.0.66')).body, { error: 'setup_wrong' });
  let res = await attempt(code, '192.168.0.66');
  assert.deepEqual(res.body, { error: 'setup_wrong' }, 'запертый адрес получает setup_wrong даже с верным кодом');
  assert.equal(setup(), code, 'неверные попытки код не меняют');
  res = await attempt(code, '192.168.0.20');
  assert.equal(res.status, 200, 'владелец со своего адреса подключается');
});

test('S1: счётчик попыток — по адресу (IPv6 — по /64), пауза 15 минут, общий предел — только «подождите»', () => {
  assert.equal(ipKey('fd00:1:2:3:4:5:6:7'), ipKey('fd00:1:2:3::99'));
  assert.notEqual(ipKey('fd00:1:2:3::1'), ipKey('fd00:1:2:4::1'));
  let now = 1_000_000;
  const logs = [];
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-sc-'));
  const sc = new SetupCode(dir, (l) => logs.push(l), () => now);
  sc.ensure();
  const code = sc.code;
  const wrong = code === '00000000' ? '00000001' : '00000000';
  for (let i = 0; i < SETUP_IP_TRIES; i++) assert.equal(sc.check(wrong, 'fd00:1:2:3::1'), 'wrong');
  assert.equal(sc.check(code, 'fd00:1:2:3::2'), 'wrong', 'та же сеть /64 заперта');
  assert.ok(logs.some((l) => /15 минут/.test(l)));
  now += 15 * 60000 + 1;
  assert.equal(sc.check(code, 'fd00:1:2:3::2'), 'ok', 'через 15 минут — снова можно');
  // Общий предел: 60 неверных в час со всех адресов — дальше 'rate' для всех, но код не меняется и не запирается навсегда.
  for (let i = 0; i < 60; i++) sc.check(wrong, `10.0.${i}.1`);
  assert.equal(sc.check(code, '10.1.0.1'), 'rate');
  now += 3600000;
  assert.equal(sc.check(code, '10.1.0.1'), 'ok', 'через час — снова можно');
  assert.equal(sc.code, code);
  fs.rmSync(dir, { recursive: true, force: true });
});

test('S1: SETUP_FROM — первый телефон только из заданных сетей (и при pair/start, и при pair/confirm)', async (t) => {
  const { base, setup } = await tempServer(t, { loopback: () => true, trustProxy: 'loopback', setupFrom: ['192.168.0.0/24', 'fd00::/8'] });
  const via = (from) => ({ 'X-Forwarded-For': from, 'X-Forwarded-Proto': 'https' });
  const start = (from) => postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'Телефон 1' }, via(from));
  let r = await start('10.0.0.5');
  assert.equal(r.status, 403);
  assert.deepEqual(await r.json(), { error: 'setup_from' });
  r = await start('fd00::5');
  assert.equal(r.status, 200);
  // Начал из разрешённой сети, подтверждает из чужой — отказ, заявка сгорает.
  const p = await startPhone(base, 'Телефон 1', via('192.168.0.20'));
  let res = await p.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1', setup: setup() }, via('10.0.0.5'));
  assert.equal(res.status, 403);
  assert.deepEqual(res.body, { error: 'setup_from' });
  await pairPhone(base, 'Телефон 1', setup(), via('192.168.0.20'));
});

test('S1: код настройки появляется при старте пустого сервера и после удаления последнего телефона', async (t) => {
  const { base, setup } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  assert.equal(setup(), null);
  const res = await p1.call('/api/v1/unpair', { ts: Date.now() });
  assert.deepEqual(res.body, { ok: true });
  assert.match(setup(), /^\d{8}$/);
  const p2 = await startPhone(base, 'Телефон 2');
  assert.equal(p2.needSetup, true, 'сервер снова свободен: нужен код');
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
  r = await httpsRequest(base, '/api/v1/pair/start', { method: 'POST', headers: JSON_H, body: JSON.stringify({ commit: commit(), name: 'Телефон 1' }) });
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
  const body = JSON.stringify({ commit: commit(), name: 'Телефон 1' });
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
  assert.equal(r.status, 426, 'большое тело без подписи — «обновите приложение»');
  assert.deepEqual(await r.json(), { error: 'update_app' });
});

test('S6: опознанный телефон шлёт большие тела; id в заголовке должен совпадать с конвертом', async (t) => {
  const { base, setup } = await tempServer(t);
  const phone = await pairPhone(base, 'Телефон 1', setup());
  const text = 'т'.repeat(15000);
  const events = Array.from({ length: 5 }, (_, i) => ({ id: 'big-' + i, kind: 'sms', at: Date.now(), from: '+70000000001', text }));
  let res = await phone.call('/api/v1/events', { ts: Date.now(), events });
  assert.deepEqual(res.body, { ok: true, accepted: 5 }, 'около 150 КБ с заголовком — принято');

  // Без подписи (старое приложение) то же тело не принимается: 426, «обновите приложение».
  let r = await postTo(base, '/api/v1/events', phone.envelope('/api/v1/events', { ts: Date.now(), events }));
  assert.equal(r.status, 426);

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

  // Верная подпись, но часы сбиты: 409 clock (а не 401 — телефон не должен решить, что его отключили).
  const old = phoneHeaders(phone.pairId, phone.k, '/api/v1/sync/messages', length, Date.now() - 11 * 60000);
  const late = rawPost(base, '/api/v1/sync/messages', { ...old, 'Content-Length': String(length) });
  late.req.on('error', () => {});
  const lr = await late.response;
  assert.equal(lr.status, 409);
  assert.deepEqual(JSON.parse(lr.text), { error: 'clock' });
  late.req.destroy();

  // Тот же заголовок второй раз — 401 replay, тело не читается.
  const once = phoneHeaders(phone.pairId, phone.k, '/api/v1/sync/messages', length);
  for (const expected of [null, 401]) {
    const x = rawPost(base, '/api/v1/sync/messages', { ...once, 'Content-Length': String(length) });
    x.req.on('error', () => {});
    if (expected === null) { x.response.catch(() => {}); await new Promise((res) => setTimeout(res, 100)); x.req.destroy(); continue; }
    const xr = await x.response;
    assert.equal(xr.status, 401);
    assert.deepEqual(JSON.parse(xr.text), { error: 'replay' });
    x.req.destroy();
  }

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
  assert.equal(r.status, 426, 'большое тело без подписи');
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

test('DNS rebinding: IP и localhost — всегда; без ALLOWED_HOSTS — имена домашней сети и VPN; со списком — его имена', async (t) => {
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
  assert.equal(await withHost('[fd00::10]', '/api/v1/state'), 200);
  for (const name of ['nas.local', 'server.home.arpa:8790', 'box.lan', 'pc.internal', 'server.example.ts.net']) {
    assert.equal(await withHost(name, '/api/v1/state'), 200, name);
  }
  const body = JSON.stringify({ commit: commit(), name: 'Телефон 1' });
  assert.equal(await withHost('attacker.example', '/api/v1/pair/start', 'POST', body), 421, 'pair/* с чужим именем');
  assert.equal(await withHost('attacker.example', '/'), 421);
  assert.equal(await withHost('attacker.example', '/logos/logos/x.png'), 421);

  const named = await tempServer(t, { allowedHosts: ['server.example.ts.net'] });
  const nu = new URL(named.base);
  const st = (host) => new Promise((resolve) => {
    http.get({ host: '127.0.0.1', port: nu.port, path: '/api/v1/state', headers: { Host: host } }, (res) => { res.resume(); resolve(res.statusCode); });
  });
  assert.equal(await st('server.example.ts.net'), 200);
  assert.equal(await st('192.168.0.10:8790'), 200, 'IP-адрес — всегда');
  assert.equal(await st('nas.local'), 421, 'со списком — из имён только перечисленные');
  assert.equal(await st('attacker.example'), 421);
});

// ---------- владелец потерян: передача прав и tools/devices.js ----------

/** Второй телефон, разрешённый браузером владельца. */
async function addApproved(base, cookie, name) {
  const p = await startPhone(base, name);
  await p.call(CONFIRM, { ts: Date.now(), name });
  const r = await postTo(base, '/api/v1/devices/approve', { pairId: p.pairId }, { cookie });
  assert.equal(r.status, 200);
  return p;
}

test('Владелец не меняется, сколько бы ни молчал; удалили владельца — владелец тот, кто был на связи последним, и событие в ленте', async (t) => {
  const logs = [];
  const { base, setup, srv } = await tempServer(t, { log: (l) => logs.push(l) });
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  const owner = await browserLogin(base, p1.call);
  const p2 = await addApproved(base, owner.cookie, 'Телефон 2');
  const p3 = await addApproved(base, owner.cookie, 'Телефон 3');
  const day = 24 * 3600000;
  const [d1, d2] = srv.app.store.devices;
  d1.lastSeen = Date.now() - 365 * day;
  d2.lastSeen = Date.now() - 2 * day;
  let res = await p3.call('/api/v1/devices', { ts: Date.now() }); // p3 на связи сейчас
  assert.equal(res.body.devices.find((d) => d.owner).id, p1.pairId, 'молчащий год владелец — всё ещё владелец');

  const r = await fetch(base + '/api/v1/devices/' + encodeURIComponent(p1.pairId), { method: 'DELETE', headers: { cookie: owner.cookie } });
  assert.equal(r.status, 200);
  res = await p2.call('/api/v1/devices', { ts: Date.now() });
  assert.deepEqual(res.body.devices.map((d) => [d.id, d.owner]), [[p3.pairId, true], [p2.pairId, false]], 'владелец — p3 (на связи последним), а не p2 (следующий по порядку)');
  assert.ok(logs.some((l) => /Владелец телефонов: «Телефон 3» \(прежний владелец отключён\)/.test(l)), 'запись в журнале');
  const viaP3 = await browserLogin(base, p3.call);
  const list = await (await fetch(base + '/api/v1/events', { headers: { cookie: viaP3.cookie } })).json();
  const ev = list.events.find((e) => e.kind === 'server');
  assert.ok(ev, 'событие в ленте');
  assert.match(ev.text, /«Телефон 3»/);
  // Телефон не может подделать событие сервера.
  res = await p3.call('/api/v1/events', { ts: Date.now(), events: [{ id: 'fake', kind: 'server', at: Date.now(), text: 'x' }] });
  assert.deepEqual(res.body, { ok: true, accepted: 0 });
});

const toolsDir = path.join(path.dirname(fileURLToPath(import.meta.url)), '..');
const run = promisify(execFile);
const cli = (dataDir, ...args) => run(process.execPath, ['tools/devices.js', ...args], { cwd: toolsDir, env: { ...process.env, DATA_DIR: dataDir } });

test('tools/devices.js: list, owner, remove — на остановленном и на работающем сервере', async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-cli-'));
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }));
  let srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  let base = `http://127.0.0.1:${srv.port}`;
  const p1 = await pairPhone(base, 'Телефон 1', srv.app.setupCode());
  const { cookie } = await browserLogin(base, p1.call);
  const p2 = await addApproved(base, cookie, 'Телефон 2');
  const p3 = await addApproved(base, cookie, 'Телефон 3');
  await new Promise((r) => srv.server.close(r));
  assert.ok(!fs.existsSync(path.join(dataDir, 'admin.sock')), 'сокет убран при остановке');

  // Сервер остановлен: команды правят папку данных напрямую.
  let out = (await cli(dataDir, 'list')).stdout;
  assert.match(out, new RegExp(`^\\* ${p1.pairId}  Телефон 1`, 'm'));
  assert.match(out, new RegExp(`^  ${p2.pairId}  Телефон 2`, 'm'));
  out = (await cli(dataDir, 'owner', p2.pairId)).stdout;
  assert.match(out, /готово/);
  out = (await cli(dataDir, 'remove', p1.pairId)).stdout;
  assert.match(out, /готово/);
  await assert.rejects(cli(dataDir, 'remove', 'nope'), /нет телефона nope/);
  await assert.rejects(cli(dataDir, 'drop'), /использование/);
  out = (await cli(dataDir, 'list')).stdout;
  assert.match(out, new RegExp(`^\\* ${p2.pairId}  Телефон 2`, 'm'));
  assert.doesNotMatch(out, /Телефон 1/);
  const state = JSON.parse(fs.readFileSync(path.join(dataDir, 'state.json'), 'utf8'));
  assert.deepEqual(state.devices.map((d) => d.id), [p2.pairId, p3.pairId]);
  const serverEvents = () => fs.readFileSync(path.join(dataDir, 'events.jsonl'), 'utf8').trim().split('\n').map((l) => JSON.parse(l)).filter((e) => e.kind === 'server');
  assert.match(serverEvents().at(-1).text, /«Телефон 2» \(назначен командой tools\/devices.js\)/, 'смена владельца — событие в ленте');
  assert.ok(!fs.existsSync(path.join(dataDir, 'setup-code')));
  assert.ok(!fs.existsSync(path.join(dataDir, 'admin.sock')), 'папка освобождена после команды');

  // Сервер работает: команда идёт через admin.sock (права 600), изменения видны сразу.
  srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  t.after(() => srv.server.close());
  base = `http://127.0.0.1:${srv.port}`;
  await new Promise((r) => setTimeout(r, 50));
  assert.equal(fs.statSync(path.join(dataDir, 'admin.sock')).mode & 0o777, 0o600);
  out = (await cli(dataDir, 'owner', p3.pairId)).stdout;
  assert.match(out, /готово/);
  assert.match(serverEvents().at(-1).text, /«Телефон 3»/);
  const c3 = phoneClient(base, p3.pairId, p3.k); // новый порт
  let res = await c3.call('/api/v1/devices', { ts: Date.now() });
  assert.deepEqual(res.body.devices.map((d) => [d.id, d.owner]), [[p3.pairId, true], [p2.pairId, false]]);
  out = (await cli(dataDir, 'remove', p2.pairId)).stdout;
  assert.match(out, /готово/);
  res = await phoneClient(base, p2.pairId, p2.k).call('/api/v1/hello', { ts: Date.now() });
  assert.equal(res.status, 401, 'отключённый телефон больше не принимается');
});

// ---------- медленное большое тело ----------

test('S6: большое тело без новых данных дольше bodyIdleMs — 408, место освобождается', async (t) => {
  const { base, setup } = await tempServer(t, { bodyIdleMs: 200 });
  const phone = await pairPhone(base, 'Телефон 1', setup());
  const p = '/api/v1/sync/messages';
  const length = 200 * 1024;
  const x = rawPost(base, p, { ...phoneHeaders(phone.pairId, phone.k, p, length), 'Content-Length': String(length) });
  x.req.on('error', () => {});
  x.req.write('{"d":"');
  const r = await x.response;
  assert.equal(r.status, 408);
  assert.deepEqual(JSON.parse(r.text), { error: 'timeout' });
  x.req.destroy();
  const res = await phone.call(p, { ts: Date.now(), messages: [], pad: 'x'.repeat(100 * 1024) });
  assert.equal(res.status, 200, 'следующее большое тело принимается');
});

// ---------- права в браузере и у телефонов не-владельцев ----------

test('SSE devices: при изменении телефонов каждый браузер получает список и свой manage', async (t) => {
  const { base, setup } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  const owner = await browserLogin(base, p1.call);
  const p2 = await addApproved(base, owner.cookie, 'Телефон 2');
  const viaP2 = await browserLogin(base, p2.call);
  const open = async (cookie) => {
    const ac = new AbortController();
    t.after(() => ac.abort());
    const r = await fetch(base + '/api/v1/stream', { headers: { cookie }, signal: ac.signal });
    assert.equal(r.status, 200);
    const sse = sseReader(r.body);
    await sse.next(':');
    return sse;
  };
  const sOwner = await open(owner.cookie);
  const sP2 = await open(viaP2.cookie);
  const p3 = await startPhone(base, 'Телефон 3'); // заявка с кодом — изменение списка
  let a = await sOwner.next('devices');
  let b = await sP2.next('devices');
  assert.equal(a.manage, true);
  assert.equal(b.manage, false);
  assert.deepEqual(a.pending.map((x) => x.pairId), [p3.pairId]);
  // Владелец сменился — права в открытых страницах меняются без перезагрузки.
  const r = await fetch(base + '/api/v1/devices/' + encodeURIComponent(p1.pairId), { method: 'DELETE', headers: { cookie: owner.cookie } });
  assert.equal(r.status, 200);
  b = await sP2.next('devices');
  assert.equal(b.manage, true, 'p2 стал владельцем');
  assert.deepEqual(b.devices.map((d) => [d.id, d.owner]), [[p2.pairId, true]]);
});

test('Не владелец: телефон отзывает только подтверждённые им сессии; сессия переименовывает только свой телефон', async (t) => {
  const { base, setup } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  const owner = await browserLogin(base, p1.call);
  const p2 = await addApproved(base, owner.cookie, 'Телефон 2');
  const viaP2 = await browserLogin(base, p2.call);

  let res = await p2.call('/api/v1/sessions', { ts: Date.now() });
  assert.deepEqual(res.body.sessions.map((s) => s.by), [p2.pairId], 'не владелец видит только сессии, вход которых подтвердил сам');
  res = await p1.call('/api/v1/sessions', { ts: Date.now() });
  assert.equal(res.body.sessions.length, 2, 'владелец видит все');
  res = await p2.call('/api/v1/sessions/revoke', { ts: Date.now(), id: res.body.sessions.find((s) => s.by === p1.pairId).id });
  assert.deepEqual(res.body, { ok: true, revoked: 0 }, 'чужую сессию не отозвать');
  res = await p2.call('/api/v1/sessions/revoke', { ts: Date.now(), all: true });
  assert.deepEqual(res.body, { ok: true, revoked: 1 }, '«все» — только свои');
  let r = await fetch(base + '/api/v1/devices', { headers: { cookie: owner.cookie } });
  assert.equal(r.status, 200, 'сессия владельца жива');
  r = await fetch(base + '/api/v1/devices', { headers: { cookie: viaP2.cookie } });
  assert.equal(r.status, 401);

  const viaP2b = await browserLogin(base, p2.call);
  r = await postTo(base, '/api/v1/devices/rename', { id: p1.pairId, name: 'Чужой' }, { cookie: viaP2b.cookie });
  assert.equal(r.status, 403, 'чужой телефон не переименовать');
  r = await postTo(base, '/api/v1/devices/rename', { id: p2.pairId, name: 'Мой' }, { cookie: viaP2b.cookie });
  assert.equal(r.status, 200, 'свой — можно');
  r = await postTo(base, '/api/v1/devices/rename', { id: p2.pairId, name: 'Второй' }, { cookie: owner.cookie });
  assert.equal(r.status, 200, 'владелец — любой');
  res = await p1.call('/api/v1/sessions/revoke', { ts: Date.now(), all: true });
  assert.deepEqual(res.body, { ok: true, revoked: 2 }, 'владелец отзывает все');
});

test('tools/devices.js без сервера не создаёт код настройки, даже удалив последний телефон', async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-cli-'));
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }));
  const srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  const p1 = await pairPhone(`http://127.0.0.1:${srv.port}`, 'Телефон 1', srv.app.setupCode());
  await new Promise((r) => srv.server.close(r));
  assert.ok(!fs.existsSync(path.join(dataDir, 'setup-code')));
  assert.match((await cli(dataDir, 'remove', p1.pairId)).stdout, /готово/);
  assert.ok(!fs.existsSync(path.join(dataDir, 'setup-code')), 'код появится только при запуске сервера');
  assert.match((await cli(dataDir, 'list')).stdout, /телефонов нет/);
});

/** admin.sock, оставшийся от процесса, убитого SIGKILL: файл есть, никто не слушает. */
function staleSocket(dir) {
  const file = path.join(dir, 'admin.sock');
  spawnSync(process.execPath, ['-e', `require('net').createServer().listen(${JSON.stringify(file)}, () => process.kill(process.pid, 'SIGKILL'))`]);
  assert.ok(fs.existsSync(file), 'файл сокета остался');
}
const tmpDir = (t, prefix) => {
  const d = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  t.after(() => fs.rmSync(d, { recursive: true, force: true }));
  return d;
};

test('Один сервер на папку данных: admin.sock — замок; второй сервер не стартует, старый файл после SIGKILL занимается', async (t) => {
  const dataDir = tmpDir(t, 'pc-bridge-lock-');
  const sock = path.join(dataDir, 'admin.sock');
  staleSocket(dataDir);
  const srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  t.after(() => srv.server.close());
  assert.equal(fs.statSync(sock).mode & 0o777, 0o600);
  assert.ok(!fs.existsSync(path.join(dataDir, 'server.lock')), 'отдельного файла-замка нет');
  await assert.rejects(startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet }), /отвечает другой процесс pc-bridge/);
  assert.match((await cli(dataDir, 'list')).stdout, /телефонов нет/, 'команда ушла живому серверу');
});

test('Гонка за admin.sock: из двух запусков побеждает ровно один (20 раз, со старым файлом и без)', async (t) => {
  for (let i = 0; i < 20; i++) {
    const dir = tmpDir(t, 'pc-bridge-race-');
    if (i % 2 === 0) staleSocket(dir);
    const r = await Promise.allSettled([0, 1].map(() => claimAdminSocket(dir, adminConnection(() => ({ ok: true })))));
    const won = r.filter((x) => x.status === 'fulfilled');
    assert.equal(won.length, 1, `попытка ${i}: победителей ${won.length}`);
    assert.match(r.find((x) => x.status === 'rejected').reason.message, /отвечает другой процесс pc-bridge/);
    assert.ok(fs.existsSync(path.join(dir, 'admin.sock')));
    await new Promise((res) => won[0].value.close(res));
    assert.ok(!fs.existsSync(path.join(dir, 'admin.sock')), 'закрытие убирает сокет');
  }
});

test('Метка .takeover от умершего посреди уборки процесса не мешает запуску', async (t) => {
  const dir = tmpDir(t, 'pc-bridge-takeover-');
  staleSocket(dir);
  const mark = path.join(dir, 'admin.sock.takeover');
  fs.mkdirSync(mark);
  const old = new Date(Date.now() - 60000);
  fs.utimesSync(mark, old, old);
  const srv = await claimAdminSocket(dir, adminConnection(() => ({ ok: true })));
  assert.ok(!fs.existsSync(mark), 'старая метка убрана');
  await new Promise((r) => srv.close(r));
});

test('tools/devices.js не правит папку, пока её держит другой процесс; пока её правит он — сервер не стартует', async (t) => {
  const dataDir = tmpDir(t, 'pc-bridge-lock-');
  // Папку держит другой процесс pc-bridge (как tools/devices.js посреди правки).
  const holder = await claimAdminSocket(dataDir, adminConnection(() => ({ ok: false, error: 'busy' })));
  await assert.rejects(cli(dataDir, 'remove', 'x'), /правит другой запуск tools\/devices.js/);
  assert.ok(!fs.existsSync(path.join(dataDir, 'state.json')), 'файлы не тронуты');
  await assert.rejects(startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet }), /отвечает другой процесс pc-bridge/);
  await new Promise((r) => holder.close(r));
  const srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  srv.server.close();
});

test('tools/devices.js: только от владельца папки данных', async () => {
  await assert.rejects(cli(path.join(os.tmpdir(), 'pc-bridge-no-such-dir'), 'list'), /нет папки данных/);
  if (process.getuid?.() === 0) return; // root может всё; проверка — для обычного пользователя
  await assert.rejects(cli('/', 'list'), /принадлежит другому пользователю \(uid 0\)[\s\S]*sudo -u pcbridge/);
});

test('SETUP_FROM: неверная сеть — ошибка при старте', () => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-cidr-'));
  try {
    for (const bad of ['192.168.0.0/33', '192.168.0.0/24x', '192.168.0.0/-1', '192.168.0.0/', 'fd00::/129', '10.0.0.0/8/8', 'nope/8', '192.168.0.0/0024']) {
      assert.throws(() => createApp({ dataDir, log: quiet, setupFrom: [bad] }), /SETUP_FROM: неверная сеть/, bad);
    }
    for (const good of ['192.168.0.0/24', '10.0.0.1', 'fd00::/8', '0.0.0.0/0']) createApp({ dataDir, log: quiet, setupFrom: [good] }).stop();
  } finally { fs.rmSync(dataDir, { recursive: true, force: true }); }
});

test('S1: ::ffff:IPv4 — тот же адрес; истёкшие паузы убираются; эта машина и SETUP_FROM — вне общего предела', () => {
  assert.equal(ipKey('::ffff:192.0.2.7'), '192.0.2.7');
  assert.equal(ipKey('::FFFF:192.0.2.7'), '192.0.2.7');
  let now = 1e12;
  const sc = new SetupCode(fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-setup-')), quiet, () => now);
  sc.rotate();
  for (let i = 0; i < SETUP_IP_TRIES; i++) sc.check('00000000', '::ffff:192.0.2.7');
  assert.equal(sc.check(sc.code, '192.0.2.7'), 'wrong', 'тот же адрес в двух записях — один счётчик');
  now += 15 * 60000 + 1;
  sc.check('00000000', '192.0.2.99');
  assert.ok(!sc.perIp.has('192.0.2.7'), 'истёкшая пауза удалена при следующей проверке');
  // Общий предел исчерпан чужими адресами — эта машина и сеть SETUP_FROM всё равно вводят код.
  for (let i = 0; i < 60; i++) sc.check('00000000', `198.51.100.${i}`);
  assert.equal(sc.check(sc.code, '203.0.113.1'), 'rate');
  assert.equal(sc.check(sc.code, '127.0.0.1', { exempt: true }), 'ok');
  const before = sc.wrong.length;
  sc.check('00000000', '127.0.0.1', { exempt: true });
  assert.equal(sc.wrong.length, before, 'попытки исключённых адресов в общий предел не идут');
});
