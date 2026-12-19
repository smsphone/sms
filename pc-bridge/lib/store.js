// Хранение на диске: data/state.json (телефоны, хэши сессий, настройки),
// data/events.jsonl (события, по одному JSON в строке), data/nonces.txt (недавние nonce против повторов).
// Всё держим в памяти; объём маленький. Папка — 700, файлы — 600.
import fs from 'node:fs';
import path from 'node:path';
import { StringDecoder } from 'node:string_decoder';
import { safeEqual } from './crypto.js';
import { normLogo } from './logos.js';

const DAY = 86400000;
export const SESSION_TTL = 30 * DAY;
export const NONCE_WINDOW = 20 * 60 * 1000;
const MAX_SESSIONS = 50;
const SEEN_PERSIST = 10 * 60 * 1000;
export const DEVICE_COLORS = 8;
/**
 * Предел ленты одного телефона (как у зеркала переписки): событий и байт (JSON). Сверх него удаляются самые старые
 * события этого телефона — сразу до 90 % предела, чтобы файл не переписывался на каждое новое событие.
 */
export const EVENTS_MAX_PER_DEVICE = 50000;
export const EVENTS_MAX_BYTES = 64 * 1024 * 1024;
const TRIM_TO = 0.9;
/** Строка events.jsonl длиннее этого — испорчена (событие телефона после нормализации намного короче): пропускаем. */
const LINE_MAX = 256 * 1024;
const READ_CHUNK = 1024 * 1024;

const KINDS = new Set(['sms', 'call', 'missed']);
/** В ленте ещё события самого сервера (смена владельца); телефон прислать такое не может. */
const STORED_KINDS = new Set([...KINDS, 'server']);
const TAGS = new Set(['bank', 'code', 'spam', 'personal', 'service']);

/** Размер события в events.jsonl: JSON и перевод строки. */
const sizeOf = (ev) => Buffer.byteLength(JSON.stringify(ev)) + 1;

/**
 * Прочитать из файла не больше max байт с конца (там самые новые строки) порциями и отдать строки в onLine.
 * Строку, начало которой осталось за пределом, и слишком длинные строки пропускаем. Возвращает true, если что-то пропущено.
 */
function readTailLines(file, max, onLine) {
  const fd = fs.openSync(file, 'r');
  try {
    const size = fs.fstatSync(fd).size;
    let pos = Math.max(0, size - max);
    let skip = false; // пропускаем до ближайшего перевода строки
    if (pos > 0) {
      const b = Buffer.alloc(1);
      fs.readSync(fd, b, 0, 1, pos - 1);
      skip = b[0] !== 0x0a; // предел пришёлся на середину строки
    }
    let cut = pos > 0;
    const dec = new StringDecoder('utf8');
    const buf = Buffer.alloc(READ_CHUNK);
    let rest = '';
    for (;;) {
      const n = fs.readSync(fd, buf, 0, buf.length, pos);
      if (n <= 0) break;
      pos += n;
      const parts = (rest + dec.write(buf.subarray(0, n))).split('\n');
      rest = parts.pop();
      for (const line of parts) {
        if (skip) { skip = false; continue; }
        if (line.length > LINE_MAX) { cut = true; continue; }
        onLine(line);
      }
      if (rest.length > LINE_MAX) { rest = ''; skip = true; cut = true; }
    }
    rest += dec.end();
    if (rest && !skip) onLine(rest);
    return cut;
  } finally {
    fs.closeSync(fd);
  }
}

function str(v, max) {
  if (typeof v !== 'string') return null;
  // Убираем управляющие символы, кроме перевода строки и табуляции.
  const s = v.replace(/[\u0000-\u0008\u000b-\u001f\u007f]/g, '');
  return s.length > max ? s.slice(0, max) : s;
}

/** Событие из events.jsonl: как от телефона, плюс id и имя телефона-отправителя. */
export function normalizeStored(e) {
  const ev = normalizeEvent(e, STORED_KINDS);
  if (!ev) return null;
  ev.device = typeof e.device === 'string' ? e.device.slice(0, 64) : null;
  ev.deviceName = typeof e.deviceName === 'string' ? e.deviceName.slice(0, 64) : null;
  return ev;
}

