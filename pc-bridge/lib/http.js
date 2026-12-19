// Общие HTTP-помощники: заголовки безопасности, JSON, чтение тела, адрес клиента, лимиты, статика.
import fs from 'node:fs';
import path from 'node:path';

/** Тело от опознанного клиента (телефон с известным id, браузер с сессией). */
export const BODY_LIMIT = 256 * 1024;
/** Тело от неопознанного клиента: подключение, вход, чужие запросы. */
export const SMALL_BODY = 8 * 1024;

const CSP = "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

/** Заголовки, которые ставим на каждый ответ. */
export function baseHeaders(res, isApi) {
  res.setHeader('Content-Security-Policy', CSP);
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Cross-Origin-Opener-Policy', 'same-origin');
  res.setHeader('Cross-Origin-Resource-Policy', 'same-origin');
  res.setHeader('Permissions-Policy', 'camera=(), microphone=(), geolocation=(), payment=()');
  res.setHeader('Cache-Control', isApi ? 'no-store' : 'no-cache');
}

export function sendJson(res, status, obj, extraHeaders = {}) {
  if (res.headersSent) { res.end(); return; }
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    ...extraHeaders,
  });
  res.end(body);
}

export function sendError(res, status, error, extraHeaders) {
  sendJson(res, status, { error }, extraHeaders);
}

export class HttpError extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
    this.code = code;
  }
}

/**
 * Прочитать тело (не больше limit) и разобрать JSON-объект.
 * idleMs — сколько можно ждать следующую порцию данных: кто тянет тело по байту, держит слот и получает 408.
 */
export function readJson(req, limit = BODY_LIMIT, { idleMs = 0 } = {}) {
  return new Promise((resolve, reject) => {
    const declared = Number(req.headers['content-length']);
    if (declared > limit) { reject(new HttpError(413, 'too_large')); return; }
    const chunks = [];
    let size = 0;
    let failed = false;
    let timer = null;
    const idle = () => {
      if (!idleMs) return;
      clearTimeout(timer);
      timer = setTimeout(() => {
        if (failed) return;
        failed = true;
        req.pause();
        reject(new HttpError(408, 'timeout'));
      }, idleMs);
    };
    idle();
    req.on('end', () => clearTimeout(timer));
    req.on('close', () => clearTimeout(timer));
    req.on('data', (chunk) => {
      if (failed) return;
      idle();
      size += chunk.length;
      if (size > limit) {
        // Дальше не читаем: тело бросаем, соединение закроется после ответа 413.
        failed = true;
        req.pause();
        reject(new HttpError(413, 'too_large'));
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (failed) return;
      const text = Buffer.concat(chunks).toString('utf8');
      if (!text.trim()) { resolve({}); return; }
      try {
        const obj = JSON.parse(text);
        if (!obj || typeof obj !== 'object' || Array.isArray(obj)) throw new Error('not object');
        resolve(obj);
      } catch {
        reject(new HttpError(400, 'bad_json'));
      }
    });
    req.on('error', () => { if (!failed) { failed = true; reject(new HttpError(400, 'bad_request')); } });
  });
}

const LOOPBACK = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1']);

/** Соединение с этой же машины (127.0.0.1 или ::1). */
export function fromLoopback(req) {
  return LOOPBACK.has(req.socket.remoteAddress);
}

function lastToken(v) {
  if (typeof v !== 'string') return '';
  const parts = v.split(',').map((s) => s.trim()).filter(Boolean);
  return parts.length ? parts[parts.length - 1] : '';
}

/** Адрес клиента неизвестен: прокси не прислал X-Forwarded-For. Это не IP, поэтому никаких исключений по адресу. */
export const UNKNOWN_IP = 'unknown';

/**
 * Адрес клиента. X-Forwarded-For берём только от доверенного прокси (TRUST_PROXY=loopback и соединение с этой машины),
 * последний адрес — его дописал прокси. proxied(req) — «запрос пришёл от доверенного прокси». Прокси без
 * X-Forwarded-For — адрес неизвестен (UNKNOWN_IP), а не 127.0.0.1: иначе любой клиент прокси выглядел бы как эта машина.
 */
export function clientIp(req, proxied = () => false) {
  const peer = req.socket.remoteAddress || '';
  if (proxied(req)) return lastToken(req.headers['x-forwarded-for']) || UNKNOWN_IP;
  return peer.startsWith('::ffff:') ? peer.slice(7) : peer;
}

/** Запрос пришёл по HTTPS: свой TLS или доверенный прокси с X-Forwarded-Proto: https. */
export function isHttps(req, proxied = () => false) {
  if (req.socket.encrypted) return true;
  return proxied(req) && lastToken(req.headers['x-forwarded-proto']).toLowerCase() === 'https';
}

/** Запрос с этой же машины напрямую, а не через прокси (нет заголовков X-Forwarded-*). */
export function isDirectLocal(req, loopback = fromLoopback) {
  return loopback(req) && !req.headers['x-forwarded-for'] && !req.headers['x-forwarded-proto'];
}

/** Имя из заголовка Host без порта и скобок IPv6, в нижнем регистре. */
export function hostName(header) {
  const h = String(header || '').trim().toLowerCase();
  if (h.startsWith('[')) {
    const i = h.indexOf(']');
    return i > 0 ? h.slice(1, i) : '';
  }
  const parts = h.split(':');
  return parts.length === 2 ? parts[0] : h; // одно двоеточие — порт; больше — голый IPv6
}

/** IP-адрес (IPv4 или IPv6) или localhost: такие имена DNS rebinding подменить не может. */
export function literalHost(host) {
  if (!host) return false;
  if (host === 'localhost' || host.endsWith('.localhost')) return true;
  if (/^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$/.test(host)) return true;
  return host.includes(':') && /^[0-9a-f:.]+$/.test(host);
}

/** Имена домашней сети и VPN — те же, что принимает телефон («Сообщения» → Компьютер). */
export const LOCAL_SUFFIXES = ['.local', '.home.arpa', '.lan', '.internal', '.ts.net'];

/**
 * Защита от DNS rebinding по заголовку Host. IP-адрес и localhost — всегда. Если задан ALLOWED_HOSTS — ещё имена
 * из списка; если нет — имена домашней сети и VPN (*.local, *.home.arpa, *.lan, *.internal, *.ts.net).
 */
export function hostAllowed(host, allowed) {
  if (literalHost(host)) return true;
  if (allowed.size) return allowed.has(host);
  return LOCAL_SUFFIXES.some((s) => host.endsWith(s) && host.length > s.length);
}

/** Простое скользящее окно: не больше max событий за windowMs на ключ. */
export class RateLimiter {
  constructor(max, windowMs) {
    this.max = max;
    this.windowMs = windowMs;
    this.hits = new Map();
  }

  allow(key, now = Date.now()) {
    const list = (this.hits.get(key) || []).filter((t) => now - t < this.windowMs);
    if (list.length >= this.max) { this.hits.set(key, list); return false; }
    list.push(now);
    this.hits.set(key, list);
    return true;
  }

  prune(now = Date.now()) {
    for (const [k, list] of this.hits) {
      const fresh = list.filter((t) => now - t < this.windowMs);
      if (fresh.length) this.hits.set(k, fresh); else this.hits.delete(k);
    }
  }
}

export function parseCookies(header) {
  const out = {};
  if (typeof header !== 'string') return out;
  for (const part of header.split(';')) {
    const i = part.indexOf('=');
    if (i < 0) continue;
    const k = part.slice(0, i).trim();
    if (k && !(k in out)) out[k] = part.slice(i + 1).trim();
  }
  return out;
}

const TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json',
};

