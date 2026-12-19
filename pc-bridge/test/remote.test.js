// Управление с ПК: зеркало переписки (sync/messages) и очередь команд (commands, commands/wait).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { startServer } from '../lib/app.js';
import { postTo, pairPhone, browserLogin, sseReader, tempServer, startPhone, phoneClient } from './helpers.js';

const SYNC = '/api/v1/sync/messages';
const WAIT = '/api/v1/commands/wait';

const msg = (mid, thread, at, over = {}) => ({
  mid: String(mid), thread, address: '+7000000' + String(thread).padStart(4, '0'), name: null, body: 'сообщение ' + mid,
  at, type: 'in', read: true, sim: 1, tag: null, code: null, note: null, logo: null, ...over,
});

/** Сервер + телефон + вошедший браузер + SSE. */
async function setup(t, opts) {
  const env = await tempServer(t, opts);
  const phone = await pairPhone(env.base, 'Телефон 1', env.setup());
  const { cookie } = await browserLogin(env.base, phone.call);
  const ac = new AbortController();
  const r = await fetch(env.base + '/api/v1/stream', { headers: { cookie }, signal: ac.signal });
  const sse = sseReader(r.body);
  await sse.next(':');
  t.after(() => { sse.cancel(); ac.abort(); });
  const get = async (p) => {
    const res = await fetch(env.base + p, { headers: { cookie } });
    return { status: res.status, body: await res.json() };
  };
  const command = async (body, headers = {}) => {
    const res = await postTo(env.base, '/api/v1/commands', body, { cookie, ...headers });
    return { status: res.status, body: await res.json() };
  };
  return { ...env, phone, cookie, sse, get, command };
}