/** Привести событие телефона к нашей форме; невалидное → null. */
export function normalizeEvent(e, kinds = KINDS) {
  if (!e || typeof e !== 'object' || Array.isArray(e)) return null;
  if (typeof e.id !== 'string' || e.id.length < 1 || e.id.length > 128) return null;
  if (!kinds.has(e.kind)) return null;
  if (typeof e.at !== 'number' || !Number.isFinite(e.at) || e.at <= 0) return null;
  return {
    id: e.id,
    kind: e.kind,
    at: Math.floor(e.at),
    from: str(e.from, 64) ?? '',
    name: str(e.name, 128) || null,
    text: str(e.text, 20000),
    tag: TAGS.has(e.tag) ? e.tag : null,
    code: str(e.code, 32) || null,
    note: str(e.note, 256) || null,
    logo: normLogo(e.logo),
  };
}

/** Ключ повтора: телефон и id события (события сервера — без телефона). */
export const eventKey = (ev) => `${ev.device || ''}\n${ev.id}`;

function emptyState() {
  return { version: 2, devices: [], colorSeq: 0, sessions: {}, settings: { retentionDays: 30 } };
}

export class Store {
  /**
   * maxEvents, maxEventBytes — предел ленты одного телефона; maxFileBytes — сколько читать с конца events.jsonl при загрузке
   * (по умолчанию — предел байт на каждый подключённый телефон и ещё один на события сервера и удалённых телефонов).
   */
  constructor(dataDir, { maxEvents = EVENTS_MAX_PER_DEVICE, maxEventBytes = EVENTS_MAX_BYTES, maxFileBytes = null } = {}) {
    this.maxEvents = maxEvents;
    this.maxEventBytes = maxEventBytes;
    this.maxFileBytes = maxFileBytes;
    this.dir = path.resolve(dataDir);
    this.statePath = path.join(this.dir, 'state.json');
    this.eventsPath = path.join(this.dir, 'events.jsonl');
    this.noncesPath = path.join(this.dir, 'nonces.txt');
    this.state = emptyState();
    this.events = []; // по возрастанию at
    this.byId = new Map(); // eventKey(ev) → ev: повтор — тот же id от того же телефона
    this.nonces = new Map(); // hex → время
    this.usage = new Map(); // телефон ('' — сервер) → {n, bytes}: сколько событий и байт у него в ленте
    this.sizes = new WeakMap(); // событие → размер в events.jsonl (чтобы не считать заново)
    this.onTrim = null; // (device, n) — удалены старые события телефона сверх предела
  }

  load() {
    fs.mkdirSync(this.dir, { recursive: true, mode: 0o700 });
    fs.chmodSync(this.dir, 0o700);
    for (const p of [this.statePath, this.eventsPath, this.noncesPath]) {
      if (fs.existsSync(p)) fs.chmodSync(p, 0o600);
    }

    let migrated = null;
    if (fs.existsSync(this.statePath)) {
      const raw = JSON.parse(fs.readFileSync(this.statePath, 'utf8'));
      this.state = { ...emptyState(), ...raw };
      this.state.sessions ||= {};
      this.state.settings = { ...emptyState().settings, ...(raw.settings || {}) };
      if (!Array.isArray(this.state.devices)) this.state.devices = [];
      // Переход со старого формата: один телефон в поле phone (или device).
      const old = raw.phone || raw.device;
      if (old && old.id && old.key && !this.state.devices.length) {
        migrated = { id: old.id, key: old.key, name: old.name || 'Телефон', pairedAt: old.pairedAt || Date.now(), lastSeen: old.lastSeen || old.pairedAt || null, color: 0 };
        this.state.devices = [migrated];
        this.state.colorSeq = 1;
      }
      // Сессии без телефона, подтвердившего вход (by), — от старых версий. Со старым форматом телефон был один — значит,
      // вход подтвердил он; иначе такую сессию не к чему привязать: её права неизвестны, браузер войдёт заново.
      let dropped = false;
      for (const [h, s] of Object.entries(this.state.sessions)) {
        if (s && s.by) continue;
        if (migrated && s) s.by = migrated.id; else { delete this.state.sessions[h]; dropped = true; }
      }
      if (dropped) this.saveState();
      if ('phone' in this.state || 'device' in this.state) {
        delete this.state.phone;
        delete this.state.device;
        this.state.version = 2;
        this.saveState();
      }
    }

    let dirty = false;
    if (fs.existsSync(this.eventsPath)) {
      // Весь файл в память не читаем: только хвост в пределах ленты (огромный или чужой файл не съест память сервера).
      const max = this.maxFileBytes ?? (this.state.devices.length + 1) * this.maxEventBytes;
      const cut = readTailLines(this.eventsPath, max, (line) => {
        if (!line.trim()) return;
        let ev = null;
        try { ev = normalizeStored(JSON.parse(line)); } catch { /* битая строка */ }
        if (ev && migrated && !ev.device) { ev.device = migrated.id; ev.deviceName = migrated.name; dirty = true; }
        if (!ev || this.byId.has(eventKey(ev))) { dirty = true; return; }
        this.byId.set(eventKey(ev), ev);
        this.events.push(ev);
        this.account(ev, 1);
      });
      if (cut) dirty = true;
      this.events.sort((a, b) => a.at - b.at);
      if (this.trim([...this.usage.keys()]).size) dirty = true;
    }
    if (dirty) this.rewriteEvents();

    if (fs.existsSync(this.noncesPath)) {
      const cutoff = Date.now() - NONCE_WINDOW;
      for (const line of fs.readFileSync(this.noncesPath, 'utf8').split('\n')) {
        const [t, hex] = line.split(' ');
        if (hex && Number(t) > cutoff) this.nonces.set(hex, Number(t));
      }
      this.rewriteNonces();
    }
    this.pruneSessions();
  }