/** Статика из public/: читаем список файлов один раз при старте, никаких путей от клиента. */
export function loadStatic(dir) {
  const files = new Map();
  for (const name of fs.readdirSync(dir)) {
    const full = path.join(dir, name);
    const ext = path.extname(name);
    if (!fs.statSync(full).isFile() || !TYPES[ext]) continue;
    files.set('/' + name, { body: fs.readFileSync(full), type: TYPES[ext] });
  }
  if (files.has('/index.html')) files.set('/', files.get('/index.html'));
  return files;
}

const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);

/** Страница «откройте по HTTPS» (без скриптов и встроенных стилей: действует тот же CSP). */
export function httpsRequiredPage(httpsUrl) {
  const link = httpsUrl ? `<p>Этот сервер отвечает по HTTPS здесь: <a href="${esc(httpsUrl)}">${esc(httpsUrl)}</a></p>` : '';
  return `<!doctype html>
<html lang="ru">
<head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Нужен HTTPS</title></head>
<body>
<h1>Откройте страницу по HTTPS</h1>
<p>По обычному HTTP браузер передаёт cookie входа и всю переписку открытым текстом: в общей сети Wi‑Fi их может подслушать любой. Поэтому страница и вход браузера работают только по защищённому соединению.</p>
${link}
<p>Как открыть по HTTPS (любой способ):</p>
<ul>
<li>Tailscale: на сервере <code>tailscale serve --bg 8790</code>, серверу задайте <code>TRUST_PROXY=loopback</code>, затем откройте адрес вида <code>https://server.example.ts.net/</code>. Имена <code>*.ts.net</code> сервер принимает сам; если задан <code>ALLOWED_HOSTS</code>, впишите это имя туда.</li>
<li>Свой обратный прокси на этой же машине (например, Caddy: <code>reverse_proxy 127.0.0.1:8790</code>). Прокси должен передавать заголовок <code>X-Forwarded-Proto: https</code>, а серверу нужна переменная <code>TRUST_PROXY=loopback</code>: без неё заголовкам прокси сервер не верит. Если имя сайта не оканчивается на <code>.local</code>, <code>.home.arpa</code>, <code>.lan</code>, <code>.internal</code> или <code>.ts.net</code>, впишите его в <code>ALLOWED_HOSTS</code>, иначе сервер ответит 421.</li>
<li>Встроенный TLS: задайте серверу переменные <code>TLS_CERT</code> и <code>TLS_KEY</code> (файлы сертификата и ключа в PEM) и откройте <code>https://</code>-адрес на порту <code>TLS_PORT</code> (по умолчанию 8791).</li>
<li>На самом сервере страница открывается и без HTTPS: <code>http://127.0.0.1:8790/</code>.</li>
</ul>
<p>Если сеть точно доверенная, HTTP можно разрешить переменной <code>BROWSER_HTTP=allow</code>. Это не рекомендуется.</p>
<p>Телефону HTTPS не нужен: его запросы шифруются самим приложением.</p>
</body>
</html>
`;
}
