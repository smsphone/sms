// Пределы финального аудита: лента событий на телефон (число, байты, загрузка events.jsonl), частота запросов телефона,
// login/start (по адресу, всего, 429 вместо вытеснения), pair/start в час и одна раскрытая заявка с адреса, IP заявки,
// список сессий для телефона не владельца.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { randomBytes } from 'node:crypto';
import { newKeyPair, b64u, sha256 } from '../lib/crypto.js';
import { Store } from '../lib/store.js';
import { PHONE_PER_MIN, PHONE_WAIT_PER_MIN, LOGIN_START_PER_IP, LOGINS_PER_IP, MAX_LOGINS, PAIR_START_PER_IP_HOUR } from '../lib/app.js';
import { postTo, pairPhone, startPhone, browserLogin, phoneClient, tempServer, CONFIRM } from './helpers.js';

const commit = () => b64u(sha256(newKeyPair().pub));
const via = (from) => ({ 'X-Forwarded-For': from, 'X-Forwarded-Proto': 'https' });
const proxied = { loopback: () => true, trustProxy: 'loopback' };

function tempDir(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-limits-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  return dir;
}

const ev = (device, id, at, text = 'x') => ({ id, kind: 'sms', at, from: '1', name: null, text, tag: null, code: null, note: null, logo: null, device, deviceName: device });
const fileIds = (dir) => fs.readFileSync(path.join(dir, 'events.jsonl'), 'utf8').trim().split('\n').filter(Boolean).map((l) => JSON.parse(l).id);

test('Лента: сверх предела событий телефона удаляются его самые старые — до 90 % предела; другие телефоны не трогаются', (t) => {
  const dir = tempDir(t);
  const s = new Store(dir, { maxEvents: 10, maxEventBytes: 1e9 });
  s.load();
  const trimmed = [];
  s.onTrim = (device, n) => trimmed.push([device, n]);
  s.addEvents([ev('B', 'b1', 5), ev('B', 'b2', 6)]);
  for (let i = 1; i <= 10; i++) s.addEvents([ev('A', 'a' + i, 100 + i)]);
  assert.equal(s.usageOf('A').n, 10, 'ровно предел — ещё ничего не удалено');
  // Пришло событие со старым временем: оно и самые старые уходят первыми.
  const added = s.addEvents([ev('A', 'a11', 200), ev('A', 'old', 1)]);
  assert.deepEqual(added.map((e) => e.id), ['a11'], 'самое старое удалено сразу, в ленту не попало');
  assert.equal(s.usageOf('A').n, 9);
  assert.deepEqual(trimmed, [['A', 3]]);
  const ids = s.listEvents(null, 100).map((e) => e.id);
  assert.deepEqual(ids, ['a11', 'a10', 'a9', 'a8', 'a7', 'a6', 'a5', 'a4', 'a3', 'b2', 'b1']);
  assert.deepEqual(fileIds(dir).sort(), [...ids].sort(), 'файл переписан без удалённых');
  // Удалённое событие можно прислать снова (повтором оно больше не считается) — и оно снова самое старое.
  assert.deepEqual(s.addEvents([ev('A', 'a1', 101)]).map((e) => e.id), ['a1']);
  assert.equal(s.usageOf('B').n, 2, 'другой телефон не тронут');
  // Счётчики сходятся после удаления и срока хранения.
  s.deleteEvent('a11');
  assert.equal(s.usageOf('A').n, 9);
  s.deleteAll();
  assert.deepEqual(s.usageOf('A'), { n: 0, bytes: 0 });
});

test('Лента: предел байт телефона; события сервера считаются отдельно', (t) => {
  const dir = tempDir(t);
  const s = new Store(dir, { maxEvents: 1000, maxEventBytes: 4000 });
  s.load();
  for (let i = 1; i <= 6; i++) s.addEvents([ev('A', 'a' + i, i, 'я'.repeat(300))]); // ~800 байт каждое
  const u = s.usageOf('A');
  assert.ok(u.bytes <= 4000 * 0.9, 'после удаления — не больше 90 % предела: ' + u.bytes);
  assert.equal(s.listEvents(null, 100)[u.n - 1].id, 'a' + (7 - u.n), 'остались самые новые');
  const bytes = fs.statSync(path.join(dir, 'events.jsonl')).size;
  assert.equal(bytes, u.bytes, 'счётчик байт совпадает с файлом');
  s.addEvents([{ ...ev(null, 'srv', 10), kind: 'server' }]);
  assert.equal(s.usageOf(null).n, 1);
  assert.equal(s.usageOf('A').n, u.n);
});

