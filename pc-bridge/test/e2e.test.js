// Сквозной тест: сервер на случайном порту с временной папкой данных, «телефон» и «браузер» — здесь же.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { startServer } from '../lib/app.js';
import { newKeyPair, sharedSecret, deriveKeys, seal, open, unb64u, b64u, sha256, sha256hex, AAD } from '../lib/crypto.js';

import {
  JSON_H, CHROME_WIN, CONFIRM, postTo, phoneClient, pairPhone, browserLogin, cookieFrom, sseReader, startPhone, quiet,
} from './helpers.js';

test('сквозной сценарий: подключение, события, SSE, вход, повторы, отключение', async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-test-'));
  let srv = await startServer({ port: 0, host: '127.0.0.1', dataDir: path.join(dataDir, 'data'), log: quiet });
  let base = `http://127.0.0.1:${srv.port}`;
  t.after(() => { srv.server.close(); fs.rmSync(dataDir, { recursive: true, force: true }); });

  const api = (p, opts = {}) => fetch(base + p, opts);
  const post = (p, body, headers = {}) => api(p, { method: 'POST', headers: { ...JSON_H, ...headers }, body: JSON.stringify(body) });

  // --- страница и заголовки ---
  let r = await api('/');
  assert.equal(r.status, 200);
  assert.match(r.headers.get('content-type'), /text\/html/);
  assert.match(r.headers.get('content-security-policy'), /default-src 'self'/);
  assert.equal(r.headers.get('x-content-type-options'), 'nosniff');
  assert.equal(r.headers.get('referrer-policy'), 'no-referrer');
  const html = await r.text();
  assert.doesNotMatch(html, /<script>|<style|style="/, 'в HTML нет встроенных скриптов и стилей');

  r = await api('/api/v1/state');
  assert.equal(r.headers.get('cache-control'), 'no-store');
  let st = await r.json();
  assert.deepEqual(st, { paired: false, authed: false, pending: [] }, 'без сессии — ни имени телефона, ни времени подключения');

  // --- телефон: pair/start только с обязательством (код настройки — в зашифрованном confirm) ---
  const phone = newKeyPair();
  const setup = srv.app.setupCode();
  assert.match(setup, /^\d{8}$/);
  assert.equal(fs.readFileSync(path.join(dataDir, 'data', 'setup-code'), 'utf8').trim(), setup, 'код лежит в файле');
  assert.equal(fs.statSync(path.join(dataDir, 'data', 'setup-code')).mode & 0o777, 0o600);
  r = await post('/api/v1/pair/start', { commit: b64u(sha256(phone.pub)), name: 'Телефон 1', setup });
  assert.equal(r.status, 426);
  assert.deepEqual(await r.json(), { error: 'update_app' }, 'код настройки в открытом pair/start не принимается');
  r = await post('/api/v1/pair/start', { commit: b64u(sha256(phone.pub)), name: 'Телефон 1' });
  assert.equal(r.status, 200);
  const { pairId, serverPub, setup: needSetup } = await r.json();
  assert.equal(needSetup, true, 'сервер свободен: в confirm нужен код настройки');
  assert.equal(pairId.length, 22);
  assert.equal(unb64u(pairId).length, 16);
  const sPub = unb64u(serverPub);
  const { k, sas } = deriveKeys(sharedSecret(phone.ecdh, sPub), phone.pub, sPub);

  r = await post('/api/v1/pair/start', { commit: 'AAAA', name: 'x' });
  assert.equal(r.status, 400);
  assert.deepEqual(await r.json(), { error: 'commit' });

  st = await (await api('/api/v1/state')).json();
  assert.deepEqual(st.pending, [], 'до раскрытия ключа заявки не видно');

  // --- pair/reveal ---
  r = await post('/api/v1/pair/reveal', { pairId, pub: b64u(newKeyPair().pub) });
  assert.equal(r.status, 400);
  assert.deepEqual(await r.json(), { error: 'commit' }, 'чужой ключ не совпадает с commit');
  r = await post('/api/v1/pair/reveal', { pairId: 'nope', pub: b64u(phone.pub) });
  assert.equal(r.status, 410);
  r = await post('/api/v1/pair/reveal', { pairId, pub: b64u(phone.pub) });
  assert.equal(r.status, 200);
  assert.deepEqual(await r.json(), { ok: true });

  // --- браузер видит заявку с тем же кодом, но подтвердить не может ---
  st = await (await api('/api/v1/state')).json();
  assert.equal(st.pending.length, 1);
  assert.equal(st.pending[0].pairId, pairId);
  assert.equal(st.pending[0].name, 'Телефон 1');
  assert.equal(st.pending[0].sas, sas);
  r = await post(CONFIRM, { pairId });
  assert.equal(r.status, 410, 'старый браузерный confirm больше не работает');
  assert.equal(r.headers.get('set-cookie'), null);
  r = await post('/api/v1/pair/status', { pairId });
  assert.equal(r.status, 404, 'pair/status удалён');

  // --- подтверждение на телефоне ---
  let phoneApi = phoneClient(base, pairId, k);
  const phoneCall = (p, msg) => phoneApi.call(p, msg);
  r = await post(CONFIRM, { d: pairId, ...seal(crypto.randomBytes(32), AAD.request(CONFIRM), { ts: Date.now(), name: 'x' }) });
  assert.equal(r.status, 401);
  assert.deepEqual(await r.json(), { error: 'auth' });
  r = await post(CONFIRM, { d: 'AAAAAAAAAAAAAAAAAAAAAA', ...seal(k, AAD.request(CONFIRM), { ts: Date.now() }) });
  assert.equal(r.status, 410);
  assert.deepEqual(await r.json(), { error: 'expired' });
  r = await post(CONFIRM, phoneApi.envelope(CONFIRM, { ts: Date.now() - 11 * 60000, name: 'x' }));
  assert.equal(r.status, 409, 'часы проверяются и при подтверждении');
  const confirmEnv = phoneApi.envelope(CONFIRM, { ts: Date.now(), name: 'Телефон 1', setup });
  r = await post(CONFIRM, confirmEnv);
  assert.equal(r.status, 200);
  assert.equal(r.headers.get('set-cookie'), null, 'подключение не даёт сессии');
  const conf = await r.json();
  assert.deepEqual(JSON.parse(open(k, AAD.response(CONFIRM, confirmEnv.n), conf.n, conf.c).toString('utf8')), { ok: true, deviceId: pairId });
  r = await post(CONFIRM, confirmEnv);
  assert.equal(r.status, 409);
  assert.deepEqual(await r.json(), { error: 'replay' });
  let res = await phoneCall(CONFIRM, { ts: Date.now(), name: 'Телефон 1' });
  assert.deepEqual(res.body, { ok: true, deviceId: pairId }, 'повтор подтверждения тем же телефоном');
  r = await post(CONFIRM, { d: 'BBBBBBBBBBBBBBBBBBBBBB', ...seal(k, AAD.request(CONFIRM), { ts: Date.now() }) });
  assert.equal(r.status, 410);
  assert.deepEqual(await r.json(), { error: 'expired' });
  r = await post('/api/v1/pair/reveal', { pairId, pub: b64u(phone.pub) });
  assert.equal(r.status, 410, 'заявка уже стала телефоном');

  st = await (await api('/api/v1/state')).json();
  assert.equal(st.paired, true);
  assert.equal(st.authed, false);
  assert.equal(st.deviceName, undefined, 'без сессии имя телефона не отдаём');
  assert.equal(st.pairedAt, undefined);
  assert.equal(st.pending, undefined);

  // --- зашифрованные запросы телефона ---
  const envelope = (p, msg) => phoneApi.envelope(p, msg);
  const helloEnv = envelope('/api/v1/hello', { ts: Date.now(), name: 'Телефон 1', app: '0.11.0' });
  r = await post('/api/v1/hello', helloEnv);
  assert.equal(r.status, 200);
  const hello = await r.json();
  assert.equal(open(k, AAD.response('/api/v1/hello', 'AAAAAAAAAAAAAAAA'), hello.n, hello.c), null, 'ответ привязан к своему nonce');
  const helloPlain = JSON.parse(open(k, AAD.response('/api/v1/hello', helloEnv.n), hello.n, hello.c).toString('utf8'));
  assert.equal(helloPlain.ok, true);
  assert.equal(helloPlain.deviceName, 'Телефон 1');
  assert.ok(Math.abs(helloPlain.serverTime - Date.now()) < 5000);

  // --- вход браузера по коду с телефона ---
  r = await api('/api/v1/login/start', { method: 'POST', body: '{}' });
  assert.equal(r.status, 415, 'без JSON-типа нельзя');
  r = await post('/api/v1/login/start', {}, { 'Sec-Fetch-Site': 'cross-site' });
  assert.equal(r.status, 403, 'с чужого сайта нельзя');
  const { cookie: cookie1 } = await browserLogin(base, phoneCall);
  st = await (await api('/api/v1/state', { headers: { cookie: cookie1 } })).json();
  assert.equal(st.authed, true);
  assert.equal(st.deviceName, 'Телефон 1', 'с сессией — имя телефона есть');

  const now = Date.now();
  const e1 = { id: crypto.randomUUID(), kind: 'sms', at: now - 60000, from: '+70000000001', name: 'Банк', text: 'Код 1234\nникому не сообщайте', tag: 'bank', code: '1234', note: 'известный отправитель: банк' };
  const e2 = { id: crypto.randomUUID(), kind: 'missed', at: now - 30000, from: '+70000000002', name: null, text: null, tag: null, code: null, note: null };
  res = await phoneCall('/api/v1/events', { ts: Date.now(), events: [e1, e2, e1] });
  assert.equal(res.status, 200);
  assert.deepEqual(res.body, { ok: true, accepted: 3 });
  res = await phoneCall('/api/v1/events', { ts: Date.now(), events: [e1] });
  assert.deepEqual(res.body, { ok: true, accepted: 1 }, 'повтор по id считается принятым');

  // --- лента через cookie ---
  r = await api('/api/v1/events');
  assert.equal(r.status, 401);
  r = await api('/api/v1/events?limit=10', { headers: { cookie: cookie1 } });
  let list = await r.json();
  assert.deepEqual(list.events.map((e) => e.id), [e2.id, e1.id], 'сначала новые, без дубля');
  assert.equal(list.events[1].text, e1.text);
  assert.equal(list.events[0].device, pairId, 'событие помнит телефон');
  assert.equal(list.events[0].deviceName, 'Телефон 1');
  r = await api(`/api/v1/events?limit=1&before=${e2.at}`, { headers: { cookie: cookie1 } });
  list = await r.json();
  assert.deepEqual(list.events.map((e) => e.id), [e1.id]);

  // --- SSE получает новое событие ---
  const ac = new AbortController();
  r = await api('/api/v1/stream', { headers: { cookie: cookie1 }, signal: ac.signal });
  assert.equal(r.status, 200);
  assert.match(r.headers.get('content-type'), /text\/event-stream/);
  const sse = sseReader(r.body);
  await sse.next(':');
  const e3 = { id: crypto.randomUUID(), kind: 'call', at: Date.now(), from: '+70000000003', name: 'Контакт', text: null, tag: 'personal', code: null, note: null };
  res = await phoneCall('/api/v1/events', { ts: Date.now(), events: [e3] });
  assert.equal(res.body.accepted, 1);
  const got = await sse.next('event');
  assert.equal(got.id, e3.id);
  assert.equal(got.kind, 'call');
  assert.equal(got.device, pairId);

  // --- вход второго браузера через телефон ---
  r = await post('/api/v1/login/start', {});
  assert.equal(r.status, 200);
  const login = await r.json();
  assert.match(login.code, /^\d{6}$/);
  assert.ok(login.expires > Date.now());
  const waitP = api(`/api/v1/login/wait?sid=${encodeURIComponent(login.sid)}`, { headers: { 'User-Agent': CHROME_WIN } });
  await new Promise((ok) => setTimeout(ok, 100));
  const wrong = String((Number(login.code) + 1) % 1000000).padStart(6, '0');
  res = await phoneCall('/api/v1/approve', { ts: Date.now(), code: wrong });
  assert.deepEqual(res.body, { ok: false, error: 'code' });
  res = await phoneCall('/api/v1/approve', { ts: Date.now(), code: login.code });
  assert.deepEqual(res.body, { ok: true });
  const waitR = await waitP;
  assert.deepEqual(await waitR.json(), { approved: true, expired: false });
  const cookie2 = cookieFrom(waitR);
  r = await api('/api/v1/events', { headers: { cookie: cookie2 } });
  assert.equal(r.status, 200);
  assert.equal((await r.json()).events.length, 3);
  r = await api(`/api/v1/login/wait?sid=${encodeURIComponent(login.sid)}`);
  assert.deepEqual(await r.json(), { approved: false, expired: true }, 'код одноразовый');

  // --- телефон видит и отзывает сессии браузеров ---
  res = await phoneCall('/api/v1/sessions', { ts: Date.now() });
  assert.equal(res.body.sessions.length, 2);
  const id2 = sha256hex(cookie2.split('=')[1]).slice(0, 16);
  const s2 = res.body.sessions.find((x) => x.id === id2);
  assert.ok(s2, 'сессия второго браузера в списке');
  assert.equal(s2.ua, 'Chrome · Windows');
  assert.equal(s2.ip, '127.0.0.1');
  assert.ok(s2.created <= s2.lastSeen);
  const ac3 = new AbortController();
  r = await api('/api/v1/stream', { headers: { cookie: cookie2 }, signal: ac3.signal });
  const sse3 = sseReader(r.body);
  await sse3.next(':');
  res = await phoneCall('/api/v1/sessions/revoke', { ts: Date.now(), id: id2 });
  assert.deepEqual(res.body, { ok: true, revoked: 1 });
  assert.equal(await sse3.next('event'), null, 'поток отозванной сессии закрыт');
  r = await api('/api/v1/events', { headers: { cookie: cookie2 } });
  assert.equal(r.status, 401, 'отозванный браузер получает 401');
  r = await api('/api/v1/events', { headers: { cookie: cookie1 } });
  assert.equal(r.status, 200, 'другая сессия жива');
  res = await phoneCall('/api/v1/sessions/revoke', { ts: Date.now(), id: 'zz' });
  assert.equal(res.status, 400);

  // --- повтор и часы ---
  r = await post('/api/v1/hello', helloEnv);
  assert.equal(r.status, 409);
  assert.deepEqual(await r.json(), { error: 'replay' });
  res = await phoneCall('/api/v1/hello', { ts: Date.now() - 11 * 60000 });
  assert.equal(res.status, 409);
  assert.deepEqual(res.body, { error: 'clock' });
  r = await post('/api/v1/hello', { ...envelope('/api/v1/hello', { ts: Date.now() }), d: 'AAAAAAAAAAAAAAAAAAAAAA' });
  assert.equal(r.status, 401);
  assert.deepEqual(await r.json(), { error: 'auth' });
  r = await post('/api/v1/events', envelope('/api/v1/hello', { ts: Date.now() }));
  assert.equal(r.status, 401, 'конверт для другого пути');

  // --- настройки и удаление ---
  r = await post('/api/v1/settings', { retentionDays: 90 }, { cookie: cookie1 });
  assert.deepEqual(await r.json(), { ok: true, retentionDays: 90 });
  r = await post('/api/v1/settings', { retentionDays: 5000 }, { cookie: cookie1 });
  assert.equal(r.status, 400);
  r = await api('/api/v1/settings', { headers: { cookie: cookie1 } });
  assert.deepEqual(await r.json(), { retentionDays: 90 });
  r = await api(`/api/v1/events/${encodeURIComponent(e2.id)}`, { method: 'DELETE', headers: { cookie: cookie1 } });
  assert.deepEqual(await r.json(), { ok: true });
  assert.deepEqual(await sse.next('deleted'), { id: e2.id });

  // --- права на файлы ---
  const dd = path.join(dataDir, 'data');
  assert.equal(fs.statSync(dd).mode & 0o777, 0o700);
  for (const f of ['state.json', 'events.jsonl', 'nonces.txt']) {
    assert.equal(fs.statSync(path.join(dd, f)).mode & 0o777, 0o600, f);
  }
  assert.equal(fs.existsSync(path.join(dd, 'setup-code')), false, 'код настройки израсходован');
  assert.equal(srv.app.setupCode(), null);
  const stateFile = JSON.parse(fs.readFileSync(path.join(dd, 'state.json'), 'utf8'));
  assert.ok(!JSON.stringify(stateFile).includes(cookie1.split('=')[1]), 'сессия хранится только хэшем');

  // --- перезапуск: события, сессии и nonce сохранились ---
  sse.cancel();
  ac.abort();
  srv.server.close();
  srv = await startServer({ port: 0, host: '127.0.0.1', dataDir: dd, log: quiet });
  base = `http://127.0.0.1:${srv.port}`;
  phoneApi = phoneClient(base, pairId, k);
  r = await api('/api/v1/events', { headers: { cookie: cookie1 } });
  assert.deepEqual((await r.json()).events.map((e) => e.id), [e3.id, e1.id]);
  r = await post('/api/v1/hello', helloEnv);
  assert.equal(r.status, 409, 'повтор отклоняется и после перезапуска');

  // --- отключение с телефона ---
  const ac2 = new AbortController();
  r = await api('/api/v1/stream', { headers: { cookie: cookie1 }, signal: ac2.signal });
  const sse2 = sseReader(r.body);
  await sse2.next(':');
  res = await phoneCall('/api/v1/unpair', { ts: Date.now() });
  assert.deepEqual(res.body, { ok: true });
  assert.deepEqual(await sse2.next('state'), { paired: false, deviceName: null, pairedAt: null, devices: [], pending: [] });
  assert.equal(await sse2.next('event'), null, 'поток закрыт');
  st = await (await api('/api/v1/state', { headers: { cookie: cookie1 } })).json();
  assert.equal(st.paired, false);
  assert.equal(st.authed, false);
  r = await api('/api/v1/events', { headers: { cookie: cookie2 } });
  assert.equal(r.status, 401);
  res = await phoneCall('/api/v1/hello', { ts: Date.now() });
  assert.equal(res.status, 401);
  r = await post('/api/v1/login/start', {});
  assert.equal(r.status, 409);
  assert.match(srv.app.setupCode(), /^\d{8}$/, 'сервер снова свободен — новый код настройки');
  assert.equal(fs.readFileSync(path.join(dd, 'setup-code'), 'utf8').trim(), srv.app.setupCode());
});