  // ---------- файлы ----------

  writeAtomic(file, data) {
    const tmp = `${file}.${process.pid}.tmp`;
    fs.writeFileSync(tmp, data, { mode: 0o600 });
    fs.renameSync(tmp, file);
  }

  saveState() {
    this.writeAtomic(this.statePath, JSON.stringify(this.state, null, 2) + '\n');
  }

  rewriteEvents() {
    this.writeAtomic(this.eventsPath, this.events.map((e) => JSON.stringify(e) + '\n').join(''));
  }

  rewriteNonces() {
    this.writeAtomic(this.noncesPath, [...this.nonces].map(([hex, t]) => `${t} ${hex}\n`).join(''));
  }

  // ---------- телефоны ----------

  get devices() { return this.state.devices; }

  /** Найти телефон по id; сравниваем со всеми за постоянное время. */
  findDevice(id) {
    let found = null;
    for (const d of this.state.devices) if (safeEqual(id, d.id)) found = d;
    return found;
  }

  /** Добавить телефон; цвет — следующий по кругу (0..7). */
  addDevice({ id, key, name }) {
    const now = Date.now();
    const dev = { id, key, name, pairedAt: now, lastSeen: now, color: (this.state.colorSeq || 0) % DEVICE_COLORS };
    this.state.colorSeq = (this.state.colorSeq || 0) + 1;
    this.state.devices.push(dev);
    this.saveState();
    return dev;
  }

  removeDevice(id) {
    const before = this.state.devices.length;
    this.state.devices = this.state.devices.filter((d) => d.id !== id);
    if (this.state.devices.length === before) return false;
    this.saveState();
    return true;
  }

  /** Сделать телефон владельцем: он становится первым в списке (порядок остальных не меняется). */
  setOwner(id) {
    const d = this.state.devices.find((x) => x.id === id);
    if (!d) return false;
    this.state.devices = [d, ...this.state.devices.filter((x) => x !== d)];
    this.saveState();
    return true;
  }

  renameDevice(id, name) {
    const d = this.state.devices.find((x) => x.id === id);
    if (!d) return false;
    d.name = name;
    this.saveState();
    return true;
  }

  /** Отметить связь с телефоном. На диск — не чаще раза в 10 минут. */
  touchDevice(dev) {
    const now = Date.now();
    const persist = now - (dev.lastSeen || 0) > SEEN_PERSIST;
    dev.lastSeen = now;
    if (persist) this.saveState();
  }

  /** Последний телефон удалён: сервер снова свободен, все сессии браузеров отозваны. События остаются. */
  unclaim() {
    this.state.devices = [];
    this.state.sessions = {};
    this.nonces.clear();
    this.saveState();
    this.rewriteNonces();
  }

