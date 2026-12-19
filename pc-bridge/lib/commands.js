// Очередь команд с ПК для одного телефона: data/commands-<deviceId>.json (переписывается атомарно).
// Состояния: queued → delivered → done | failed | expired.
import fs from 'node:fs';

const MIN = 60000;
const DAY = 24 * 60 * MIN;
export const COMMAND_TTL = { send: 10 * MIN, call: 10 * MIN };
export const DEFAULT_TTL = 7 * DAY;
export const REDELIVER_MS = 2 * MIN;
const KEEP_FINAL = 100; // сколько завершённых команд помнить
/** Незавершённых команд (queued и delivered) на телефон не больше этого: дальше — 429. */
export const MAX_OPEN = 200;
const FINAL = new Set(['done', 'failed', 'expired']);

const SEND_TEXT_MAX = 2000;
const ADDRESS_MAX = 40;

const isStr = (v, max) => typeof v === 'string' && v.trim().length > 0 && v.length <= max;

/** Проверить команду из браузера. Возвращает {args} или {error}. */
export function validateCommand(body) {
  switch (body.type) {
    case 'send': {
      if (!isStr(body.address, ADDRESS_MAX) || !isStr(body.text, SEND_TEXT_MAX)) return { error: 'args' };
      const args = { address: body.address.trim(), text: body.text };
      if (body.sim !== undefined && body.sim !== null) {
        if (!Number.isInteger(body.sim) || body.sim < 0 || body.sim > 9) return { error: 'args' };
        args.sim = body.sim;
      }
      return { args };
    }
    case 'read':
      return Number.isSafeInteger(body.thread) ? { args: { thread: body.thread } } : { error: 'args' };
    case 'delete': {
      const hasMids = Array.isArray(body.mids);
      const hasThread = body.thread !== undefined && body.thread !== null;
      if (hasMids === hasThread) return { error: 'args' };
      if (hasThread) return Number.isSafeInteger(body.thread) ? { args: { thread: body.thread } } : { error: 'args' };
      if (!body.mids.length || body.mids.length > 500 || !body.mids.every((m) => isStr(m, 64))) return { error: 'args' };
      return { args: { mids: body.mids } };
    }
    case 'call': {
      // Только номер: без * и # (иначе с ПК можно набрать USSD/MMI, например переадресацию **21*…#).
      if (!isStr(body.number, ADDRESS_MAX)) return { error: 'args' };
      const number = body.number.replace(/[\s()-]/g, '');
      return /^\+?\d{3,15}$/.test(number) ? { args: { number } } : { error: 'args' };
    }
    case 'resync':
      return { args: {} };
    default:
      return { error: 'type' };
  }
}

/** Как команду видит браузер. */
export function commandView(c) {
  const v = { id: c.id, device: c.device, type: c.type, args: c.args, state: c.state, created: c.created, updated: c.updated };
  if (c.error) v.error = c.error;
  if (c.result) v.result = c.result;
  return v;
}

/** Как команду видит телефон. */
export const phoneView = (c) => ({ id: c.id, type: c.type, args: c.args, created: c.created });

export class CommandQueue {
  constructor(file, device, clock) {
    this.file = file;
    this.device = device;
    this.clock = clock;
    this.cmds = new Map(); // id → команда (в порядке создания)
  }

  load() {
    if (!fs.existsSync(this.file)) return this;
    fs.chmodSync(this.file, 0o600);
    try {
      for (const c of JSON.parse(fs.readFileSync(this.file, 'utf8'))) if (c && c.id) this.cmds.set(c.id, c);
    } catch { /* повреждённый файл: начинаем с пустой очереди */ }
    return this;
  }

  save() {
    const tmp = `${this.file}.${process.pid}.tmp`;
    fs.writeFileSync(tmp, JSON.stringify([...this.cmds.values()]), { mode: 0o600 });
    fs.renameSync(tmp, this.file);
  }

  destroy() {
    this.cmds.clear();
    fs.rmSync(this.file, { force: true });
  }

  /** Оставляем все незавершённые и последние KEEP_FINAL завершённых. */
  trim() {
    const final = [...this.cmds.values()].filter((c) => FINAL.has(c.state));
    for (const c of final.slice(0, Math.max(0, final.length - KEEP_FINAL))) this.cmds.delete(c.id);
  }

  add(id, type, args) {
    const now = this.clock();
    const c = { id, device: this.device, type, args, created: now, updated: now, expires: now + (COMMAND_TTL[type] || DEFAULT_TTL), state: 'queued', deliveredAt: null };
    this.cmds.set(id, c);
    this.trim();
    this.save();
    return c;
  }

  /** Последние n команд, сначала новые. */
  list(n = 50) {
    return [...this.cmds.values()].slice(-n).reverse();
  }

  /** Сколько команд ещё не завершено (ждут телефон или выданы ему). */
  openCount() {
    let n = 0;
    for (const c of this.cmds.values()) if (c.state === 'queued' || c.state === 'delivered') n++;
    return n;
  }

  queued() {
    return [...this.cmds.values()].filter((c) => c.state === 'queued');
  }

  /** Выдать телефону все команды в очереди. */
  deliver() {
    const now = this.clock();
    const out = this.queued();
    for (const c of out) { c.state = 'delivered'; c.deliveredAt = now; c.updated = now; }
    if (out.length) this.save();
    return out;
  }

  /** Итог от телефона. Возвращает изменённую команду или null. */
  applyResult(r) {
    if (!r || typeof r.id !== 'string') return null;
    const c = this.cmds.get(r.id);
    if (!c || c.state === 'done' || c.state === 'failed') return null;
    c.updated = this.clock();
    if (r.ok === true) {
      c.state = 'done';
      if (r.result && typeof r.result === 'object' && !Array.isArray(r.result) && JSON.stringify(r.result).length <= 4096) c.result = r.result;
    } else {
      c.state = 'failed';
      c.error = typeof r.error === 'string' && r.error ? r.error.slice(0, 500) : 'ошибка';
    }
    this.trim();
    this.save();
    return c;
  }

  /** Сроки: просроченные → expired, выданные без итога дольше 2 минут → снова queued. */
  tick() {
    const now = this.clock();
    const changed = [];
    for (const c of this.cmds.values()) {
      if ((c.state === 'queued' || c.state === 'delivered') && now > c.expires) {
        c.state = 'expired';
        c.updated = now;
        changed.push(c);
      } else if (c.state === 'delivered' && now - c.deliveredAt > REDELIVER_MS) {
        c.state = 'queued';
        c.deliveredAt = null;
        c.updated = now;
        changed.push(c);
      }
    }
    if (changed.length) this.save();
    return changed;
  }
}