test('лимит размера тела и лимит login/start', async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-test-'));
  const srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  t.after(() => { srv.server.close(); fs.rmSync(dataDir, { recursive: true, force: true }); });
  const base = `http://127.0.0.1:${srv.port}`;

  let r = await fetch(base + '/api/v1/pair/start', { method: 'POST', headers: JSON_H, body: JSON.stringify({ pub: 'x'.repeat(300 * 1024) }) });
  assert.equal(r.status, 413);

  const ph = await pairPhone(base, 'p', srv.app.setupCode());
  const codes = [];
  for (let i = 0; i < 10; i++) {
    r = await fetch(base + '/api/v1/login/start', { method: 'POST', headers: JSON_H, body: '{}' });
    assert.equal(r.status, 200);
    codes.push((await r.json()).code);
  }
  assert.equal(new Set(codes).size, 10, 'коды не повторяются');
  r = await fetch(base + '/api/v1/login/start', { method: 'POST', headers: JSON_H, body: '{}' });
  assert.equal(r.status, 429);

  r = await fetch(base + '/nope/../../etc/passwd');
  assert.equal(r.status, 404);
});

test('отзыв всех сессий браузеров с телефона', async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-test-'));
  const srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  t.after(() => { srv.server.close(); fs.rmSync(dataDir, { recursive: true, force: true }); });
  const base = `http://127.0.0.1:${srv.port}`;
  const ph = await pairPhone(base, 'p', srv.app.setupCode());
  const a = await browserLogin(base, ph.call);
  const b = await browserLogin(base, ph.call, CHROME_WIN);
  let res = await ph.call('/api/v1/sessions', { ts: Date.now() });
  assert.equal(res.body.sessions.length, 2);
  res = await ph.call('/api/v1/sessions/revoke', { ts: Date.now(), all: true });
  assert.deepEqual(res.body, { ok: true, revoked: 2 });
  for (const c of [a.cookie, b.cookie]) {
    const r = await fetch(base + '/api/v1/events', { headers: { cookie: c } });
    assert.equal(r.status, 401);
  }
  res = await ph.call('/api/v1/sessions', { ts: Date.now() });
  assert.deepEqual(res.body, { sessions: [] });
});