  // ---------- сессии ----------

  /** Новая сессия браузера: храним только хэш токена, краткое описание браузера, адрес и телефон, который её подтвердил. */
  addSession(hash, info = {}) {
    const now = Date.now();
    this.state.sessions[hash] = { created: now, lastSeen: now, ua: info.ua || '', ip: info.ip || '', by: info.by || null };
    const list = Object.entries(this.state.sessions).sort((a, b) => b[1].created - a[1].created);
    if (list.length > MAX_SESSIONS) this.state.sessions = Object.fromEntries(list.slice(0, MAX_SESSIONS));
    this.saveState();
  }

  hasSession(hash) {
    const s = Object.hasOwn(this.state.sessions, hash) ? this.state.sessions[hash] : null;
    return !!s && Date.now() - s.created < SESSION_TTL;
  }

  /** Сведения о действующей сессии или null. */
  session(hash) {
    return this.hasSession(hash) ? this.state.sessions[hash] : null;
  }

  /** Отметить активность сессии. На диск пишем не чаще раза в 10 минут на сессию. */
  touchSession(hash, ip) {
    const s = this.state.sessions[hash];
    if (!s) return;
    const now = Date.now();
    const persist = now - (s.lastSeen || 0) > SEEN_PERSIST || (ip && ip !== s.ip);
    s.lastSeen = now;
    if (ip) s.ip = ip;
    if (persist) this.saveState();
  }

  /** [[hash, {created, lastSeen, ua, ip}], ...], сначала недавние. */
  listSessions() {
    return Object.entries(this.state.sessions)
      .filter(([h]) => this.hasSession(h))
      .sort((a, b) => (b[1].lastSeen || b[1].created) - (a[1].lastSeen || a[1].created));
  }

  removeSession(hash) {
    this.removeSessions([hash]);
  }

  /** Удалить несколько сессий; возвращает число удалённых. */
  removeSessions(hashes) {
    let n = 0;
    for (const h of hashes) {
      if (Object.hasOwn(this.state.sessions, h)) { delete this.state.sessions[h]; n++; }
    }
    if (n) this.saveState();
    return n;
  }

  pruneSessions() {
    const now = Date.now();
    let changed = false;
    for (const [h, s] of Object.entries(this.state.sessions)) {
      if (!s || now - s.created >= SESSION_TTL) { delete this.state.sessions[h]; changed = true; }
    }
    if (changed) this.saveState();
  }

  // ---------- nonce (защита от повтора) ----------

  /** true — nonce новый и запомнен; false — уже был за последние 20 минут. */
  rememberNonce(hex) {
    const now = Date.now();
    const seen = this.nonces.get(hex);
    if (seen !== undefined && now - seen < NONCE_WINDOW) return false;
    this.nonces.set(hex, now);
    fs.appendFileSync(this.noncesPath, `${now} ${hex}\n`, { mode: 0o600 });
    return true;
  }

  pruneNonces() {
    const cutoff = Date.now() - NONCE_WINDOW;
    for (const [hex, t] of this.nonces) if (t <= cutoff) this.nonces.delete(hex);
    this.rewriteNonces();
  }

  // ---------- настройки ----------

  get settings() { return this.state.settings; }

  setRetention(days) {
    this.state.settings.retentionDays = days;
    this.saveState();
    this.applyRetention();
  }

  // ---------- события ----------

  /** Учесть событие в счётчиках его телефона: sign = 1 — добавлено, -1 — удалено. */
  account(ev, sign) {
    const key = ev.device || '';
    let size = this.sizes.get(ev);
    if (size === undefined) { size = sizeOf(ev); this.sizes.set(ev, size); }
    const u = this.usage.get(key) || { n: 0, bytes: 0 };
    u.n += sign;
    u.bytes += sign * size;
    if (u.n > 0) this.usage.set(key, u); else this.usage.delete(key);
  }

  /** Сколько событий и байт у телефона в ленте (null — события сервера). */
  usageOf(device) {
    const u = this.usage.get(device || '');
    return u ? { n: u.n, bytes: u.bytes } : { n: 0, bytes: 0 };
  }

