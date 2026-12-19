#!/usr/bin/env node
// pc-bridge: принимает от телефона SMS и звонки (протокол phonepc1) и показывает их в браузере.
// Переменные окружения:
//   PORT (8790), HOST (0.0.0.0), DATA_DIR (./data), ALLOWED_HOSTS (необязательно, через запятую);
//   TLS_CERT, TLS_KEY — файлы PEM: тогда ещё и HTTPS на TLS_PORT (8791);
//   BROWSER_HTTP — deny (по умолчанию: страница и вход браузера только по HTTPS или с этой машины) | allow;
//   TRUST_PROXY — off (по умолчанию) | loopback: верить X-Forwarded-Proto/For от прокси на этой машине.
//   Host (защита от DNS rebinding): IP-адрес и localhost — всегда; имена — из ALLOWED_HOSTS, а без него —
//   только *.local, *.home.arpa, *.lan, *.internal, *.ts.net;
//   SETUP_FROM — необязательно: сети (CIDR через запятую), из которых можно подключить первый телефон.
import fs from 'node:fs';
import { openApp, listen } from './lib/app.js';

const env = process.env;
const port = Number(env.PORT || 8790);
const tlsPort = Number(env.TLS_PORT || 8791);
const host = env.HOST || '0.0.0.0';
const dataDir = env.DATA_DIR || './data';
const allowedHosts = (env.ALLOWED_HOSTS || '').split(',').map((s) => s.trim()).filter(Boolean);
const browserHttp = (env.BROWSER_HTTP || 'deny').toLowerCase();
const trustProxy = (env.TRUST_PROXY || 'off').toLowerCase();
const setupFrom = (env.SETUP_FROM || '').split(',').map((s) => s.trim()).filter(Boolean);

function fail(text) {
  console.error('pc-bridge: ' + text);
  process.exit(1);
}

for (const [name, v] of [['PORT', port], ['TLS_PORT', tlsPort]]) {
  if (!Number.isInteger(v) || v < 0 || v > 65535) fail(`неверный ${name}`);
}
if (!['deny', 'allow'].includes(browserHttp)) fail('BROWSER_HTTP: deny или allow');
if (!['off', 'loopback'].includes(trustProxy)) fail('TRUST_PROXY: off или loopback');
if (!!env.TLS_CERT !== !!env.TLS_KEY) fail('TLS_CERT и TLS_KEY задаются вместе');

let tls = null;
if (env.TLS_CERT) {
  try { tls = { cert: fs.readFileSync(env.TLS_CERT), key: fs.readFileSync(env.TLS_KEY) }; } catch (e) { fail('не прочитать TLS_CERT/TLS_KEY: ' + e.message); }
}

process.umask(0o077);

// Ссылка на HTTPS-адрес для страницы «откройте по HTTPS» (имя берём из запроса, порт — TLS_PORT).
const httpsUrl = tls ? (req) => {
  const name = String(req.headers.host || '').replace(/:\d+$/, '');
  return /^[A-Za-z0-9.\-[\]:]+$/.test(name) ? `https://${name}:${tlsPort}/` : null;
} : null;

// openApp занимает папку данных (server.lock): второй сервер на той же папке не запустится.
let app;
try { app = await openApp({ dataDir, allowedHosts, browserHttp, trustProxy, httpsUrl, setupFrom }); } catch (e) { fail(e.message); }
const servers = [await listen(app, { port, host })];
console.log(`pc-bridge: HTTP ${host}:${servers[0].port}, данные в ${dataDir}`);
if (tls) {
  servers.push(await listen(app, { port: tlsPort, host, tls }));
  console.log(`pc-bridge: HTTPS ${host}:${servers[1].port}`);
}
if (!allowedHosts.length) console.log('pc-bridge: ALLOWED_HOSTS не задан — по имени принимаются только *.local, *.home.arpa, *.lan, *.internal, *.ts.net');
if (browserHttp === 'allow') console.log('pc-bridge: BROWSER_HTTP=allow — вход браузера по обычному HTTP разрешён (небезопасно в общей сети)');

for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => {
    let left = servers.length;
    for (const s of servers) s.server.close(() => { if (--left === 0) process.exit(0); });
    setTimeout(() => process.exit(0), 2000).unref();
  });
}