test('несколько телефонов: одобрение, отклонение, события, переименование, удаление', async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-test-'));
  const srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  t.after(() => { srv.server.close(); fs.rmSync(dataDir, { recursive: true, force: true }); });
  const base = `http://127.0.0.1:${srv.port}`;
  const get = (p, cookie) => fetch(base + p, { headers: cookie ? { cookie } : {} });

  const p1 = await pairPhone(base, 'Телефон 1', srv.app.setupCode());
  const { cookie } = await browserLogin(base, p1.call);
  const ac = new AbortController();
  let r = await fetch(base + '/api/v1/stream', { headers: { cookie }, signal: ac.signal });
  const sse = sseReader(r.body);
  await sse.next(':');
  t.after(() => { sse.cancel(); ac.abort(); });

  // --- второй телефон: start → reveal → не виден без сессии → confirm даёт approval ---
  const p2 = await startPhone(base, 'Телефон 2');
  let st = await (await get('/api/v1/state')).json();
  assert.equal(st.paired, true);
  assert.equal(st.pending, undefined, 'без сессии заявки не видны, пока есть телефоны');
  let sst = await sse.next('state');
  assert.equal(sst.pending.length, 1, 'SSE сообщает о новой заявке');
  assert.equal(sst.pending[0].phoneConfirmed, false);

  r = await postTo(base, '/api/v1/devices/approve', { pairId: p2.pairId });
  assert.equal(r.status, 401, 'без сессии разрешить нельзя');
  r = await get('/api/v1/devices');
  assert.equal(r.status, 401);

  let res = await p2.call(CONFIRM, { ts: Date.now(), name: 'Телефон 2' });
  assert.deepEqual(res.body, { ok: true, state: 'approval' });
  res = await p2.call(CONFIRM, { ts: Date.now(), name: 'Телефон 2' });
  assert.deepEqual(res.body, { ok: true, state: 'approval' }, 'повтор каждые 2 с — нормально');
  res = await p2.call('/api/v1/hello', { ts: Date.now() });
  assert.equal(res.status, 401, 'до разрешения второй телефон ещё не подключён');

  r = await get('/api/v1/devices', cookie);
  let dv = await r.json();
  assert.equal(dv.devices.length, 1);
  assert.deepEqual(Object.keys(dv.devices[0]).sort(), ['color', 'id', 'lastSeen', 'name', 'owner', 'pairedAt']);
  assert.equal(dv.devices[0].owner, true, 'первый телефон — владелец');
  assert.equal(dv.pending.length, 1);
  assert.deepEqual(dv.pending[0], { pairId: p2.pairId, name: 'Телефон 2', sas: p2.sas, at: dv.pending[0].at, phoneConfirmed: true, ip: '127.0.0.1' });

  r = await postTo(base, '/api/v1/devices/approve', { pairId: p2.pairId }, { cookie, 'Sec-Fetch-Site': 'cross-site' });
  assert.equal(r.status, 403);
  r = await postTo(base, '/api/v1/devices/approve', { pairId: p2.pairId }, { cookie });
  assert.equal(r.status, 200);
  assert.deepEqual(await r.json(), { ok: true, deviceId: p2.pairId });
  res = await p2.call(CONFIRM, { ts: Date.now(), name: 'Телефон 2' });
  assert.deepEqual(res.body, { ok: true, deviceId: p2.pairId }, 'следующий confirm даёт deviceId');
  res = await p2.call('/api/v1/hello', { ts: Date.now() });
  assert.equal(res.body.deviceName, 'Телефон 2');

  // --- третий телефон: разрешение с первого телефона раньше, чем подтверждение на новом ---
  const p3 = await startPhone(base, 'Телефон 3');
  res = await p1.call('/api/v1/devices', { ts: Date.now() });
  assert.equal(res.body.self, p1.pairId);
  assert.equal(res.body.devices.length, 2);
  assert.equal(res.body.pending.length, 1);
  assert.equal(res.body.pending[0].sas, p3.sas, 'телефон видит код новой заявки');
  res = await p1.call('/api/v1/devices/approve', { ts: Date.now(), pairId: p3.pairId });
  assert.deepEqual(res.body, { ok: true, state: 'waiting' });
  res = await p3.call(CONFIRM, { ts: Date.now(), name: 'Телефон 3' });
  assert.deepEqual(res.body, { ok: true, deviceId: p3.pairId }, 'разрешение раньше подтверждения');
  r = await get('/api/v1/devices', cookie);
  dv = await r.json();
  assert.deepEqual(dv.devices.map((d) => d.name), ['Телефон 1', 'Телефон 2', 'Телефон 3']);
  assert.deepEqual(dv.devices.map((d) => d.color), [0, 1, 2], 'цвета по кругу');
  assert.deepEqual(dv.pending, []);

  // --- отклонение ---
  const p4 = await startPhone(base, 'Телефон 4');
  res = await p1.call('/api/v1/devices/approve', { ts: Date.now(), pairId: 'nope' });
  assert.deepEqual(res.body, { ok: false, error: 'expired' });
  r = await postTo(base, '/api/v1/devices/reject', { pairId: p4.pairId }, { cookie });
  assert.deepEqual(await r.json(), { ok: true });
  res = await p4.call(CONFIRM, { ts: Date.now(), name: 'Телефон 4' });
  assert.equal(res.status, 410);
  assert.deepEqual(res.body, { error: 'expired' });
  const p5 = await startPhone(base, 'Телефон 5');
  // S5: не владелец не разрешает, не отклоняет и не удаляет чужие телефоны; вход браузера подтвердить может.
  res = await p2.call('/api/v1/devices/reject', { ts: Date.now(), pairId: p5.pairId });
  assert.deepEqual(res.body, { ok: false, error: 'owner' });
  res = await p2.call('/api/v1/devices/approve', { ts: Date.now(), pairId: p5.pairId });
  assert.deepEqual(res.body, { ok: false, error: 'owner' });
  res = await p2.call('/api/v1/devices/remove', { ts: Date.now(), id: p1.pairId });
  assert.deepEqual(res.body, { ok: false, error: 'owner' });
  res = await p2.call('/api/v1/devices', { ts: Date.now() });
  assert.deepEqual(res.body.devices.map((d) => d.owner), [true, false, false], 'телефон знает, кто владелец');
  const viaSecond = await browserLogin(base, p2.call);
  assert.ok(viaSecond.cookie, 'любой телефон подтверждает вход браузера');
  res = await p1.call('/api/v1/devices/reject', { ts: Date.now(), pairId: p5.pairId });
  assert.deepEqual(res.body, { ok: true });
  r = await postTo(base, '/api/v1/devices/approve', { pairId: p5.pairId }, { cookie });
  assert.equal(r.status, 410);

  // --- события помнят телефон ---
  const now = Date.now();
  await p1.call('/api/v1/events', { ts: Date.now(), events: [{ id: 'e-1', kind: 'sms', at: now - 3000, from: '1', name: null, text: 'от первого', tag: null, code: null, note: null }] });
  await p2.call('/api/v1/events', { ts: Date.now(), events: [{ id: 'e-2', kind: 'missed', at: now - 2000, from: '2', name: null, text: null, tag: null, code: null, note: null }] });
  const fromSse = await sse.next('event');
  assert.equal(fromSse.device, p1.pairId);
  r = await get('/api/v1/events', cookie);
  let evs = (await r.json()).events;
  assert.deepEqual(evs.map((e) => [e.id, e.device, e.deviceName]), [['e-2', p2.pairId, 'Телефон 2'], ['e-1', p1.pairId, 'Телефон 1']]);

  // --- переименование ---
  r = await postTo(base, '/api/v1/devices/rename', { id: p2.pairId, name: 'x'.repeat(41) }, { cookie });
  assert.equal(r.status, 400);
  r = await postTo(base, '/api/v1/devices/rename', { id: 'nope', name: 'Телефон 2б' }, { cookie });
  assert.equal(r.status, 404);
  r = await postTo(base, '/api/v1/devices/rename', { id: p2.pairId, name: 'Телефон 2б' }, { cookie });
  assert.deepEqual(await r.json(), { ok: true });
  res = await p2.call('/api/v1/hello', { ts: Date.now(), name: 'Телефон 2' });
  assert.equal(res.body.deviceName, 'Телефон 2б', 'hello не перезаписывает имя из браузера');

  // --- удаление одного не трогает остальных и сессии ---
  r = await fetch(`${base}/api/v1/devices/${encodeURIComponent(p2.pairId)}`, { method: 'DELETE', headers: { cookie } });
  assert.deepEqual(await r.json(), { ok: true });
  res = await p2.call('/api/v1/hello', { ts: Date.now() });
  assert.equal(res.status, 401, 'удалённый телефон отключён');
  r = await get('/api/v1/events', cookie);
  assert.equal(r.status, 200, 'сессия жива');
  evs = (await r.json()).events;
  assert.equal(evs.find((e) => e.id === 'e-2').deviceName, 'Телефон 2', 'у события удалённого телефона остаётся имя');
  res = await p1.call('/api/v1/devices/remove', { ts: Date.now(), id: p3.pairId });
  assert.deepEqual(res.body, { ok: true });
  res = await p1.call('/api/v1/devices/remove', { ts: Date.now(), id: p3.pairId });
  assert.deepEqual(res.body, { ok: false, error: 'not_found' });
  r = await get('/api/v1/devices', cookie);
  assert.deepEqual((await r.json()).devices.map((d) => d.id), [p1.pairId]);

  // --- удаление последнего: сервер свободен, сессии отозваны, события остались ---
  const p6 = await startPhone(base, 'Телефон 6');
  res = await p1.call('/api/v1/unpair', { ts: Date.now() });
  assert.deepEqual(res.body, { ok: true });
  r = await get('/api/v1/events', cookie);
  assert.equal(r.status, 401, 'сессии отозваны');
  st = await (await get('/api/v1/state')).json();
  assert.deepEqual(st, { paired: false, authed: false, pending: [] }, 'сервер свободен, старые заявки сброшены');
  res = await p6.call(CONFIRM, { ts: Date.now(), name: 'x' });
  assert.equal(res.status, 410, 'висящая заявка не может занять сервер');
  const again = await pairPhone(base, 'Телефон 7', srv.app.setupCode());
  const { cookie: c2 } = await browserLogin(base, again.call);
  r = await get('/api/v1/events', c2);
  assert.deepEqual((await r.json()).events.map((e) => e.id), ['e-2', 'e-1'], 'события сохранились');
});