  /**
   * Телефоны из keys, вышедшие за предел, теряют самые старые события — до 90 % предела. Возвращает Set удалённых
   * (файл не переписывает: это делает вызывающий).
   */
  trim(keys) {
    const need = new Map(); // телефон → {n, bytes}: сколько ещё удалить
    for (const key of keys) {
      const u = this.usage.get(key);
      if (!u || (u.n <= this.maxEvents && u.bytes <= this.maxEventBytes)) continue;
      need.set(key, {
        n: u.n > this.maxEvents ? u.n - Math.floor(this.maxEvents * TRIM_TO) : 0,
        bytes: u.bytes > this.maxEventBytes ? u.bytes - Math.floor(this.maxEventBytes * TRIM_TO) : 0,
      });
    }
    const gone = new Set();
    if (!need.size) return gone;
    for (const ev of this.events) { // по возрастанию at: сначала самые старые
      const key = ev.device || '';
      const x = need.get(key);
      if (!x) continue;
      gone.add(ev);
      x.n--;
      x.bytes -= this.sizes.get(ev);
      if (x.n <= 0 && x.bytes <= 0) {
        need.delete(key);
        if (!need.size) break;
      }
    }
    this.events = this.events.filter((e) => !gone.has(e));
    const per = new Map();
    for (const e of gone) {
      this.byId.delete(eventKey(e));
      this.account(e, -1);
      per.set(e.device || '', (per.get(e.device || '') || 0) + 1);
    }
    if (this.onTrim) for (const [device, n] of per) this.onTrim(device || null, n);
    return gone;
  }

  /** Добавить нормализованные события; возвращает только новые (повтор — тот же id от того же телефона — пропускается). */
  addEvents(list) {
    const added = [];
    for (const ev of list) {
      const key = eventKey(ev);
      if (this.byId.has(key)) continue;
      this.byId.set(key, ev);
      added.push(ev);
    }
    if (!added.length) return added;
    for (const ev of added) {
      // Вставка с сохранением порядка по at (обычно в конец).
      let i = this.events.length;
      while (i > 0 && this.events[i - 1].at > ev.at) i--;
      this.events.splice(i, 0, ev);
      this.account(ev, 1);
    }
    // Телефон вышел за предел — его самые старые события удаляются, и файл переписывается целиком.
    const gone = this.trim(new Set(added.map((e) => e.device || '')));
    if (gone.size) this.rewriteEvents();
    else fs.appendFileSync(this.eventsPath, added.map((e) => JSON.stringify(e) + '\n').join(''), { mode: 0o600 });
    return gone.size ? added.filter((e) => !gone.has(e)) : added;
  }

  /** Сначала новые; before — строго раньше этого at; allow(ev) — какие события видны (по умолчанию все). */
  listEvents(before, limit, allow = () => true) {
    const out = [];
    for (let i = this.events.length - 1; i >= 0 && out.length < limit; i--) {
      const ev = this.events[i];
      if (before !== null && ev.at >= before) continue;
      if (!allow(ev)) continue;
      out.push(ev);
    }
    return out;
  }

  /** Удалить события с этим id, для которых allow(ev) (у разных телефонов id может совпасть). Возвращает число удалённых. */
  deleteEvent(id, allow = () => true) {
    const gone = this.events.filter((e) => e.id === id && allow(e));
    if (!gone.length) return 0;
    for (const e of gone) { this.byId.delete(eventKey(e)); this.account(e, -1); }
    this.events = this.events.filter((e) => !gone.includes(e));
    this.rewriteEvents();
    return gone.length;
  }

  deleteAll() {
    const n = this.events.length;
    this.events = [];
    this.byId.clear();
    this.usage.clear();
    this.rewriteEvents();
    return n;
  }

  /** Удалить события старше retentionDays (0 — хранить всегда). Возвращает число удалённых. */
  applyRetention(now = Date.now()) {
    const days = this.state.settings.retentionDays;
    if (!days) return 0;
    const cutoff = now - days * DAY;
    const keep = this.events.filter((e) => e.at >= cutoff);
    const removed = this.events.length - keep.length;
    if (removed) {
      for (const e of this.events) if (e.at < cutoff) { this.byId.delete(eventKey(e)); this.account(e, -1); }
      this.events = keep;
      this.rewriteEvents();
    }
    return removed;
  }
}