test('sync: reset, пачки, удаление, обновление; диалоги, сообщения, поиск', async (t) => {
  const { phone, sse, get, srv, dataDir, cookie } = await setup(t);
  const dev = phone.pairId;
  const t0 = Date.now() - 3600000;

  // первая пачка полной выгрузки
  let res = await phone.call(SYNC, { ts: Date.now(), reset: true, messages: [
    msg(1, 10, t0, { body: 'Привет', read: false }),
    msg(2, 10, t0 + 1000, { type: 'out', body: 'Привет, как дела?' }),
    msg(3, 20, t0 + 2000, { name: 'Банк', body: 'Код 4821', tag: 'bank', code: '4821', note: 'известный отправитель: банк', read: false }),
    { mid: 'bad' }, // невалидное — пропускается
  ], deleted: [], done: false });
  assert.deepEqual(res.body, { ok: true, stored: 3 });
  let ev = await sse.next('sync');
  assert.equal(ev.device, dev);
  assert.deepEqual(ev.threads.sort(), [10, 20]);
  assert.equal(ev.reset, true);

  // вторая пачка: новое сообщение, спам-диалог, последняя пачка
  res = await phone.call(SYNC, { ts: Date.now(), messages: [
    msg(4, 30, t0 + 3000, { tag: 'spam', body: 'Вы выиграли' }),
    msg(5, 30, t0 + 4000, { tag: 'spam', body: 'Срочно' }),
  ], done: true });
  assert.deepEqual(res.body, { ok: true, stored: 2 });
  ev = await sse.next('sync');
  assert.deepEqual(ev.threads, [30]);

  // диалоги
  let r = await get('/api/v1/threads');
  assert.equal(r.status, 200);
  assert.deepEqual(r.body.threads.map((x) => x.thread), [30, 20, 10], 'сначала новые');
  const th20 = r.body.threads.find((x) => x.thread === 20);
  assert.equal(th20.device, dev);
  assert.equal(th20.name, 'Банк');
  assert.equal(th20.unread, 1);
  assert.equal(th20.tag, 'bank');
  assert.equal(th20.last.mid, '3');
  assert.equal(r.body.threads.find((x) => x.thread === 30).tag, 'spam', 'диалог из одного спама помечен');
  const th10 = r.body.threads.find((x) => x.thread === 10);
  assert.equal(th10.unread, 1);
  assert.equal(th10.last.body, 'Привет, как дела?');
  r = await get(`/api/v1/threads?device=${dev}`);
  assert.equal(r.body.threads.length, 3);
  r = await get('/api/v1/threads?device=nope');
  assert.equal(r.status, 404);

  // обновление существующего mid (прочитано) и удаление
  res = await phone.call(SYNC, { ts: Date.now(), messages: [msg(1, 10, t0, { body: 'Привет', read: true })], deleted: ['2'] });
  assert.deepEqual(res.body, { ok: true, stored: 1 });
  ev = await sse.next('sync');
  assert.deepEqual(ev.threads, [10]);
  r = await get(`/api/v1/threads/${dev}/10`);
  assert.deepEqual(r.body, { messages: [{ ...msg(1, 10, t0, { body: 'Привет', read: true }) }], more: false });
  r = await get('/api/v1/threads');
  assert.equal(r.body.threads.find((x) => x.thread === 10).unread, 0);

  // сообщения диалога: страницы
  const many = Array.from({ length: 30 }, (_, i) => msg(100 + i, 40, t0 + 10000 + i * 1000));
  await phone.call(SYNC, { ts: Date.now(), messages: many });
  await sse.next('sync');
  r = await get(`/api/v1/threads/${dev}/40?limit=10`);
  assert.equal(r.body.messages.length, 10);
  assert.equal(r.body.more, true);
  assert.equal(r.body.messages[0].mid, '129', 'сначала новые');
  r = await get(`/api/v1/threads/${dev}/40?limit=50&before=${r.body.messages[9].at}`);
  assert.equal(r.body.messages.length, 20);
  assert.equal(r.body.more, false);
  r = await get(`/api/v1/threads/${dev}/999`);
  assert.deepEqual(r.body, { messages: [], more: false });
  r = await get('/api/v1/threads/nope/10');
  assert.equal(r.status, 404);

  // поиск: по тексту, имени, номеру
  r = await get('/api/v1/search?q=' + encodeURIComponent('код'));
  assert.deepEqual(r.body.messages.map((m) => [m.mid, m.device]), [['3', dev]]);
  r = await get('/api/v1/search?q=' + encodeURIComponent('банк'));
  assert.equal(r.body.messages.length, 1);
  r = await get('/api/v1/search?q=' + encodeURIComponent('+70000000030'));
  assert.deepEqual(r.body.messages.map((m) => m.mid), ['5', '4']);
  r = await get('/api/v1/search?q=' + encodeURIComponent('сообщение'));
  assert.equal(r.body.messages.length, 30);
  r = await get('/api/v1/search?q=');
  assert.deepEqual(r.body, { messages: [] });

  // срок хранения ленты не трогает зеркало
  srv.app.store.setRetention(7);
  await phone.call(SYNC, { ts: Date.now(), messages: [msg(7, 50, 1500000000000, { body: 'очень старое' })] });
  srv.app.store.applyRetention();
  r = await get(`/api/v1/threads/${dev}/50`);
  assert.equal(r.body.messages.length, 1, 'зеркало не чистится по сроку хранения');

  // файл зеркала: права 600, переживает перезапуск
  const file = fs.readdirSync(dataDir).find((f) => f.startsWith('mirror-'));
  assert.equal(file, `mirror-${dev}.jsonl`);
  assert.equal(fs.statSync(path.join(dataDir, file)).mode & 0o777, 0o600);
  srv.server.close();
  const srv2 = await startServer({ port: 0, host: '127.0.0.1', dataDir, log: () => {} });
  t.after(() => srv2.server.close());
  const r2 = await fetch(`http://127.0.0.1:${srv2.port}/api/v1/threads/${dev}/10`, { headers: { cookie } });
  assert.deepEqual((await r2.json()).messages.map((m) => m.mid), ['1'], 'зеркало загружено с диска');
  const r3 = await fetch(`http://127.0.0.1:${srv2.port}/api/v1/threads`, { headers: { cookie } });
  assert.equal((await r3.json()).threads.length, 5);

  // reset заменяет всё
  const pc = phoneClient(`http://127.0.0.1:${srv2.port}`, phone.pairId, phone.k);
  const rr = await pc.call(SYNC, { ts: Date.now(), reset: true, messages: [msg(900, 77, Date.now())], done: true });
  assert.deepEqual(rr.body, { ok: true, stored: 1 });
  const r4 = await fetch(`http://127.0.0.1:${srv2.port}/api/v1/threads`, { headers: { cookie } });
  assert.deepEqual((await r4.json()).threads.map((x) => x.thread), [77]);
});