test('events.jsonl при загрузке: читается только хвост в пределах, лишнее удаляется, длинные строки пропускаются', (t) => {
  const dir = tempDir(t);
  const lines = [];
  for (let i = 1; i <= 30; i++) lines.push(JSON.stringify(ev('A', 'a' + i, i)));
  lines.splice(10, 0, JSON.stringify(ev('A', 'long', 50, 'x')).replace('"x"', JSON.stringify('x'.repeat(300 * 1024))));
  fs.writeFileSync(path.join(dir, 'events.jsonl'), lines.join('\n') + '\n');
  // Предел числа: 20 событий → после загрузки 18 самых новых.
  let s = new Store(dir, { maxEvents: 20, maxEventBytes: 1e9 });
  s.load();
  assert.equal(s.usageOf('A').n, 18);
  assert.equal(s.listEvents(null, 100).at(-1).id, 'a13');
  assert.ok(!s.byId.has('A\nlong'), 'строка длиннее 256 КБ пропущена');
  assert.equal(fileIds(dir).length, 18, 'файл переписан');

  // Предел чтения: из большого файла читается только хвост (последние строки), оборванная первая строка пропускается.
  const big = [];
  for (let i = 1; i <= 1000; i++) big.push(JSON.stringify(ev('A', 'b' + i, i)));
  fs.writeFileSync(path.join(dir, 'events.jsonl'), big.join('\n') + '\n');
  const tail = Buffer.byteLength(big.slice(-100).join('\n') + '\n') + 5; // 100 строк и обрывок 101-й
  s = new Store(dir, { maxEvents: 1e6, maxEventBytes: 1e9, maxFileBytes: tail });
  s.load();
  const ids = s.listEvents(null, 2000).map((e) => e.id);
  assert.equal(ids.length, 100, 'обрывок строки перед хвостом не читается');
  assert.equal(ids.at(-1), 'b901');
  assert.equal(fileIds(dir).length, 100);
  // По умолчанию предел чтения — предел байт на каждый подключённый телефон и ещё один.
  s = new Store(dir, { maxEvents: 1e6, maxEventBytes: 1000 });
  s.load();
  assert.ok(s.usageOf('A').bytes <= 1000);
});

test(`Телефон: не больше ${PHONE_PER_MIN} запросов в минуту по id, после проверки подписи; commands/wait — отдельный счёт`, async (t) => {
  const { base, setup } = await tempServer(t);
  const p1 = await pairPhone(base, 'Телефон 1', setup());
  // Чужой без ключа места телефона не тратит: неверная подпись — 401 и не считается.
  const forged = phoneClient(base, p1.pairId, randomBytes(32));
  for (let i = 0; i < 20; i++) assert.equal((await forged.call('/api/v1/hello', { ts: Date.now() })).status, 401);
  // Конверт без X-Phonepc-Auth (старое приложение) считается так же.
  let r = await postTo(base, '/api/v1/hello', p1.envelope('/api/v1/hello', { ts: Date.now() }));
  assert.equal(r.status, 200);
  for (let i = 1; i < PHONE_PER_MIN; i++) assert.equal((await p1.call('/api/v1/hello', { ts: Date.now() })).status, 200, 'запрос ' + i);
  let res = await p1.call('/api/v1/events', { ts: Date.now(), events: [] });
  assert.deepEqual([res.status, res.body], [429, { error: 'rate' }]);
  r = await postTo(base, '/api/v1/hello', p1.envelope('/api/v1/hello', { ts: Date.now() }));
  assert.deepEqual([r.status, await r.json()], [429, { error: 'rate' }], 'и без заголовка');
  // Долгий опрос команд от этого не останавливается.
  res = await p1.call('/api/v1/commands/wait', { ts: Date.now(), nowait: true });
  assert.deepEqual([res.status, res.body], [200, { commands: [] }]);
  for (let i = 1; i < PHONE_WAIT_PER_MIN; i++) await p1.call('/api/v1/commands/wait', { ts: Date.now(), nowait: true });
  res = await p1.call('/api/v1/commands/wait', { ts: Date.now(), nowait: true });
  assert.equal(res.status, 429, 'но и у commands/wait есть свой предел');
});

