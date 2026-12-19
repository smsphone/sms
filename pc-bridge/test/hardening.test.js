// Проверки ужесточения: пределы pair/start и заявок, права сессий не от владельца, пределы событий, зеркала и команд,
// адрес за прокси без X-Forwarded-For, cookie __Host-, предпросмотр входа браузера на телефоне.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { newKeyPair, b64u, sha256 } from '../lib/crypto.js';
import { clientIp } from '../lib/http.js';
import { Mirror } from '../lib/mirror.js';
import { MAX_OPEN } from '../lib/commands.js';
import { CHROME_WIN, postTo, pairPhone, startPhone, browserLogin, tempServer, sseReader, CONFIRM } from './helpers.js';

const commit = () => b64u(sha256(newKeyPair().pub));
const via = (from) => ({ 'X-Forwarded-For': from, 'X-Forwarded-Proto': 'https' });

/** Сервер с владельцем p1, вторым телефоном p2 и сессиями: owner (вход подтвердил p1) и viaP2 (подтвердил p2). */
async function twoPhones(t) {
  const { base, setup, srv } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  const owner = await browserLogin(base, p1.call);
  const p2 = await startPhone(base, 'Телефон 2');
  await p2.call(CONFIRM, { ts: Date.now(), name: 'Телефон 2' });
  const r = await postTo(base, '/api/v1/devices/approve', { pairId: p2.pairId }, { cookie: owner.cookie });
  assert.equal(r.status, 200);
  const viaP2 = await browserLogin(base, p2.call);
  return { base, srv, p1, p2, owner: owner.cookie, viaP2: viaP2.cookie };
}

test('pair/start: не больше 10 в минуту с адреса (IPv6 — с сети /64) и 20 в минуту со всех', async (t) => {
  const { base, setup } = await tempServer(t, { loopback: () => true, trustProxy: 'loopback' });
  await pairPhone(base, 'Телефон 1', setup(), via('192.168.0.20'));
  const start = (from) => postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'x' }, via(from));
  for (let i = 1; i <= 10; i++) assert.equal((await start(`fd00:1:2:3::${i}`)).status, 200, 'сеть /64: ' + i);
  let r = await start('fd00:1:2:3::99');
  assert.equal(r.status, 429, 'та же сеть /64 — 11-й запуск');
  assert.equal((await start('fd00:1:2:4::1')).status, 200, 'другая сеть /64');
  // Общий предел: всего 20 в минуту (уже было 1 + 10 + 1 = 12 удачных; отказ по адресу в общий не идёт).
  let ok = 0;
  for (let i = 1; i <= 12; i++) if ((await start(`10.0.${i}.1`)).status === 200) ok++;
  assert.equal(ok, 8, 'дальше 20 в минуту — 429 с любого адреса');
  r = await start('10.9.9.9');
  assert.equal(r.status, 429);
  assert.deepEqual(await r.json(), { error: 'rate' });
});

test('Заявки: раскрытые (с кодом сверки) новыми не вытесняются — 429; заявка с того же адреса заменяет старую', async (t) => {
  const { base, setup } = await tempServer(t, { loopback: () => true, trustProxy: 'loopback' });
  const p1 = await pairPhone(base, 'Телефон 1', setup(), via('192.168.0.20'));
  const a = await startPhone(base, 'A', via('192.168.0.31'));
  const b = await startPhone(base, 'B', via('192.168.0.32'));
  const c = await startPhone(base, 'C', via('192.168.0.33'));
  let r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'D' }, via('192.168.0.34'));
  assert.equal(r.status, 429);
  assert.deepEqual(await r.json(), { error: 'pending' });
  let res = await p1.call('/api/v1/devices', { ts: Date.now() });
  assert.deepEqual(res.body.pending.map((x) => x.pairId), [a.pairId, b.pairId, c.pairId], 'раскрытые заявки на месте');
  // Телефон B начал заново: его старая заявка уступает место новой.
  const b2 = await startPhone(base, 'B', via('192.168.0.32'));
  res = await p1.call('/api/v1/devices', { ts: Date.now() });
  assert.deepEqual(res.body.pending.map((x) => x.pairId).sort(), [a.pairId, c.pairId, b2.pairId].sort());
  // Нераскрытая заявка вытесняется.
  r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'E' }, via('192.168.0.35'));
  assert.equal(r.status, 429, 'все три раскрыты');
  await p1.call('/api/v1/devices/reject', { ts: Date.now(), pairId: a.pairId });
  r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'E' }, via('192.168.0.35'));
  assert.equal(r.status, 200);
  r = await postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'F' }, via('192.168.0.36'));
  assert.equal(r.status, 200, 'нераскрытая E вытеснена');
});

