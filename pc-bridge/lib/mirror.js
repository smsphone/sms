// Копия переписки телефона (зеркало SMS). У каждого телефона своё зеркало: data/mirror-<deviceId>.jsonl.
// Файл — журнал строк {"m": Msg} (записать/заменить) и {"d": mid} (удалить). Пачки дописываются в конец,
// а при reset и когда журнал разрастается, файл переписывается целиком атомарно (tmp + rename).
// Оборванная последняя строка (сбой посреди записи) при загрузке пропускается.
import fs from 'node:fs';
import { normLogo } from './logos.js';

const TYPES = new Set(['in', 'out', 'outbox', 'failed', 'queued']);
const TAGS = new Set(['bank', 'code', 'spam', 'personal', 'service']);
export const SYNC_BATCH_MAX = 500;
export const SEARCH_MAX = 100;
/** Предел зеркала одного телефона: сообщений и байт (JSON). Сверх него новые сообщения не сохраняются. */
export const MIRROR_MAX_MSGS = 50000;
export const MIRROR_MAX_BYTES = 64 * 1024 * 1024;

const sizeOf = (m) => Buffer.byteLength(JSON.stringify(m));

function str(v, max) {
  if (typeof v !== 'string') return null;
  const s = v.replace(/[\u0000-\u0008\u000b-\u001f\u007f]/g, '');
  return s.length > max ? s.slice(0, max) : s;
}

/** Привести Msg телефона к нашей форме; невалидное → null. */
export function normalizeMsg(m) {
  if (!m || typeof m !== 'object' || Array.isArray(m)) return null;
  const mid = typeof m.mid === 'number' && Number.isFinite(m.mid) ? String(m.mid) : m.mid;
  if (typeof mid !== 'string' || mid.length < 1 || mid.length > 64) return null;
  if (typeof m.thread !== 'number' || !Number.isSafeInteger(m.thread)) return null;
  if (typeof m.at !== 'number' || !Number.isFinite(m.at) || m.at < 0) return null;
  if (!TYPES.has(m.type)) return null;
  return {
    mid,
    thread: m.thread,
    address: str(m.address, 64) ?? '',
    name: str(m.name, 128) || null,
    body: str(m.body, 20000) ?? '',
    at: Math.floor(m.at),
    type: m.type,
    read: m.read !== false,
    sim: typeof m.sim === 'number' && Number.isSafeInteger(m.sim) ? m.sim : null,
    tag: TAGS.has(m.tag) ? m.tag : null,
    code: str(m.code, 32) || null,
    note: str(m.note, 256) || null,
    logo: normLogo(m.logo),
  };
}

/** Сначала новые; при равном времени — больший mid (числовой, если получается). */
function newestFirst(a, b) {
  if (b.at !== a.at) return b.at - a.at;
  const na = Number(a.mid);
  const nb = Number(b.mid);
  if (Number.isFinite(na) && Number.isFinite(nb)) return nb - na;
  return a.mid < b.mid ? 1 : a.mid > b.mid ? -1 : 0;
}

export class Mirror {
  constructor(file, { maxMsgs = MIRROR_MAX_MSGS, maxBytes = MIRROR_MAX_BYTES } = {}) {
    this.file = file;
    this.maxMsgs = maxMsgs;
    this.maxBytes = maxBytes;
    this.bytes = 0; // сумма размеров сообщений в JSON
    this.msgs = new Map(); // mid → Msg
    this.threads = new Map(); // thread → Set(mid)
    this.summaries = new Map(); // thread → сводка (кэш)
    this.lines = 0;
  }

  load() {
    if (!fs.existsSync(this.file)) return this;
    fs.chmodSync(this.file, 0o600);
    let dirty = false;
    for (const line of fs.readFileSync(this.file, 'utf8').split('\n')) {
      if (!line.trim()) continue;
      let rec;
      try { rec = JSON.parse(line); } catch { dirty = true; continue; }
      if (rec && rec.m) {
        const m = normalizeMsg(rec.m);
        if (m) this.put(m); else dirty = true;
      } else if (rec && typeof rec.d === 'string') {
        this.del(rec.d);
      } else dirty = true;
      this.lines++;
    }
    if (dirty || this.needsCompaction()) this.rewrite();
    return this;
  }

  get size() { return this.msgs.size; }

  needsCompaction() {
    return this.lines > 2 * this.msgs.size + 1000;
  }

  rewrite() {
    const tmp = `${this.file}.${process.pid}.tmp`;
    const out = [];
    for (const m of this.msgs.values()) out.push(JSON.stringify({ m }) + '\n');
    fs.writeFileSync(tmp, out.join(''), { mode: 0o600 });
    fs.renameSync(tmp, this.file);
    this.lines = this.msgs.size;
  }

  destroy() {
    this.bytes = 0;
    this.msgs.clear();
    this.threads.clear();
    this.summaries.clear();
    fs.rmSync(this.file, { force: true });
  }