test('команды: очередь → выдача через wait → итог в следующем wait, события SSE', async (t) => {
  const { phone, sse, get, command, base, cookie } = await setup(t);
  const dev = phone.pairId;

  // защита от CSRF и права
  let r = await fetch(base + '/api/v1/commands', { method: 'POST', headers: { cookie }, body: JSON.stringify({ device: dev, type: 'resync' }) });
  assert.equal(r.status, 415, 'без JSON-типа нельзя');
  let c = await command({ device: dev, type: 'resync' }, { 'Sec-Fetch-Site': 'cross-site' });
  assert.equal(c.status, 403);
  r = await postTo(base, '/api/v1/commands', { device: dev, type: 'resync' });
  assert.equal(r.status, 401, 'без сессии нельзя');
  c = await command({ device: 'nope', type: 'resync' });
  assert.equal(c.status, 404, 'неизвестный телефон');
  c = await command({ device: dev, type: 'format' });
  assert.deepEqual(c, { status: 400, body: { error: 'type' } });
  c = await command({ device: dev, type: 'send', address: '+7000', text: 'x'.repeat(2001) });
  assert.equal(c.status, 400);
  c = await command({ device: dev, type: 'send', address: '1'.repeat(41), text: 'привет' });
  assert.equal(c.status, 400);
  c = await command({ device: dev, type: 'delete', mids: ['1'], thread: 3 });
  assert.equal(c.status, 400, 'delete: либо mids, либо thread');

  // команда в очереди
  c = await command({ device: dev, type: 'send', address: '+70000000001', text: 'Привет с ПК' });
  assert.equal(c.status, 200);
  assert.equal(c.body.state, 'queued');
  assert.equal(Buffer.from(c.body.id, 'base64url').length, 16);
  const id = c.body.id;
  assert.deepEqual(await sse.next('command'), { id, device: dev, type: 'send', state: 'queued' });

  // телефон забирает
  let w = await phone.call(WAIT, { ts: Date.now(), results: [] });
  assert.equal(w.body.commands.length, 1);
  const got = w.body.commands[0];
  assert.deepEqual(Object.keys(got).sort(), ['args', 'created', 'id', 'type']);
  assert.deepEqual(got.args, { address: '+70000000001', text: 'Привет с ПК' });
  assert.deepEqual(await sse.next('command'), { id, device: dev, type: 'send', state: 'delivered' });

  // итог в следующем wait (nowait — не ждать)
  w = await phone.call(WAIT, { ts: Date.now(), results: [{ id, ok: true, result: { mid: '555' } }], nowait: true });
  assert.deepEqual(w.body, { commands: [] });
  assert.deepEqual(await sse.next('command'), { id, device: dev, type: 'send', state: 'done', result: { mid: '555' } });

  // USSD/MMI с ПК не принимаются
  for (const bad of ['**21*+70000000009#', '*100#', '#31#+70000000002', '12', 'abc']) {
    const r = await command({ device: dev, type: 'call', number: bad });
    assert.equal(r.status, 400, bad);
  }

  // ошибка с текстом
  c = await command({ device: dev, type: 'call', number: '+7 (000) 000-00-02' });
  await sse.next('command');
  w = await phone.call(WAIT, { ts: Date.now() });
  const callId = w.body.commands[0].id;
  await sse.next('command');
  w = await phone.call(WAIT, { ts: Date.now(), results: [{ id: callId, ok: false, error: 'Звонки с ПК выключены на телефоне' }], nowait: true });
  assert.deepEqual(await sse.next('command'), { id: callId, device: dev, type: 'call', state: 'failed', error: 'Звонки с ПК выключены на телефоне' });

  r = await fetch(`${base}/api/v1/commands?device=${dev}`, { headers: { cookie } });
  const list = (await r.json()).commands;
  assert.deepEqual(list.map((x) => [x.type, x.state]), [['call', 'failed'], ['send', 'done']]);
  assert.deepEqual(list[1].result, { mid: '555' });
  r = await fetch(`${base}/api/v1/commands?device=nope`, { headers: { cookie } });
  assert.equal(r.status, 404);

  // долгий опрос: команда приходит, пока wait открыт; sync того же телефона в это время не блокируется
  const waitP = phone.call(WAIT, { ts: Date.now(), results: [] });
  await new Promise((ok) => setTimeout(ok, 100));
  const t1 = Date.now();
  const s = await phone.call(SYNC, { ts: Date.now(), messages: [msg(1, 1, Date.now())] });
  assert.equal(s.body.ok, true);
  assert.ok(Date.now() - t1 < 1000, 'sync не ждёт wait');
  c = await command({ device: dev, type: 'read', thread: 1 });
  w = await waitP;
  assert.deepEqual(w.body.commands.map((x) => [x.id, x.type, x.args.thread]), [[c.body.id, 'read', 1]]);

  // чужие итоги и повторные итоги игнорируются
  w = await phone.call(WAIT, { ts: Date.now(), results: [{ id: 'nope', ok: true }, { id, ok: false, error: 'x' }], nowait: true });
  r = await get(`/api/v1/commands?device=${dev}`);
  assert.equal(r.body.commands.find((x) => x.id === id).state, 'done');
});