test('Сессия не от владельца: лента, переписка, поиск и команды — только своего телефона; удалить всё и настройки — нельзя', async (t) => {
  const { base, p1, p2, owner, viaP2 } = await twoPhones(t);
  const get = (p, cookie) => fetch(base + p, { headers: { cookie } });
  const msg = (mid, body) => ({ mid, thread: 1, address: '+70000000001', name: null, body, at: Date.now(), type: 'in', read: true, sim: null });
  await p1.call('/api/v1/sync/messages', { ts: Date.now(), reset: true, messages: [msg('1', 'секрет первого')], done: true });
  await p2.call('/api/v1/sync/messages', { ts: Date.now(), reset: true, messages: [msg('1', 'секрет второго')], done: true });

  // SSE: события первого телефона сессии второго не приходят.
  const ac = new AbortController();
  t.after(() => ac.abort());
  const s = sseReader((await fetch(base + '/api/v1/stream', { headers: { cookie: viaP2 }, signal: ac.signal })).body);
  await s.next(':');
  await p1.call('/api/v1/events', { ts: Date.now(), events: [{ id: 'e1', kind: 'sms', at: Date.now(), from: '1', text: 'первый' }] });
  await p2.call('/api/v1/events', { ts: Date.now(), events: [{ id: 'e2', kind: 'sms', at: Date.now(), from: '2', text: 'второй' }] });
  assert.equal((await s.next('event')).id, 'e2', 'первым пришло событие своего телефона');

  let r = await get('/api/v1/events', viaP2);
  assert.deepEqual((await r.json()).events.filter((e) => e.kind !== 'server').map((e) => e.id), ['e2']);
  r = await get('/api/v1/events', owner);
  assert.deepEqual((await r.json()).events.map((e) => e.id).sort(), ['e1', 'e2'], 'владелец видит всё');

  r = await get('/api/v1/threads', viaP2);
  assert.deepEqual((await r.json()).threads.map((x) => x.device), [p2.pairId]);
  r = await get('/api/v1/threads?device=' + encodeURIComponent(p1.pairId), viaP2);
  assert.equal(r.status, 403);
  assert.deepEqual(await r.json(), { error: 'device' });
  r = await get(`/api/v1/threads/${encodeURIComponent(p1.pairId)}/1`, viaP2);
  assert.equal(r.status, 403);
  r = await get('/api/v1/search?q=' + encodeURIComponent('секрет'), viaP2);
  assert.deepEqual((await r.json()).messages.map((m) => m.body), ['секрет второго']);
  r = await get('/api/v1/search?q=' + encodeURIComponent('секрет'), owner);
  assert.equal((await r.json()).messages.length, 2);

  r = await postTo(base, '/api/v1/commands', { device: p1.pairId, type: 'resync' }, { cookie: viaP2 });
  assert.equal(r.status, 403);
  assert.deepEqual(await r.json(), { error: 'device' });
  r = await postTo(base, '/api/v1/commands', { device: p2.pairId, type: 'resync' }, { cookie: viaP2 });
  assert.equal(r.status, 200, 'своему телефону — можно');
  r = await postTo(base, '/api/v1/commands', { device: p1.pairId, type: 'resync' }, { cookie: owner });
  assert.equal(r.status, 200, 'владелец — любому');
  r = await get('/api/v1/commands', viaP2);
  assert.deepEqual([...new Set((await r.json()).commands.map((c) => c.device))], [p2.pairId]);
  r = await get('/api/v1/commands?device=' + encodeURIComponent(p1.pairId), viaP2);
  assert.equal(r.status, 403);

  r = await get('/api/v1/devices', viaP2);
  let dv = await r.json();
  assert.equal(dv.manage, false);
  assert.equal(dv.scope, p2.pairId);
  r = await get('/api/v1/devices', owner);
  dv = await r.json();
  assert.equal(dv.scope, null);

  r = await fetch(base + '/api/v1/events/e1', { method: 'DELETE', headers: { cookie: viaP2 } });
  assert.equal(r.status, 404, 'чужое событие не удалить');
  r = await fetch(base + '/api/v1/events', { method: 'DELETE', headers: { cookie: viaP2 } });
  assert.equal(r.status, 403);
  assert.deepEqual(await r.json(), { error: 'owner' });
  r = await postTo(base, '/api/v1/settings', { retentionDays: 0 }, { cookie: viaP2 });
  assert.equal(r.status, 403);
  r = await get('/api/v1/settings', viaP2);
  assert.equal(r.status, 200, 'посмотреть настройки можно');
  r = await fetch(base + '/api/v1/events/e2', { method: 'DELETE', headers: { cookie: viaP2 } });
  assert.equal(r.status, 200, 'своё событие — можно');
  r = await postTo(base, '/api/v1/settings', { retentionDays: 0 }, { cookie: owner });
  assert.equal(r.status, 200);
  r = await fetch(base + '/api/v1/events', { method: 'DELETE', headers: { cookie: owner } });
  assert.equal(r.status, 200);
});

