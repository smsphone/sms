#!/usr/bin/env node
// Телефоны на сервере из командной строки — выход, если телефон-владелец потерян или сломан:
//   node tools/devices.js list
//   node tools/devices.js remove <id>   — отключить телефон
//   node tools/devices.js owner <id>    — сделать телефон владельцем
// Папка данных — DATA_DIR (как у службы, по умолчанию ./data). Запускать от пользователя службы:
//   sudo -u pcbridge env DATA_DIR=/var/lib/pc-bridge node tools/devices.js list
// Сервер запущен — команда уходит ему через <data>/admin.sock (он сам обновит браузеры и файлы).
// Сервер остановлен (на admin.sock никто не отвечает) — команда сама занимает admin.sock как замок папки на время
// правки (сервер в это время не запустится) и правит файлы напрямую; код настройки не создаётся и не меняется.
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { createApp, claimAdminSocket, adminConnection } from '../lib/app.js';

const dataDir = path.resolve(process.env.DATA_DIR || './data');
const [cmd, id] = process.argv.slice(2);
if (!['list', 'remove', 'owner'].includes(cmd) || (cmd !== 'list' && !id)) {
  console.error('использование: node tools/devices.js list | remove <id> | owner <id>');
  process.exit(2);
}

function die(text) {
  console.error('pc-bridge: ' + text);
  process.exit(1);
}

// Только от пользователя, которому принадлежит папка данных (пользователь службы): иначе файлы получат чужого владельца,
// и служба потом не сможет их читать.
let st;
try { st = fs.statSync(dataDir); } catch { die(`нет папки данных ${dataDir} (задайте DATA_DIR)`); }
if (typeof process.getuid === 'function' && process.getuid() !== st.uid) {
  die(`папка ${dataDir} принадлежит другому пользователю (uid ${st.uid}). Запустите от него, например:\n` +
    `  sudo -u pcbridge env DATA_DIR=${dataDir} node tools/devices.js ${process.argv.slice(2).join(' ')}`);
}

function viaSocket() {
  return new Promise((resolve, reject) => {
    const c = net.connect(path.join(dataDir, 'admin.sock'));
    let buf = '';
    c.setEncoding('utf8');
    c.setTimeout(5000, () => c.destroy(new Error('сервер не ответил')));
    c.on('connect', () => c.write(JSON.stringify({ cmd, id }) + '\n'));
    c.on('data', (d) => { buf += d; });
    c.on('end', () => { try { resolve(JSON.parse(buf)); } catch (e) { reject(e); } });
    c.on('error', reject);
  });
}

let out;
try {
  out = await viaSocket();
} catch (e) {
  if (e.code !== 'ENOENT' && e.code !== 'ECONNREFUSED') die(e.message);
  // Никто не отвечает: занимаем admin.sock сами — пока он наш, сервер не запустится и файлы правим только мы.
  let lock = null;
  try {
    lock = await claimAdminSocket(dataDir, adminConnection(() => ({ ok: false, error: 'busy' })));
  } catch (err) {
    if (!/отвечает/.test(err.message)) die(err.message);
    out = await viaSocket().catch((e2) => die(e2.message)); // сервер успел запуститься — команда уходит ему
  }
  if (lock) {
    try {
      const app = createApp({ dataDir, offline: true, log: (line) => console.log(line) });
      out = app.admin({ cmd, id });
      app.stop();
    } finally { await new Promise((r) => lock.close(r)); } // close убирает файл сокета
  }
}

if (!out.ok) {
  const why = { not_found: `нет телефона ${id}`, busy: 'папку данных сейчас правит другой запуск tools/devices.js, повторите', starting: 'сервер ещё запускается, повторите' };
  console.error(why[out.error] || 'ошибка: ' + out.error);
  process.exit(1);
}
if (cmd === 'list') {
  if (!out.devices.length) console.log('телефонов нет');
  for (const d of out.devices) {
    const seen = d.lastSeen ? new Date(d.lastSeen).toISOString().slice(0, 16).replace('T', ' ') : '—';
    console.log(`${d.owner ? '*' : ' '} ${d.id}  ${d.name}  (на связи ${seen})`);
  }
  if (out.devices.length) console.log('* — владелец');
} else {
  console.log('готово');
}