  /** Записать сообщение в память; возвращает затронутые диалоги. */
  put(m) {
    const touched = [m.thread];
    const old = this.msgs.get(m.mid);
    this.bytes += sizeOf(m) - (old ? sizeOf(old) : 0);
    if (old && old.thread !== m.thread) {
      this.threads.get(old.thread)?.delete(m.mid);
      if (this.threads.get(old.thread)?.size === 0) this.threads.delete(old.thread);
      touched.push(old.thread);
    }
    this.msgs.set(m.mid, m);
    if (!this.threads.has(m.thread)) this.threads.set(m.thread, new Set());
    this.threads.get(m.thread).add(m.mid);
    for (const t of touched) this.summaries.delete(t);
    return touched;
  }

  del(mid) {
    const old = this.msgs.get(mid);
    if (!old) return null;
    this.bytes -= sizeOf(old);
    this.msgs.delete(mid);
    const set = this.threads.get(old.thread);
    set?.delete(mid);
    if (set && set.size === 0) this.threads.delete(old.thread);
    this.summaries.delete(old.thread);
    return old.thread;
  }

  /**
   * Пачка с телефона. Возвращает {stored, threads: [изменённые диалоги], full}. full — часть сообщений не сохранена:
   * зеркало упёрлось в предел (MIRROR_MAX_MSGS сообщений или MIRROR_MAX_BYTES байт).
   */
  apply({ reset, messages, deleted }) {
    const changed = new Set();
    let full = false;
    if (reset) {
      for (const t of this.threads.keys()) changed.add(t);
      this.bytes = 0;
      this.msgs.clear();
      this.threads.clear();
      this.summaries.clear();
      this.rewrite(); // пустой файл, атомарно
    }
    const lines = [];
    let stored = 0;
    for (const raw of messages) {
      const m = normalizeMsg(raw);
      if (!m) continue;
      const old = this.msgs.get(m.mid);
      const grow = sizeOf(m) - (old ? sizeOf(old) : 0);
      if ((!old && this.msgs.size >= this.maxMsgs) || (grow > 0 && this.bytes + grow > this.maxBytes)) { full = true; continue; }
      for (const t of this.put(m)) changed.add(t);
      lines.push(JSON.stringify({ m }) + '\n');
      stored++;
    }
    for (const mid of deleted) {
      if (typeof mid !== 'string' && typeof mid !== 'number') continue;
      const t = this.del(String(mid));
      if (t === null) continue;
      changed.add(t);
      lines.push(JSON.stringify({ d: String(mid) }) + '\n');
    }
    if (lines.length) {
      fs.appendFileSync(this.file, lines.join(''), { mode: 0o600 });
      this.lines += lines.length;
    }
    if (this.needsCompaction()) this.rewrite();
    return { stored, threads: [...changed], full };
  }

  /** Сводка диалога: последнее сообщение, имя, число непрочитанных, метка. */
  summary(thread) {
    if (this.summaries.has(thread)) return this.summaries.get(thread);
    const mids = this.threads.get(thread);
    if (!mids || !mids.size) return null;
    let last = null;
    let named = null;
    let logo = null;
    let unread = 0;
    let allSpam = true;
    for (const mid of mids) {
      const m = this.msgs.get(mid);
      if (!last || newestFirst(m, last) < 0) last = m;
      if (m.name && (!named || newestFirst(m, named) < 0)) named = m;
      if (m.logo && (!logo || newestFirst(m, logo) < 0)) logo = m;
      if (m.type === 'in' && !m.read) unread++;
      if (m.tag !== 'spam') allSpam = false;
    }
    const s = {
      thread,
      address: last.address,
      name: named ? named.name : null,
      logo: logo ? logo.logo : null,
      last,
      unread,
      tag: allSpam ? 'spam' : (last.tag === 'spam' ? null : last.tag),
    };
    this.summaries.set(thread, s);
    return s;
  }

  listThreads() {
    const out = [];
    for (const t of this.threads.keys()) {
      const s = this.summary(t);
      if (s) out.push(s);
    }
    return out.sort((a, b) => newestFirst(a.last, b.last));
  }

  /** Сообщения диалога, сначала новые; before — строго раньше этого at. */
  threadMessages(thread, before, limit) {
    const mids = this.threads.get(thread);
    if (!mids) return { messages: [], more: false };
    let list = [...mids].map((mid) => this.msgs.get(mid));
    if (before !== null) list = list.filter((m) => m.at < before);
    list.sort(newestFirst);
    return { messages: list.slice(0, limit), more: list.length > limit };
  }

  /** Поиск по тексту, имени и номеру (без учёта регистра). */
  search(q, limit = SEARCH_MAX) {
    const found = [];
    for (const m of this.msgs.values()) {
      if (m.body.toLowerCase().includes(q) || (m.name && m.name.toLowerCase().includes(q)) || m.address.toLowerCase().includes(q)) {
        found.push(m);
      }
    }
    return found.sort(newestFirst).slice(0, limit);
  }
}

export { newestFirst };