test('События: повтор — по (телефон, id); время из будущего обрезается до «сейчас + 10 минут»', async (t) => {
  const { base, p1, p2, owner } = await twoPhones(t);
  const far = Date.now() + 365 * 86400000;
  let res = await p1.call('/api/v1/events', { ts: Date.now(), events: [{ id: 'same', kind: 'sms', at: far, from: '1', text: 'a' }] });
  assert.deepEqual(res.body, { ok: true, accepted: 1 });
  res = await p2.call('/api/v1/events', { ts: Date.now(), events: [{ id: 'same', kind: 'sms', at: Date.now(), from: '2', text: 'b' }] });
  res = await p1.call('/api/v1/events', { ts: Date.now(), events: [{ id: 'same', kind: 'sms', at: Date.now(), from: '1', text: 'повтор' }] });
  const list = (await (await fetch(base + '/api/v1/events', { headers: { cookie: owner } })).json()).events.filter((e) => e.id === 'same');
  assert.equal(list.length, 2, 'одинаковый id у разных телефонов — два события, повтор того же телефона — нет');
  const mine = list.find((e) => e.device === p1.pairId);
  assert.equal(mine.text, 'a');
  assert.ok(mine.at <= Date.now() + 600000 && mine.at > Date.now() + 590000, 'время обрезано');
});

test('Зеркало: предел сообщений и байт — новые сверх предела не сохраняются, замена существующих — да', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-mirror-'));
  try {
    const msg = (mid, body = 'x') => ({ mid, thread: 1, address: '1', name: null, body, at: 1000 + Number(mid), type: 'in', read: true, sim: null });
    const m = new Mirror(path.join(dir, 'm.jsonl'), { maxMsgs: 3, maxBytes: 1e6 }).load();
    let r = m.apply({ messages: [msg('1'), msg('2'), msg('3'), msg('4')], deleted: [] });
    assert.equal(r.stored, 3);
    assert.equal(r.full, true);
    r = m.apply({ messages: [msg('1', 'обновлено')], deleted: [] });
    assert.deepEqual([r.stored, r.full], [1, false], 'замена существующего — можно');
    m.apply({ messages: [], deleted: ['2'] });
    r = m.apply({ messages: [msg('4')], deleted: [] });
    assert.deepEqual([r.stored, r.full], [1, false], 'после удаления место есть');

    const b = new Mirror(path.join(dir, 'b.jsonl'), { maxMsgs: 100, maxBytes: 2000 }).load();
    r = b.apply({ messages: [msg('1', 'я'.repeat(500)), msg('2', 'я'.repeat(500)), msg('3', 'я'.repeat(500))], deleted: [] });
    assert.equal(r.stored, 1, 'кириллица — 2 байта на букву: второе сообщение уже не влезает');
    assert.equal(r.full, true);
    assert.ok(b.bytes <= 2000);
    const again = new Mirror(path.join(dir, 'b.jsonl')).load();
    assert.equal(again.bytes, b.bytes, 'размер считается и при загрузке');
    b.apply({ reset: true, messages: [], deleted: [] });
    assert.equal(b.bytes, 0);
  } finally { fs.rmSync(dir, { recursive: true, force: true }); }
});

