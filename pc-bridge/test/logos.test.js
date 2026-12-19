// Логотипы: поле logo в событиях и сообщениях и раздача /logos/<папка>/<файл>.png.
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { tempServer, pairPhone, browserLogin } from './helpers.js';
import { normLogo } from '../lib/logos.js';

const PNG = Buffer.from('89504e470d0a1a0a0000000d4948445200000001000000010806000000', 'hex');

function publicWithLogos(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pc-bridge-public-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  fs.writeFileSync(path.join(dir, 'index.html'), '<!doctype html><title>t</title>');
  fs.mkdirSync(path.join(dir, 'logos', 'logos'), { recursive: true });
  fs.mkdirSync(path.join(dir, 'logos', 'orglogos'), { recursive: true });
  fs.writeFileSync(path.join(dir, 'logos', 'logos', 'test_bank.png'), PNG);
  fs.writeFileSync(path.join(dir, 'logos', 'orglogos', 'gov.example.png'), PNG);
  fs.writeFileSync(path.join(dir, 'secret.png'), PNG);
  return dir;
}

test('normLogo: только logos/… и orglogos/… по образцу', () => {
  for (const ok of ['logos/sberbank_ru.png', 'orglogos/gosuslugi_ru.png', 'logos/a-b.c_9.png']) assert.equal(normLogo(ok), ok);
  for (const bad of ['logos/Sber.png', 'logos/../x.png', '/logos/x.png', 'other/x.png', 'logos/x.jpg', 'logos/x.png ', 'logos/sub/x.png', 'https://e.com/logos/x.png', '', null, 5, { a: 1 }]) {
    assert.equal(normLogo(bad), null, String(bad));
  }
});

test('раздача логотипов: строгий путь, долгий кэш, без файлов — 404', async (t) => {
  const { base } = await tempServer(t, { publicDir: publicWithLogos(t) });
  let r = await fetch(base + '/logos/logos/test_bank.png');
  assert.equal(r.status, 200);
  assert.equal(r.headers.get('content-type'), 'image/png');
  assert.equal(r.headers.get('cache-control'), 'public, max-age=604800');
  assert.equal(r.headers.get('x-content-type-options'), 'nosniff');
  assert.ok(r.headers.get('content-security-policy'));
  assert.deepEqual(Buffer.from(await r.arrayBuffer()), PNG);
  r = await fetch(base + '/logos/orglogos/gov.example.png', { method: 'HEAD' });
  assert.equal(r.status, 200);
  for (const bad of ['/logos/logos/missing.png', '/logos/other/x.png', '/logos/logos/Test_bank.png', '/logos/logos/%2e%2e%2fsecret.png',
    '/logos/logos/..%2Fsecret.png', '/logos/secret.png', '/logos/logos/test_bank.png/x', '/logos/logos/test_bank.svg']) {
    r = await fetch(base + bad);
    assert.equal(r.status, 404, bad);
    assert.notEqual(r.headers.get('content-type'), 'image/png', bad);
    await r.arrayBuffer();
  }
  r = await fetch(base + '/logos/logos/test_bank.png', { method: 'POST' });
  assert.equal(r.status, 404);
});

test('поле logo в событиях и в зеркале: чужое значение → null', async (t) => {
  const { base, setup } = await tempServer(t, { publicDir: publicWithLogos(t) });
  const phone = await pairPhone(base, 'Телефон 1', setup());
  const { cookie } = await browserLogin(base, phone.call);
  const get = async (p) => (await fetch(base + '/api/v1/' + p, { headers: { cookie } })).json();

  let r = await phone.call('/api/v1/events', { ts: Date.now(), events: [
    { id: 'a', kind: 'sms', at: Date.now(), from: '900', name: 'Банк', text: 'x', logo: 'logos/test_bank.png' },
    { id: 'b', kind: 'sms', at: Date.now(), from: '901', name: null, text: 'y', logo: 'https://evil.example/x.png' },
    { id: 'c', kind: 'missed', at: Date.now(), from: '+70000000000', name: null, text: null },
  ] });
  assert.deepEqual(r.body, { ok: true, accepted: 3 });
  const evs = Object.fromEntries((await get('events')).events.map((e) => [e.id, e.logo]));
  assert.deepEqual(evs, { a: 'logos/test_bank.png', b: null, c: null });

  const msg = (mid, thread, logo) => ({ mid, thread, address: '900', name: 'Банк', body: 'код 1234', at: Date.now() + Number(mid), type: 'in', read: true, sim: null, tag: 'bank', code: null, note: null, logo });
  r = await phone.call('/api/v1/sync/messages', { ts: Date.now(), reset: true, messages: [msg('1', 5, 'orglogos/gov.example.png'), msg('2', 5, '../../etc/passwd'), msg('3', 6, undefined)], deleted: [], done: true });
  assert.deepEqual(r.body, { ok: true, stored: 3 });
  const threads = Object.fromEntries((await get('threads')).threads.map((x) => [x.thread, x.logo]));
  assert.deepEqual(threads, { 5: 'orglogos/gov.example.png', 6: null });
  const msgs = Object.fromEntries((await get(`threads/${phone.pairId}/5`)).messages.map((m) => [m.mid, m.logo]));
  assert.deepEqual(msgs, { 1: 'orglogos/gov.example.png', 2: null });
});