test('команды: новый wait вытесняет старый', async (t) => {
  const { phone, command } = await setup(t);
  const dev = phone.pairId;
  const first = phone.call(WAIT, { ts: Date.now() });
  await new Promise((ok) => setTimeout(ok, 100));
  const second = phone.call(WAIT, { ts: Date.now() });
  const a = await first;
  assert.deepEqual(a.body, { commands: [] }, 'старый wait получил пустой список');
  await new Promise((ok) => setTimeout(ok, 50));
  const c = await command({ device: dev, type: 'resync' });
  const b = await second;
  assert.deepEqual(b.body.commands.map((x) => x.id), [c.body.id], 'команду получил новый wait');
});

test('команды: срок жизни и повторная выдача (часы подменены)', async (t) => {
  let offset = 0;
  const { phone, sse, command, srv, get } = await setup(t, { clock: () => Date.now() + offset });
  const dev = phone.pairId;

  const send = await command({ device: dev, type: 'send', address: '+7001', text: 'a' });
  await sse.next('command');
  const read = await command({ device: dev, type: 'read', thread: 5 });
  await sse.next('command');

  // 11 минут: send просрочен, read (7 дней) ещё ждёт
  offset = 11 * 60000;
  srv.app.tick();
  assert.deepEqual(await sse.next('command'), { id: send.body.id, device: dev, type: 'send', state: 'expired' });
  let w = await phone.call(WAIT, { ts: Date.now() });
  assert.deepEqual(w.body.commands.map((x) => x.id), [read.body.id], 'просроченную команду телефон не получает');
  assert.equal((await sse.next('command')).state, 'delivered');

  // выдана, итога нет 3 минуты → снова queued и выдаётся повторно
  offset += 3 * 60000;
  srv.app.tick();
  assert.deepEqual(await sse.next('command'), { id: read.body.id, device: dev, type: 'read', state: 'queued' });
  w = await phone.call(WAIT, { ts: Date.now() });
  assert.deepEqual(w.body.commands.map((x) => x.id), [read.body.id], 'повторная выдача');

  // через 1 минуту ещё рано
  offset += 60000;
  srv.app.tick();
  let r = await get(`/api/v1/commands?device=${dev}`);
  assert.equal(r.body.commands.find((x) => x.id === read.body.id).state, 'delivered');

  // 8 дней: read тоже просрочен
  offset += 8 * 24 * 3600000;
  srv.app.tick();
  r = await get(`/api/v1/commands?device=${dev}`);
  assert.equal(r.body.commands.find((x) => x.id === read.body.id).state, 'expired');
});

