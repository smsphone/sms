// Хранение на диске: data/state.json (телефоны, хэши сессий, настройки),
// data/events.jsonl (события, по одному JSON в строке), data/nonces.txt (недавние nonce против повторов).
// Всё держим в памяти; объём маленький. Папка — 700, файлы — 600.
import fs from 'node:fs';
import path from 'node:path';
import { safeEqual } from './crypto.js';
import { normLogo } from './logos.js';

const DAY = 86400000;
export const SESSION_TTL = 30 * DAY;
export const NONCE_WINDOW = 20 * 60 * 1000;
const MAX_SESSIONS = 50;
const SEEN_PERSIST = 10 * 60 * 1000;
export const DEVICE_COLORS = 8;

const KINDS = new Set(['sms', 'call', 'missed']);
/** В ленте ещё события самого сервера (смена владельца); телефон прислать такое не может. */
const STORED_KINDS = new Set([...KINDS, 'server']);
const TAGS = new Set(['bank', 'code', 'spam', 'personal', 'service']);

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
  constructor(dataDir) {
    this.dir = path.resolve(dataDir);
    this.statePath = path.join(this.dir, 'state.json');
    this.eventsPath = path.join(this.dir, 'events.jsonl');
    this.noncesPath = path.join(this.dir, 'nonces.txt');
    this.state = emptyState();
    this.events = []; // по возрастанию at
    this.byId = new Map(); // eventKey(ev) → ev: повтор — тот же id от того же телефона
    this.nonces = new Map(); // hex → время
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
      for (const line of fs.readFileSync(this.eventsPath, 'utf8').split('\n')) {
        if (!line.trim()) continue;
        let ev = null;
        try { ev = normalizeStored(JSON.parse(line)); } catch { /* битая строка */ }
        if (ev && migrated && !ev.device) { ev.device = migrated.id; ev.deviceName = migrated.name; dirty = true; }
        if (!ev || this.byId.has(eventKey(ev))) { dirty = true; continue; }
        this.byId.set(eventKey(ev), ev);
        this.events.push(ev);
      }
      this.events.sort((a, b) => a.at - b.at);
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
    fs.appendFileSync(this.eventsPath, added.map((e) => JSON.stringify(e) + '\n').join(''), { mode: 0o600 });
    for (const ev of added) {
      // Вставка с сохранением порядка по at (обычно в конец).
      let i = this.events.length;
      while (i > 0 && this.events[i - 1].at > ev.at) i--;
      this.events.splice(i, 0, ev);
    }
    return added;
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
    for (const e of gone) this.byId.delete(eventKey(e));
    this.events = this.events.filter((e) => !gone.includes(e));
    this.rewriteEvents();
    return gone.length;
  }

  deleteAll() {
    const n = this.events.length;
    this.events = [];
    this.byId.clear();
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
      for (const e of this.events) if (e.at < cutoff) this.byId.delete(eventKey(e));
      this.events = keep;
      this.rewriteEvents();
    }
    return removed;
  }
}
