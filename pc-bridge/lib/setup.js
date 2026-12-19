// Код настройки для первого телефона: пока на сервере нет телефонов, занять его можно только с этим кодом.
// Код печатается в журнал (stdout → journalctl -u pc-bridge) и лежит в <data>/setup-code (права 600).
import fs from 'node:fs';
import path from 'node:path';
import { randomCode6, safeEqual } from './crypto.js';

export const SETUP_TRIES = 5;

export class SetupCode {
  constructor(dir, log = console.log) {
    this.file = path.join(dir, 'setup-code');
    this.log = log;
    this.code = null;
    this.wrong = 0;
  }

  /** Новый код: старый перестаёт действовать. */
  rotate() {
    this.code = randomCode6();
    this.wrong = 0;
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
    this.wrong = 0;
    fs.rmSync(this.file, { force: true });
  }

  /**
   * Проверить код за постоянное время. 'ok' | 'missing' | 'wrong'.
   * После SETUP_TRIES неверных попыток код меняется: перебирать его бесполезно.
   */
  check(value) {
    if (!this.code) return 'wrong';
    if (typeof value !== 'string' || !value) return 'missing';
    if (safeEqual(value.replace(/\s+/g, ''), this.code)) return 'ok';
    this.wrong++;
    if (this.wrong >= SETUP_TRIES) this.rotate();
    return 'wrong';
  }
}