test('команды: лимит 30 в минуту на сессию', async (t) => {
  const { phone, command } = await setup(t);
  for (let i = 0; i < 30; i++) {
    const c = await command({ device: phone.pairId, type: 'resync' });
    assert.equal(c.status, 200);
  }
  const c = await command({ device: phone.pairId, type: 'resync' });
  assert.deepEqual(c, { status: 429, body: { error: 'rate' } });
});

test('удаление телефона стирает его зеркало и очередь; у второго телефона всё на месте', async (t) => {
  const { phone, cookie, command, get, base, dataDir } = await setup(t);
  // второй телефон, разрешённый первым
  const p2 = await startPhone(base, 'Телефон 2');
  await p2.call('/api/v1/pair/confirm', { ts: Date.now(), name: 'Телефон 2' });
  await phone.call('/api/v1/devices/approve', { ts: Date.now(), pairId: p2.pairId });
  const pc2 = await p2.call('/api/v1/pair/confirm', { ts: Date.now(), name: 'Телефон 2' });
  assert.equal(pc2.body.deviceId, p2.pairId);

  await phone.call(SYNC, { ts: Date.now(), reset: true, messages: [msg(1, 1, Date.now() - 1000)], done: true });
  await p2.call(SYNC, { ts: Date.now(), reset: true, messages: [msg(1, 1, Date.now(), { body: 'со второго' })], done: true });
  await command({ device: phone.pairId, type: 'resync' });
  await command({ device: p2.pairId, type: 'resync' });

  let r = await get('/api/v1/threads');
  assert.deepEqual(r.body.threads.map((x) => x.device), [p2.pairId, phone.pairId], 'диалоги со всех телефонов');
  r = await get('/api/v1/search?q=' + encodeURIComponent('со второго'));
  assert.deepEqual(r.body.messages.map((m) => m.device), [p2.pairId]);

  const waitP = p2.call(WAIT, { ts: Date.now(), nowait: false });
  // ждущий wait сразу получил resync; новый wait повиснет — удаление его завершит
  const first = await waitP;
  assert.equal(first.body.commands.length, 1);
  const hanging = p2.call(WAIT, { ts: Date.now() });
  await new Promise((ok) => setTimeout(ok, 100));

  const del = await fetch(`${base}/api/v1/devices/${p2.pairId}`, { method: 'DELETE', headers: { cookie } });
  assert.deepEqual(await del.json(), { ok: true });
  const h = await hanging;
  assert.deepEqual(h.body, { commands: [] }, 'ожидание удалённого телефона завершено');
  assert.ok(!fs.existsSync(path.join(dataDir, `mirror-${p2.pairId}.jsonl`)), 'зеркало удалено');
  assert.ok(!fs.existsSync(path.join(dataDir, `commands-${p2.pairId}.json`)), 'очередь удалена');
  assert.ok(fs.existsSync(path.join(dataDir, `mirror-${phone.pairId}.jsonl`)));
  r = await get('/api/v1/threads');
  assert.deepEqual(r.body.threads.map((x) => x.device), [phone.pairId]);
  r = await get(`/api/v1/threads/${p2.pairId}/1`);
  assert.equal(r.status, 404);
  const c = await command({ device: p2.pairId, type: 'resync' });
  assert.equal(c.status, 404, 'команда удалённому телефону — 404');
  r = await get(`/api/v1/commands?device=${phone.pairId}`);
  assert.equal(r.body.commands.length, 1);
});
