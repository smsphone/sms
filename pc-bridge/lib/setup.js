// Код настройки для первого телефона: пока на сервере нет телефонов, занять его можно только с этим кодом.
// Код (8 цифр) печатается в журнал (stdout → journalctl -u pc-bridge) и лежит в <data>/setup-code (права 600).
import fs from 'node:fs';
import path from 'node:path';
import { randomCode8, safeEqual } from './crypto.js';

/** Неверных кодов с одного адреса (IPv6 — с одной сети /64), после которых адрес ждёт SETUP_IP_LOCK_MS. */
export const SETUP_IP_TRIES = 5;
export const SETUP_IP_LOCK_MS = 15 * 60000;
/** Неверных кодов в час со всех адресов вместе: дальше — «подождите» (429), пока час не пройдёт. */
export const SETUP_GLOBAL_MAX = 60;
const HOUR = 3600000;

/** Ключ адреса для подсчёта попыток: IPv4 целиком, IPv6 — первые 64 бита. */
export function ipKey(ip) {
  // IPv4 в виде IPv6 (::ffff:192.0.2.1, так его отдаёт сокет с двойным стеком) — это тот же IPv4-адрес.
  const s = String(ip || '').toLowerCase().replace(/^::ffff:(?=\d+\.\d+\.\d+\.\d+$)/, '');
  if (!s.includes(':')) return s;
  const [head, tail = ''] = s.split('::');
  const h = head ? head.split(':') : [];
  const t = tail ? tail.split(':') : [];
  const full = s.includes('::') ? [...h, ...Array(Math.max(0, 8 - h.length - t.length)).fill('0'), ...t] : h;
  return full.slice(0, 4).map((x) => x.replace(/^0+(?=.)/, '')).join(':') + '::/64';
}

/**
 * Неверные попытки код не меняют: иначе чужой мог бы менять его быстрее, чем владелец его вводит.
 * Новый код — при запуске свободного сервера и после удаления последнего телефона.
 * Перебор с одного адреса закрывается на 15 минут, со всей сети — ограничивается до 60 неверных в час;
 * владельца, который вводит код со своего адреса, чужие попытки надолго не запирают.
 */
export class SetupCode {
  constructor(dir, log = console.log, clock = Date.now) {
    this.file = path.join(dir, 'setup-code');
    this.log = log;
    this.clock = clock;
    this.code = null;
    this.reset();
  }

  reset() {
    this.perIp = new Map(); // ключ адреса → {wrong, until}
    this.wrong = []; // время неверных попыток со всех адресов за последний час
  }

  /** Новый код: старый перестаёт действовать, счётчики сбрасываются. */
  rotate() {
    this.code = randomCode8();
    this.reset();
    const tmp = `${this.file}.${process.pid}.tmp`;
    fs.writeFileSync(tmp, this.code + '\n', { mode: 0o600 });
    fs.renameSync(tmp, this.file);
    this.log(`pc-bridge: код настройки для первого телефона: ${this.code} (он же в ${this.file})`);
  }

  /** Сервер свободен — нужен код; если его ещё нет, создаём. */
  ensure() {
    if (!this.code) this.rotate();
  }

  /** Телефон подключился: код больше не нужен. */
  clear() {
    this.code = null;
    this.reset();
    fs.rmSync(this.file, { force: true });
  }

  /**
   * Проверить код за постоянное время. 'ok' | 'missing' | 'wrong' | 'rate'.
   * Адрес, исчерпавший попытки, получает 'wrong', даже не сравнивая код: подбирать с него бесполезно.
   * exempt — эта машина или сеть из SETUP_FROM: общий предел её не останавливает и её попытки не считает (чужой перебор
   * из сети не запрёт владельца); предел по адресу действует и для неё.
   */
  check(value, ip, { exempt = false } = {}) {
    this.ensure();
    if (typeof value !== 'string' || !value) return 'missing';
    const now = this.clock();
    for (const [k, v] of this.perIp) if (v.until && v.until <= now) this.perIp.delete(k); // истёкшие паузы
    const key = ipKey(ip);
    const st = this.perIp.get(key);
    if (st && st.until > now) return 'wrong';
    this.wrong = this.wrong.filter((t) => now - t < HOUR);
    if (!exempt && this.wrong.length >= SETUP_GLOBAL_MAX) return 'rate';
    if (safeEqual(value.replace(/\s+/g, ''), this.code)) return 'ok';
    if (!exempt) this.wrong.push(now);
    const prev = st ? st.wrong : 0; // запись с истёкшей паузой уже удалена: счёт начинается заново
    const next = { wrong: prev + 1, until: 0 };
    if (next.wrong >= SETUP_IP_TRIES) {
      next.wrong = 0;
      next.until = now + SETUP_IP_LOCK_MS;
      this.log(`pc-bridge: ${SETUP_IP_TRIES} неверных кодов настройки с ${key} — этот адрес ждёт 15 минут`);
    }
    this.perIp.set(key, next);
    if (!exempt && this.wrong.length === SETUP_GLOBAL_MAX) {
      this.log(`pc-bridge: ${SETUP_GLOBAL_MAX} неверных кодов настройки за час со всей сети — подключение первого телефона приостановлено до конца часа`);
    }
    return 'wrong';
  }
}