test('удаление последнего телефона из браузера', async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-test-'));
  const srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  t.after(() => { srv.server.close(); fs.rmSync(dataDir, { recursive: true, force: true }); });
  const base = `http://127.0.0.1:${srv.port}`;
  const p1 = await pairPhone(base, 'Телефон 1', srv.app.setupCode());
  const { cookie } = await browserLogin(base, p1.call);
  let r = await fetch(`${base}/api/v1/devices/${encodeURIComponent(p1.pairId)}`, { method: 'DELETE', headers: { cookie } });
  assert.deepEqual(await r.json(), { ok: true });
  r = await fetch(base + '/api/v1/devices', { headers: { cookie } });
  assert.equal(r.status, 401);
  const st = await (await fetch(base + '/api/v1/state')).json();
  assert.equal(st.paired, false);
});

test('переход со старого state.json с одним телефоном', async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-test-'));
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }));
  const k = crypto.randomBytes(32);
  const id = b64u(crypto.randomBytes(16));
  const token = b64u(crypto.randomBytes(32));
  const old = {
    version: 1,
    phone: { id, key: b64u(k), name: 'Телефон 1', pairedAt: 1766000000000 },
    sessions: { [sha256hex(token)]: { created: Date.now() } },
    settings: { retentionDays: 0 },
  };
  fs.writeFileSync(path.join(dataDir, 'state.json'), JSON.stringify(old), { mode: 0o600 });
  fs.writeFileSync(path.join(dataDir, 'events.jsonl'), JSON.stringify({ id: 'old-1', kind: 'sms', at: 1766000001000, from: '1', name: null, text: 'старое', tag: null, code: null, note: null }) + '\n', { mode: 0o600 });

  const srv = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: quiet });
  t.after(() => srv.server.close());
  const base = `http://127.0.0.1:${srv.port}`;
  const cookie = `pb_session=${token}`;

  const saved = JSON.parse(fs.readFileSync(path.join(dataDir, 'state.json'), 'utf8'));
  assert.equal(saved.phone, undefined);
  assert.equal(saved.devices.length, 1);
  assert.deepEqual({ ...saved.devices[0], lastSeen: null }, { id, key: b64u(k), name: 'Телефон 1', pairedAt: 1766000000000, lastSeen: null, color: 0 });
  assert.equal(srv.app.setupCode(), null, 'телефон есть — кода настройки нет');

  let r = await fetch(base + '/api/v1/devices', { headers: { cookie } });
  assert.equal(r.status, 200, 'старая сессия работает');
  const dv = await r.json();
  assert.equal(dv.devices[0].id, id);
  const ph = phoneClient(base, id, k);
  const res = await ph.call('/api/v1/hello', { ts: Date.now() });
  assert.equal(res.body.deviceName, 'Телефон 1', 'старый телефон продолжает работать');
  r = await fetch(base + '/api/v1/events', { headers: { cookie } });
  const ev = (await r.json()).events[0];
  assert.equal(ev.device, id, 'старым событиям проставлен телефон');
  assert.equal(ev.deviceName, 'Телефон 1');
});
