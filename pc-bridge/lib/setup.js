// Код настройки для первого телефона: пока на сервере нет телефонов, занять его можно только с этим кодом.
// Код (8 цифр) печатается в журнал (stdout → journalctl -u pc-bridge) и лежит в <data>/setup-code (права 600).
import fs from 'node:fs';
import path from 'node:path';
import { randomCode8, safeEqual } from './crypto.js';

/** Неверных кодов в час со всех адресов вместе; дальше подключение первого телефона закрыто. */
export const SETUP_MAX_WRONG = 20;
const HOUR = 3600000;

/**
 * Неверные попытки код не меняют: иначе чужой мог бы менять его быстрее, чем владелец его вводит.
 * Новый код — при запуске сервера, после удаления последнего телефона и после блокировки,
 * когда владелец удалил файл setup-code (или перезапустил сервер).
 */
export class SetupCode {
  constructor(dir, log = console.log, clock = Date.now) {
    this.file = path.join(dir, 'setup-code');
    this.log = log;
    this.clock = clock;
    this.code = null;
    this.wrong = []; // время неверных попыток за последний час
    this.locked = false;
  }

  /** Новый код: старый перестаёт действовать, счётчик и блокировка сбрасываются. */
  rotate() {
    this.code = randomCode8();
    this.wrong = [];
    this.locked = false;
    const tmp = `${this.file}.${process.pid}.tmp`;
    fs.writeFileSync(tmp, this.code + '\n', { mode: 0o600 });
    fs.renameSync(tmp, this.file);
    this.log(`pc-bridge: код настройки для первого телефона: ${this.code} (он же в ${this.file})`);
  }

  /** Сервер свободен — нужен код; если его ещё нет, создаём. Заблокированный код ждёт удаления файла. */
  ensure() {
    if (this.locked && !fs.existsSync(this.file)) this.rotate();
    if (!this.code) this.rotate();
  }

  /** Телефон подключился: код больше не нужен. */
  clear() {
    this.code = null;
    this.wrong = [];
    this.locked = false;
    fs.rmSync(this.file, { force: true });
  }

  /** Проверить код за постоянное время. 'ok' | 'missing' | 'wrong' | 'locked'. */
  check(value) {
    this.ensure();
    if (this.locked) return 'locked';
    if (typeof value !== 'string' || !value) return 'missing';
    if (safeEqual(value.replace(/\s+/g, ''), this.code)) return 'ok';
    const now = this.clock();
    this.wrong = this.wrong.filter((t) => now - t < HOUR);
    this.wrong.push(now);
    if (this.wrong.length >= SETUP_MAX_WRONG) {
      this.locked = true;
      this.log(`pc-bridge: ВНИМАНИЕ: ${SETUP_MAX_WRONG} неверных кодов настройки за час — подключение первого телефона заблокировано. `
        + `Чтобы получить новый код, удалите ${this.file} или перезапустите сервер.`);
    }
    return 'wrong';
  }
}