test('login/start: предел по адресу (IPv6 — сеть /64), не больше 5 заявок с адреса, всего 50 — дальше 429 busy, старые не вытесняются', async (t) => {
  const { base, setup } = await tempServer(t, { ...proxied, limits: { loginStartAll: 1000 } });
  const p1 = await pairPhone(base, 'Телефон 1', setup(), via('192.168.0.20'));
  const start = async (from) => {
    const r = await postTo(base, '/api/v1/login/start', {}, via(from));
    return { status: r.status, body: await r.json() };
  };
  const waitOf = async (sid, from) => (await (await fetch(`${base}/api/v1/login/wait?sid=${sid}`, { headers: via(from) })).json());

  const first = [];
  for (let i = 1; i <= LOGIN_START_PER_IP; i++) first.push(await start(`fd00:1:2:3::${i}`));
  assert.ok(first.every((x) => x.status === 200));
  assert.deepEqual(await start('fd00:1:2:3::ffff'), { status: 429, body: { error: 'rate' } }, 'та же сеть /64');
  // С одного адреса действуют только последние 5: самые старые заменены.
  assert.deepEqual(await waitOf(first[0].body.sid, 'fd00:1:2:3::1'), { approved: false, expired: true });
  let res = await p1.call('/api/v1/approve/preview', { ts: Date.now(), code: first[LOGIN_START_PER_IP - LOGINS_PER_IP].body.code });
  assert.equal(res.body.ok, true, 'пятая с конца жива');

  // Заполняем все места с разных адресов: 5 уже есть, ещё 45.
  for (let i = 1; i <= MAX_LOGINS - LOGINS_PER_IP; i++) assert.equal((await start(`10.0.${Math.ceil(i / 5)}.${i}`)).status, 200, 'вход ' + i);
  assert.deepEqual(await start('10.9.9.9'), { status: 429, body: { error: 'busy' } });
  res = await p1.call('/api/v1/approve/preview', { ts: Date.now(), code: first.at(-1).body.code });
  assert.equal(res.body.ok, true, 'чужие заявки не вытеснены');
});

test('login/start: общий предел в минуту со всех адресов', async (t) => {
  const { base, setup } = await tempServer(t, { ...proxied, limits: { loginStartAll: 3 } });
  await pairPhone(base, 'Телефон 1', setup(), via('192.168.0.20'));
  for (let i = 1; i <= 3; i++) assert.equal((await postTo(base, '/api/v1/login/start', {}, via(`10.1.0.${i}`))).status, 200);
  const r = await postTo(base, '/api/v1/login/start', {}, via('10.1.0.99'));
  assert.deepEqual([r.status, await r.json()], [429, { error: 'rate' }]);
});

test(`pair/start: не больше ${PAIR_START_PER_IP_HOUR} в час с адреса`, async (t) => {
  const { base, setup } = await tempServer(t, { ...proxied, limits: { pairStartPerIp: 1000, pairStartAll: 1000 } });
  await pairPhone(base, 'Телефон 1', setup(), via('192.168.0.20'));
  const start = (from) => postTo(base, '/api/v1/pair/start', { commit: commit(), name: 'x' }, via(from));
  for (let i = 1; i <= PAIR_START_PER_IP_HOUR; i++) assert.equal((await start(`fd00:1:2:3::${i}`)).status, 200, 'запуск ' + i);
  const r = await start('fd00:1:2:3::abcd');
  assert.deepEqual([r.status, await r.json()], [429, { error: 'rate' }]);
  assert.equal((await start('fd00:1:2:4::1')).status, 200, 'другая сеть /64');
});

test('Заявки: с одного адреса раскрыта только одна (новая заменяет прежнюю); браузер и телефоны видят IP заявки', async (t) => {
  const { base, setup } = await tempServer(t, proxied);
  const free = await startPhone(base, 'Телефон 1', via('192.168.0.20'));
  const st = await (await fetch(base + '/api/v1/state', { headers: via('192.168.0.20') })).json();
  assert.deepEqual(Object.keys(st.pending[0]).sort(), ['at', 'name', 'pairId', 'sas'], 'без сессии адрес заявки не отдаётся');
  const res0 = await free.call(CONFIRM, { ts: Date.now(), name: 'Телефон 1', setup: setup() }, via('192.168.0.20'));
  assert.equal(res0.body.ok, true);
  const p1 = free;
  const owner = await browserLogin(base, p1.call, null, via('192.168.0.20'));

  const a = await startPhone(base, 'A', via('fd00:1:2:3::1'));
  const b = await startPhone(base, 'B', via('192.168.0.32'));
  const a2 = await startPhone(base, 'A2', via('fd00:1:2:3::2')); // та же сеть /64
  const dv = await (await fetch(base + '/api/v1/devices', { headers: { ...via('192.168.0.20'), cookie: owner.cookie } })).json();
  assert.deepEqual(dv.pending.map((x) => [x.pairId, x.ip]).sort(), [[a2.pairId, 'fd00:1:2:3::2'], [b.pairId, '192.168.0.32']].sort());
  let res = await a.call(CONFIRM, { ts: Date.now(), name: 'A' });
  assert.equal(res.status, 410, 'прежняя заявка с того же адреса удалена');
  res = await p1.call('/api/v1/devices', { ts: Date.now() });
  assert.deepEqual(res.body.pending.map((x) => x.ip).sort(), ['192.168.0.32', 'fd00:1:2:3::2'], 'телефон тоже видит адрес');
});