test(`Команды: не больше ${MAX_OPEN} незавершённых на телефон — дальше 429`, async (t) => {
  const { base, setup } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  let sent = 0;
  let last = null;
  // 30 команд в минуту на сессию — поэтому несколько сессий.
  while (sent < MAX_OPEN) {
    const { cookie } = await browserLogin(base, p1.call);
    for (let i = 0; i < 30 && sent < MAX_OPEN; i++, sent++) {
      last = await postTo(base, '/api/v1/commands', { device: p1.pairId, type: 'read', thread: i }, { cookie });
      assert.equal(last.status, 200);
    }
  }
  const { cookie } = await browserLogin(base, p1.call);
  let r = await postTo(base, '/api/v1/commands', { device: p1.pairId, type: 'read', thread: 1 }, { cookie });
  assert.equal(r.status, 429);
  assert.deepEqual(await r.json(), { error: 'queue_full' });
  // Телефон забрал и выполнил одну — место появилось.
  const res = await p1.call('/api/v1/commands/wait', { ts: Date.now(), nowait: false });
  const first = res.body.commands[0];
  await p1.call('/api/v1/commands/wait', { ts: Date.now(), results: res.body.commands.map((c) => ({ id: c.id, ok: true })), nowait: true });
  assert.ok(first);
  r = await postTo(base, '/api/v1/commands', { device: p1.pairId, type: 'read', thread: 1 }, { cookie });
  assert.equal(r.status, 200);
});

test('TRUST_PROXY: прокси без X-Forwarded-For — адрес неизвестен, а не 127.0.0.1', () => {
  const req = (headers) => ({ socket: { remoteAddress: '127.0.0.1' }, headers });
  assert.equal(clientIp(req({}), () => true), 'unknown');
  assert.equal(clientIp(req({ 'x-forwarded-for': '192.168.0.5, 10.0.0.1' }), () => true), '10.0.0.1');
  assert.equal(clientIp(req({}), () => false), '127.0.0.1', 'без прокси — адрес соединения');
});

test('Cookie: по HTTPS — __Host-pb_session (Secure, Path=/, без Domain); старая pb_session по HTTPS не принимается', async (t) => {
  const { base, setup } = await tempServer(t, { loopback: () => true, trustProxy: 'loopback' });
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  const https = via('192.168.0.20');
  const { cookie } = await browserLogin(base, p1.call, CHROME_WIN, https);
  assert.match(cookie, /^__Host-pb_session=/);
  let r = await fetch(base + '/api/v1/events', { headers: { ...https, cookie } });
  assert.equal(r.status, 200);
  const legacy = cookie.replace('__Host-pb_session', 'pb_session');
  r = await fetch(base + '/api/v1/events', { headers: { ...https, cookie: legacy } });
  assert.equal(r.status, 401, 'без приставки по HTTPS — нет');
  r = await postTo(base, '/api/v1/logout', {}, { ...https, cookie });
  const sc = r.headers.getSetCookie();
  assert.ok(sc.some((c) => /^__Host-pb_session=; .*Max-Age=0.*Secure/.test(c)));
  assert.ok(sc.every((c) => !/Domain=/i.test(c)));
  // Напрямую с этой машины по HTTP — прежняя pb_session без Secure.
  const local = await browserLogin(base, p1.call);
  assert.match(local.cookie, /^pb_session=/);
});

test('Вход браузера: телефон перед подтверждением видит описание браузера и его адрес', async (t) => {
  const { base, setup } = await tempServer(t, { loopback: () => true, trustProxy: 'loopback' });
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  let r = await postTo(base, '/api/v1/login/start', {}, { ...via('192.168.0.42'), 'User-Agent': CHROME_WIN });
  const login = await r.json();
  let res = await p1.call('/api/v1/approve/preview', { ts: Date.now(), code: login.code });
  assert.equal(res.body.ok, true);
  assert.equal(res.body.ua, 'Chrome · Windows');
  assert.equal(res.body.ip, '192.168.0.42');
  assert.ok(Math.abs(res.body.at - Date.now()) < 5000);
  res = await p1.call('/api/v1/approve/preview', { ts: Date.now(), code: login.code === '000000' ? '000001' : '000000' });
  assert.deepEqual(res.body, { ok: false, error: 'code' });
  res = await p1.call('/api/v1/approve', { ts: Date.now(), code: login.code });
  assert.deepEqual(res.body, { ok: true });
  res = await p1.call('/api/v1/approve/preview', { ts: Date.now(), code: login.code });
  assert.deepEqual(res.body, { ok: false, error: 'code' }, 'подтверждённый вход больше не показывается');
});
