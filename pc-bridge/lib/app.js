// Маршруты HTTP: подключение телефона, зашифрованные запросы телефона, вход браузера, лента событий, SSE.
import http from 'node:http';
import https from 'node:https';
import net from 'node:net';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { randomUUID } from 'node:crypto';
import {
  AAD, b64u, unb64u, newKeyPair, isUncompressedPoint, sharedSecret, deriveKeys, seal, open,
  sha256, sha256hex, randomToken, safeEqual, safeEqualBuf, randomCode6, headerKey, headerMac,
} from './crypto.js';
import { Store, normalizeEvent, SESSION_TTL } from './store.js';
import { Mirror, SYNC_BATCH_MAX, SEARCH_MAX } from './mirror.js';
import { logoServer } from './logos.js';
import { CommandQueue, validateCommand, commandView, phoneView } from './commands.js';
import { SetupCode } from './setup.js';
import {
  baseHeaders, sendJson, sendError, readJson, HttpError, clientIp, isHttps, isDirectLocal, fromLoopback, hostName, hostAllowed,
  RateLimiter, parseCookies, loadStatic, httpsRequiredPage, BODY_LIMIT, SMALL_BODY,
} from './http.js';

const NAME_MAX = 40;

const MIN = 60000;
const HOUR = 60 * MIN;
const PAIR_TTL = 10 * MIN;
const LOGIN_TTL = 5 * MIN;
const MAX_PENDING = 3;
const MAX_LOGINS = 50;
const MAX_STREAMS = 32;
const CLOCK_SKEW = 600000;
const WAIT_MS = 25000;
const HEARTBEAT_MS = 20000;
const MAX_EVENTS_PER_REQUEST = 200;
const SYNC_BODY_LIMIT = 8 * 1024 * 1024; // пачка до 500 SMS целиком, в base64
const TICK_MS = 5000;
/** Владелец, которого не было видно столько, уступает права телефону, который был на связи последним. */
/** Большое тело: пауза между порциями данных дольше этого — обрыв (408), слот освобождается. */
const BODY_IDLE_MS = 10000;
const COOKIE = 'pb_session';
const PREFIX = '/api/v1/';
/** Заголовки телефона: его id и подпись запроса (HMAC от ключа телефона) — до чтения тела больше 8 КБ. */
const DEVICE_HEADER = 'x-phonepc-device';
const AUTH_HEADER = 'x-phonepc-auth';

const DEFAULT_PUBLIC = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'public');

/** Краткое описание браузера вида «Chrome · Windows» (полный User-Agent не храним). */
export function uaSummary(ua) {
  if (typeof ua !== 'string' || !ua) return 'Неизвестно';
  const browsers = [
    [/YaBrowser\//, 'Yandex Browser'], [/Edg(e|A|iOS)?\//, 'Edge'], [/OPR\/|Opera/, 'Opera'],
    [/Firefox\/|FxiOS\//, 'Firefox'], [/Chrome\/|CriOS\//, 'Chrome'], [/Safari\//, 'Safari'],
  ];
  const systems = [
    [/Windows/, 'Windows'], [/Android/, 'Android'], [/iPhone|iPad|iPod/, 'iOS'], [/CrOS/, 'ChromeOS'],
    [/Mac OS X|Macintosh/, 'macOS'], [/Linux/, 'Linux'],
  ];
  const b = browsers.find(([re]) => re.test(ua))?.[1];
  const os = systems.find(([re]) => re.test(ua))?.[1];
  if (b) return os ? `${b} · ${os}` : b;
  const first = ua.split(/[\s/]/)[0].replace(/[^\w.-]/g, '').slice(0, 24);
  return first || 'Неизвестно';
}

function cleanName(v, fallback = 'Телефон') {
  if (typeof v !== 'string') return fallback;
  const s = v.replace(/[\u0000-\u001f\u007f]/g, ' ').trim().slice(0, NAME_MAX);
  return s || fallback;
}

/**
 * browserHttp: 'deny' (по умолчанию) — страница и вход браузера только по HTTPS или с этой же машины;
 * 'allow' — и по обычному HTTP. API телефона работает по HTTP всегда: он шифруется сам.
 * trustProxy: 'off' (по умолчанию) — заголовкам X-Forwarded-* не верим; 'loopback' — верим, если соединение с этой машины
 * (tailscale serve, Caddy). loopback — проверка «соединение с этой машины» (подменяется в тестах); log — куда писать код настройки.
 */
export function createApp({
  dataDir, publicDir = DEFAULT_PUBLIC, allowedHosts = [], clock = Date.now,
  browserHttp = 'deny', trustProxy = 'off', loopback = fromLoopback, log = console.log, httpsUrl = null,
  setupFrom = [], bodyIdleMs = BODY_IDLE_MS, offline = false,
} = {}) {
  const store = new Store(dataDir);
  store.load();
  store.applyRetention();
  const setup = new SetupCode(store.dir, log);
  // offline — tools/devices.js при остановленном сервере: код настройки не создаём, не меняем и не удаляем.
  if (!offline) { if (!store.devices.length) setup.ensure(); else setup.clear(); }
  const files = loadStatic(publicDir);
  const serveLogo = logoServer(publicDir);
  const hosts = new Set(allowedHosts.map((h) => h.toLowerCase()));
  // SETUP_FROM: из каких сетей можно занять свободный сервер (пусто — из любых).
  const setupNets = new net.BlockList();
  for (const cidr of setupFrom) {
    const parts = String(cidr).split('/');
    const [addr, bits] = parts;
    const type = net.isIPv6(addr) ? 'ipv6' : 'ipv4';
    const max = type === 'ipv6' ? 128 : 32;
    // Префикс — только 1–3 цифры в пределах семейства: «/24x», «/-1», «/33» для IPv4 — ошибка при старте, а не тихо «вся сеть».
    if (parts.length > 2 || !net.isIP(addr) || (bits !== undefined && (!/^\d{1,3}$/.test(bits) || Number(bits) > max))) {
      throw new Error('SETUP_FROM: неверная сеть ' + cidr);
    }
    setupNets.addSubnet(addr, bits === undefined ? max : Number(bits), type);
  }
  const familyOf = (addr) => (net.isIPv6(addr) ? 'ipv6' : 'ipv4');
  const setupAllowed = (addr) => !setupFrom.length || (net.isIP(addr) ? setupNets.check(addr, familyOf(addr)) : false);
  const loopbackIp = (addr) => /^(127\.|::ffff:127\.)/.test(addr) || addr === '::1';

  // pairId → {pairId, name, commit, server, at, k, sas, phoneConfirmed, approved}
  const pending = new Map();
  const logins = new Map(); // sid → {sid, code, expires, approved, waiters:Set, timer}
  const streams = new Set(); // {res, hash}
  const limitPairStart = new RateLimiter(10, MIN);
  const limitLoginStart = new RateLimiter(10, MIN);
  const limitCommands = new RateLimiter(30, MIN); // на сессию

  // ---------- зеркало переписки и очередь команд (по телефону) ----------

  const mirrors = new Map(); // deviceId → Mirror
  const queues = new Map(); // deviceId → CommandQueue
  const waiters = new Map(); // deviceId → ожидающий commands/wait

  /** Имя файла по id телефона: id — base64url, иначе берём хэш. */
  function deviceFile(prefix, id, ext) {
    const safe = /^[A-Za-z0-9_-]{1,64}$/.test(id) ? id : sha256hex(id).slice(0, 32);
    return path.join(store.dir, `${prefix}-${safe}.${ext}`);
  }

  function mirrorOf(id) {
    if (!mirrors.has(id)) mirrors.set(id, new Mirror(deviceFile('mirror', id, 'jsonl')).load());
    return mirrors.get(id);
  }

  function queueOf(id) {
    if (!queues.has(id)) queues.set(id, new CommandQueue(deviceFile('commands', id, 'json'), id, clock).load());
    return queues.get(id);
  }

  for (const d of store.devices) { mirrorOf(d.id); queueOf(d.id); }

  const bigInFlight = new Set(); // телефоны, чьё большое тело сейчас читается

  const deviceById = (id) => (typeof id === 'string' ? store.devices.find((d) => d.id === id) : null);

  // ---------- сессии и cookie ----------

  /** Запрос пришёл от доверенного прокси на этой машине: только тогда верим X-Forwarded-*. */
  const proxied = (req) => trustProxy === 'loopback' && loopback(req);
  const ip = (req) => clientIp(req, proxied);

  function sessionHash(req) {
    const token = parseCookies(req.headers.cookie)[COOKIE];
    if (!token || token.length > 100) return null;
    const hash = sha256hex(token);
    if (!store.hasSession(hash)) return null;
    store.touchSession(hash, ip(req));
    return hash;
  }

  /** Cookie сессии; Secure — всегда, когда запрос пришёл по HTTPS. */
  function cookie(req, value, maxAge) {
    const secure = isHttps(req, proxied) ? '; Secure' : '';
    return `${COOKIE}=${value}; HttpOnly; SameSite=Strict; Path=/; Max-Age=${maxAge}${secure}`;
  }

  /** by — id телефона, который подтвердил вход: от него зависят права сессии (см. sessionManages). */
  function newSessionCookie(req, by) {
    const token = randomToken(32);
    store.addSession(sha256hex(token), { ua: uaSummary(req.headers['user-agent']), ip: ip(req), by });
    return cookie(req, token, SESSION_TTL / 1000);
  }

  /**
   * Браузеру по обычному HTTP нельзя: cookie и переписку можно подслушать в Wi‑Fi.
   * Можно по HTTPS (свой TLS или прокси на этой машине с X-Forwarded-Proto: https) и напрямую с этой же машины.
   */
  function browserTransportOk(req) {
    return browserHttp === 'allow' || isHttps(req, proxied) || isDirectLocal(req, loopback);
  }

  function requireBrowserTransport(req) {
    if (!browserTransportOk(req)) throw new HttpError(403, 'https_required');
  }

  /** Только со своей страницы. JSON-тип заставляет чужие сайты делать preflight, а CORS мы не разрешаем. */
  function sameSiteJson(req) {
    const site = req.headers['sec-fetch-site'];
    if (site && site !== 'same-origin' && site !== 'none') throw new HttpError(403, 'origin');
    if (req.method === 'POST' && !/^application\/json\b/i.test(req.headers['content-type'] || '')) {
      throw new HttpError(415, 'content_type');
    }
  }

  /** Запросы браузера, меняющие состояние. */
  function browserGuard(req) {
    requireBrowserTransport(req);
    sameSiteJson(req);
  }

  function requireSession(req) {
    requireBrowserTransport(req);
    const hash = sessionHash(req);
    if (!hash) throw new HttpError(401, 'session');
    return hash;
  }

  /**
   * Тело запроса телефона. Без X-Phonepc-Auth — не больше SMALL_BODY (большее — 426 update_app: старое приложение).
   * С ним сервер ещё до чтения тела проверяет подпись HMAC-SHA256(headerKey(K), "METHOD|path|ts|Content-Length"):
   * неверная — 401, тело не читается; верная, но время вне ±10 минут — 409 clock; повтор того же заголовка — 401 replay.
   * Тело больше SMALL_BODY — только одно за раз на телефон (второе — 429 busy), с паузой между порциями не больше bodyIdleMs.
   */
  async function readPhoneBody(req, route, big) {
    const auth = req.headers[AUTH_HEADER];
    const length = Number(req.headers['content-length']);
    if (auth === undefined) {
      if (big > SMALL_BODY && length > SMALL_BODY) throw new HttpError(426, 'update_app');
      try {
        return await readJson(req, SMALL_BODY);
      } catch (e) {
        if (big > SMALL_BODY && e instanceof HttpError && e.status === 413) throw new HttpError(426, 'update_app');
        throw e;
      }
    }
    const dev = store.findDevice(String(req.headers[DEVICE_HEADER] || ''));
    const m = /^(\d{1,16})\.([A-Za-z0-9_-]{43})$/.exec(String(auth));
    if (!dev || !m || !Number.isSafeInteger(length) || length < 0) throw new HttpError(401, 'auth');
    const given = unb64u(m[2]);
    const mac = headerMac(headerKey(unb64u(dev.key)), req.method, route, m[1], length);
    if (!safeEqualBuf(mac, given)) throw new HttpError(401, 'auth');
    // Подпись верна — значит, это тот телефон: сбитые часы — 409, как и для конверта (а не «подключите заново»).
    if (Math.abs(Date.now() - Number(m[1])) > CLOCK_SKEW) throw new HttpError(409, 'clock');
    if (!store.rememberNonce('h' + given.toString('hex'))) throw new HttpError(401, 'replay');
    if (length <= SMALL_BODY) return readJson(req, SMALL_BODY);
    if (length > big) throw new HttpError(413, 'too_large');
    if (bigInFlight.has(dev.id)) throw new HttpError(429, 'busy');
    bigInFlight.add(dev.id);
    try {
      return await readJson(req, big, { idleMs: bodyIdleMs });
    } finally {
      bigInFlight.delete(dev.id);
    }
  }

  // ---------- SSE ----------

  function broadcast(type, data) {
    const chunk = `event: ${type}\ndata: ${JSON.stringify(data)}\n\n`;
    for (const s of streams) s.res.write(chunk);
  }

  function closeStreams(filter = () => true) {
    for (const s of [...streams]) {
      if (filter(s)) { streams.delete(s); s.res.end(); }
    }
  }

  const seenAt = (d) => d.lastSeen || d.pairedAt || 0;

  /** Смена владельца: запись в журнал и событие в ленте (его видят все вошедшие браузеры). */
  function ownerChanged(d, why) {
    const text = `Владелец телефонов: «${d.name}» (${why})`;
    log('pc-bridge: ' + text);
    const ev = { id: randomUUID(), kind: 'server', at: Date.now(), from: '', name: 'Сервер', text, tag: null, code: null, note: null, logo: null, device: null, deviceName: null };
    for (const added of store.addEvents([ev])) broadcast('event', added);
  }

  /**
   * Владелец — первый в списке телефонов: только он (и браузер, вход которого он подтвердил) разрешает и удаляет
   * телефоны. Сам он не меняется, сколько бы ни молчал. Владельца удалили — владельцем становится телефон, который был
   * на связи последним. Потерян, но не удалён — tools/devices.js owner <id> на машине сервера.
   */
  const isOwner = (d) => !!d && store.devices[0] === d;
  /**
   * Сессия браузера управляет телефонами (разрешить, отклонить, отключить), только если её вход подтвердил
   * телефон-владелец. Сессия от другого телефона получает его права, а не больше: иначе обход S5.
   */
  const sessionManages = (hash) => isOwner(deviceById(store.session(hash)?.by));
  const deviceView = (d) => ({ id: d.id, name: d.name, pairedAt: d.pairedAt, lastSeen: d.lastSeen || null, color: d.color, owner: isOwner(d) });
  const pendingView = (x) => ({ pairId: x.pairId, name: x.name, sas: x.sas, at: x.at, phoneConfirmed: !!x.phoneConfirmed });

  function revealedPending() {
    prunePending();
    return [...pending.values()].filter((x) => x.sas);
  }

  /** Телефоны и заявки (для браузера с сессией и для подключённого телефона). */
  function devicesView() {
    return { devices: store.devices.map(deviceView), pending: revealedPending().map(pendingView) };
  }

  function publicState() {
    const first = store.devices[0];
    return { paired: !!first, deviceName: first ? first.name : null, pairedAt: first ? first.pairedAt : null };
  }

  /**
   * SSE `state` (общий) и `devices` (свой каждому браузеру: с `manage` его сессии) — при любом изменении
   * телефонов, заявок или владельца. Потоки есть только у браузеров с сессией.
   */
  function broadcastState() {
    const view = devicesView();
    broadcast('state', { ...publicState(), ...view });
    for (const st of streams) st.res.write(`event: devices\ndata: ${JSON.stringify({ ...view, manage: sessionManages(st.hash) })}\n\n`);
  }

  // ---------- подключение ----------

  function prunePending(now = Date.now()) {
    for (const [id, p] of pending) if (now - p.at > PAIR_TTL) pending.delete(id);
  }

  /**
   * Шаг 1: телефон присылает только хэш своего ключа (commit), сервер отвечает своим открытым ключом.
   * Пока телефонов нет, нужен ещё код настройки (setup) из журнала сервера: иначе сервер займёт любой в сети.
   */
  async function pairStart(req, res) {
    sameSiteJson(req);
    const body = await readJson(req, SMALL_BODY);
    const commit = unb64u(body.commit);
    if (!commit || commit.length !== 32) return sendError(res, 400, 'commit');
    if (!limitPairStart.allow(ip(req))) return sendError(res, 429, 'rate');
    const first = !store.devices.length;
    if (first) {
      setup.ensure();
      if (!setupAllowed(ip(req))) return sendError(res, 403, 'setup_from');
      const from = ip(req);
      const r = setup.check(body.setup, from, { exempt: loopbackIp(from) || (setupFrom.length > 0 && setupAllowed(from)) });
      if (r === 'rate') return sendError(res, 429, 'rate');
      if (r !== 'ok') return sendError(res, 403, r === 'missing' ? 'setup_required' : 'setup_wrong');
    }
    prunePending();
    const server = newKeyPair();
    const pairId = randomToken(16);
    pending.set(pairId, {
      pairId, name: cleanName(body.name), commit, server, at: Date.now(), k: null, sas: null, phoneConfirmed: false, approved: false, setupOk: first,
    });
    while (pending.size > MAX_PENDING) pending.delete(pending.keys().next().value);
    sendJson(res, 200, { pairId, serverPub: b64u(server.pub) });
  }

  /** Шаг 2: телефон раскрывает ключ. Только теперь сервер считает K и код сверки, и заявка становится видна. */
  async function pairReveal(req, res) {
    sameSiteJson(req);
    const body = await readJson(req, SMALL_BODY);
    prunePending();
    const p = typeof body.pairId === 'string' ? pending.get(body.pairId) : null;
    if (!p) return sendError(res, 410, 'expired');
    const phonePub = unb64u(body.pub);
    if (!phonePub || !safeEqualBuf(sha256(phonePub), p.commit)) return sendError(res, 400, 'commit');
    if (!isUncompressedPoint(phonePub)) return sendError(res, 400, 'pub');
    let z;
    try { z = sharedSecret(p.server.ecdh, phonePub); } catch { return sendError(res, 400, 'pub'); }
    const { k, sas } = deriveKeys(z, phonePub, p.server.pub);
    const wasVisible = !!p.sas;
    p.k = k;
    p.sas = sas;
    if (!wasVisible) broadcastState();
    sendJson(res, 200, { ok: true });
  }

  /** Заявка становится телефоном. */
  function completePairing(p) {
    pending.delete(p.pairId);
    const dev = store.addDevice({ id: p.pairId, key: b64u(p.k), name: p.name });
    setup.clear();
    broadcastState();
    return dev;
  }

  /**
   * Шаг 3: пользователь сверил коды и подтвердил на новом телефоне; запрос зашифрован ключом заявки (d = pairId).
   * Первый телефон подключается сразу. Следующим нужно ещё разрешение из браузера или с подключённого телефона.
   */
  async function pairConfirm(req, res, route) {
    sameSiteJson(req);
    const body = await readJson(req, SMALL_BODY);
    const d = typeof body.d === 'string' ? body.d : '';
    const existing = store.findDevice(d);
    if (existing) {
      // Телефон уже добавлен (ответ мог потеряться) — отвечаем как на обычный запрос.
      return phoneRequest(req, res, route, () => ({ ok: true, deviceId: existing.id }), body);
    }
    prunePending();
    const p = pending.get(d);
    if (!p || !p.k) return sendError(res, 410, 'expired');
    const msg = openEnvelope(res, p.k, route, body);
    if (!msg) return;
    if (typeof msg.name === 'string' && msg.name.trim()) p.name = cleanName(msg.name, p.name);
    if (!store.devices.length) {
      // Первый телефон занимает сервер (только с верным кодом настройки); остальные заявки сбрасываем.
      if (!p.setupOk) return sendError(res, 410, 'expired');
      pending.clear();
      const dev = completePairing(p);
      return sendSealed(res, p.k, route, body.n, { ok: true, deviceId: dev.id });
    }
    if (p.approved) {
      const dev = completePairing(p);
      return sendSealed(res, p.k, route, body.n, { ok: true, deviceId: dev.id });
    }
    if (!p.phoneConfirmed) {
      p.phoneConfirmed = true;
      broadcastState();
    }
    sendSealed(res, p.k, route, body.n, { ok: true, state: 'approval' });
  }

  /** Разрешить заявку (браузер или подключённый телефон). Можно и до подтверждения на новом телефоне. */
  function approvePending(pairId) {
    prunePending();
    const p = typeof pairId === 'string' ? pending.get(pairId) : null;
    if (!p) return { status: 410, error: 'expired' };
    if (!p.sas) return { status: 409, error: 'not_revealed' };
    if (p.phoneConfirmed) return { ok: true, deviceId: completePairing(p).id };
    if (!p.approved) {
      p.approved = true;
      broadcastState();
    }
    return { ok: true, state: 'waiting' };
  }

  function rejectPending(pairId) {
    prunePending();
    const p = typeof pairId === 'string' ? pending.get(pairId) : null;
    if (!p) return { status: 410, error: 'expired' };
    pending.delete(pairId);
    if (p.sas) broadcastState();
    return { ok: true };
  }

  /** Удалить телефон. Если он был последним — сервер снова свободен, все браузеры выходят. События остаются. */
  function removeDevice(id) {
    const wasOwner = store.devices[0]?.id === id;
    if (!store.removeDevice(id)) return false;
    // Зеркало и очередь команд телефона удаляем вместе с ним; его ожидание завершаем.
    waiters.get(id)?.finish(false);
    mirrorOf(id).destroy();
    mirrors.delete(id);
    queueOf(id).destroy();
    queues.delete(id);
    if (!store.devices.length) {
      store.unclaim();
      pending.clear();
      if (!offline) setup.rotate(); // сервер снова свободен: следующему «первому» телефону нужен новый код
      for (const l of [...logins.values()]) expireLogin(l);
      broadcastState();
      closeStreams();
    } else {
      // Входы, которые подтвердил этот телефон, уходят вместе с ним (потерянный телефон — потерянные сессии).
      const own = store.listSessions().filter(([, x]) => x.by === id).map(([hash]) => hash);
      if (own.length) { store.removeSessions(own); closeStreams((st) => own.includes(st.hash)); }
      if (wasOwner) {
        // Владельцем становится телефон, который был на связи последним (он, скорее всего, в руках у хозяина).
        const next = store.devices.reduce((a, b) => (seenAt(b) > seenAt(a) ? b : a));
        store.setOwner(next.id);
        ownerChanged(next, 'прежний владелец отключён');
      }
      broadcastState();
    }
    return true;
  }

  // ---------- зашифрованные запросы телефона ----------

  /** Расшифровать конверт и проверить ts и повтор. При ошибке сам отвечает и возвращает null. */
  function openEnvelope(res, k, route, body) {
    const plain = open(k, AAD.request(route), body.n, body.c);
    if (!plain) { sendError(res, 401, 'auth'); return null; }
    let msg;
    try { msg = JSON.parse(plain.toString('utf8')); } catch { msg = null; }
    if (!msg || typeof msg !== 'object' || Array.isArray(msg)) { sendError(res, 400, 'bad_json'); return null; }
    if (typeof msg.ts !== 'number' || !Number.isFinite(msg.ts) || Math.abs(Date.now() - msg.ts) > CLOCK_SKEW) {
      sendError(res, 409, 'clock');
      return null;
    }
    if (!store.rememberNonce(unb64u(body.n).toString('hex'))) { sendError(res, 409, 'replay'); return null; }
    return msg;
  }

  /** Зашифрованный ответ; AAD включает nonce запроса, поэтому старый ответ нельзя подсунуть к новому запросу. */
  function sendSealed(res, k, route, n, result) {
    if (result.httpError) return sendError(res, result.status, result.httpError);
    sendJson(res, 200, seal(k, AAD.response(route, n), result));
  }

  async function phoneRequest(req, res, route, handler, preread, big = SMALL_BODY) {
    const body = preread || await readPhoneBody(req, route, big);
    const dev = store.findDevice(typeof body.d === 'string' ? body.d : '');
    if (!dev) return sendError(res, 401, 'auth');
    const declared = req.headers[DEVICE_HEADER];
    if (typeof declared === 'string' && declared !== dev.id) return sendError(res, 401, 'auth');
    const k = unb64u(dev.key);
    const msg = openEnvelope(res, k, route, body);
    if (!msg) return;
    store.touchDevice(dev);
    const result = await handler(msg, dev, res);
    if (res.writableEnded || res.destroyed) return; // телефон уже ушёл (долгий опрос)
    sendSealed(res, k, route, body.n, result);
  }

  // ---------- команды ----------

  function commandEvent(c) {
    broadcast('command', { id: c.id, device: c.device, type: c.type, state: c.state, ...(c.error ? { error: c.error } : {}), ...(c.result ? { result: c.result } : {}) });
  }

  /** Отдать ожидающему wait этого телефона команды из очереди. */
  function wakeWaiter(deviceId) {
    const w = waiters.get(deviceId);
    if (w) w.finish(true);
  }

  /** Долгий опрос: ждём до 25 с команду в очереди. Новый wait того же телефона вытесняет старый (тот получает []). */
  function waitForCommands(dev, res) {
    return new Promise((resolve) => {
      const prev = waiters.get(dev.id);
      if (prev) prev.finish(false);
      const w = { done: false };
      const onClose = () => w.finish(false); // телефон отключился — ничего не выдаём
      w.finish = (deliver) => {
        if (w.done) return;
        w.done = true;
        clearTimeout(w.timer);
        res.off('close', onClose);
        if (waiters.get(dev.id) === w) waiters.delete(dev.id);
        resolve({ commands: deliver && store.findDevice(dev.id) ? takeCommands(dev.id) : [] });
      };
      w.timer = setTimeout(() => w.finish(false), WAIT_MS);
      res.on('close', onClose);
      waiters.set(dev.id, w);
    });
  }

  function takeCommands(deviceId) {
    const out = queueOf(deviceId).deliver();
    for (const c of out) commandEvent(c);
    return out.map(phoneView);
  }

  /** Сроки команд и повторная выдача; вызывается таймером (и тестами). */
  function tick() {
    for (const [id, q] of queues) {
      const changed = q.tick();
      for (const c of changed) commandEvent(c);
      if (changed.some((c) => c.state === 'queued')) wakeWaiter(id);
    }
  }

  /** Ответ {status, error} превращаем в зашифрованный {ok:false, error}. */
  const asPhoneResult = (r) => (r.error ? { ok: false, error: r.error } : r);

  const phoneHandlers = {
    hello(msg, dev) {
      // Имя не перезаписываем: его можно поменять в браузере.
      return { ok: true, serverTime: Date.now(), deviceName: dev.name };
    },

    events(msg, dev) {
      if (!Array.isArray(msg.events)) return { httpError: 'bad_request', status: 400 };
      if (msg.events.length > MAX_EVENTS_PER_REQUEST) return { httpError: 'too_many', status: 400 };
      const days = store.settings.retentionDays;
      const cutoff = days ? Date.now() - days * 86400000 : -Infinity;
      const fresh = [];
      let accepted = 0;
      for (const raw of msg.events) {
        const ev = normalizeEvent(raw);
        if (!ev) continue;
        accepted++;
        ev.device = dev.id;
        ev.deviceName = dev.name;
        if (ev.at >= cutoff) fresh.push(ev); // слишком старое считаем принятым, но не храним
      }
      const added = store.addEvents(fresh);
      for (const ev of added.sort((a, b) => a.at - b.at)) broadcast('event', ev);
      return { ok: true, accepted };
    },

    approve(msg, dev) {
      const code = typeof msg.code === 'string' ? msg.code.replace(/\s+/g, '') : '';
      const now = Date.now();
      let found = null;
      for (const l of logins.values()) {
        // Проходим все заявки без раннего выхода.
        if (safeEqual(code, l.code) && l.expires > now && !l.approved) found = l;
      }
      if (!found || !/^\d{6}$/.test(code)) return { ok: false, error: 'code' };
      found.approved = true;
      found.by = dev.id; // права будущей сессии — как у этого телефона
      wake(found);
      return { ok: true };
    },

    sessions() {
      return {
        sessions: store.listSessions().map(([hash, x]) => ({
          id: hash.slice(0, 16), ua: x.ua || 'Неизвестно', ip: x.ip || '', created: x.created, lastSeen: x.lastSeen || x.created, by: x.by || null,
        })),
      };
    },

    /** Владелец отзывает любые сессии; другой телефон — только те, вход которых подтвердил сам. */
    'sessions/revoke'(msg, dev) {
      const all = store.listSessions().filter(([, x]) => isOwner(dev) || x.by === dev.id).map(([hash]) => hash);
      let hashes;
      if (msg.all === true) hashes = all;
      else if (typeof msg.id === 'string' && /^[0-9a-f]{16}$/.test(msg.id)) hashes = all.filter((h) => h.startsWith(msg.id));
      else return { httpError: 'bad_request', status: 400 };
      const revoked = store.removeSessions(hashes);
      closeStreams((st) => hashes.includes(st.hash));
      return { ok: true, revoked };
    },

    devices(msg, dev) {
      return { ...devicesView(), self: dev.id };
    },

    'sync/messages'(msg, dev) {
      const messages = msg.messages === undefined ? [] : msg.messages;
      const deleted = msg.deleted === undefined ? [] : msg.deleted;
      if (!Array.isArray(messages) || !Array.isArray(deleted)) return { httpError: 'bad_request', status: 400 };
      if (messages.length > SYNC_BATCH_MAX || deleted.length > 10000) return { httpError: 'too_many', status: 400 };
      const { stored, threads } = mirrorOf(dev.id).apply({ reset: msg.reset === true, messages, deleted });
      broadcast('sync', { device: dev.id, threads, ...(msg.reset === true ? { reset: true } : {}), ...(msg.done === true ? { done: true } : {}) });
      return { ok: true, stored };
    },

    async 'commands/wait'(msg, dev, res) {
      const q = queueOf(dev.id);
      // Сначала записываем итоги выполненных команд.
      if (Array.isArray(msg.results)) {
        for (const r of msg.results.slice(0, 500)) {
          const c = q.applyResult(r);
          if (c) commandEvent(c);
        }
      }
      if (msg.nowait === true) return { commands: [] };
      if (q.queued().length) return { commands: takeCommands(dev.id) };
      return waitForCommands(dev, res);
    },

    'devices/approve'(msg, dev) {
      if (!isOwner(dev)) return { ok: false, error: 'owner' };
      return asPhoneResult(approvePending(msg.pairId));
    },

    'devices/reject'(msg, dev) {
      if (!isOwner(dev)) return { ok: false, error: 'owner' };
      return asPhoneResult(rejectPending(msg.pairId));
    },

    /** Себя может отключить любой телефон, другие — только владелец. */
    'devices/remove'(msg, dev) {
      if (typeof msg.id !== 'string') return { httpError: 'bad_request', status: 400 };
      if (msg.id !== dev.id && !isOwner(dev)) return { ok: false, error: 'owner' };
      return removeDevice(msg.id) ? { ok: true } : { ok: false, error: 'not_found' };
    },

    /** Телефон отключает только себя. */
    unpair(msg, dev) {
      removeDevice(dev.id);
      return { ok: true };
    },
  };

  // ---------- вход браузера ----------

  function wake(login) {
    for (const w of [...login.waiters]) w();
  }

  function expireLogin(login) {
    clearTimeout(login.timer);
    logins.delete(login.sid);
    wake(login);
  }

  function pruneLogins(now = Date.now()) {
    for (const l of [...logins.values()]) if (l.expires <= now) expireLogin(l);
  }

  async function loginStart(req, res) {
    browserGuard(req);
    await readJson(req, SMALL_BODY);
    if (!store.devices.length) return sendError(res, 409, 'not_paired');
    if (!limitLoginStart.allow(ip(req))) return sendError(res, 429, 'rate');
    pruneLogins();
    while (logins.size >= MAX_LOGINS) expireLogin(logins.values().next().value);
    const active = new Set([...logins.values()].map((l) => l.code));
    let code;
    do { code = randomCode6(); } while (active.has(code));
    const sid = randomToken(16);
    const expires = Date.now() + LOGIN_TTL;
    const login = { sid, code, expires, approved: false, waiters: new Set() };
    login.timer = setTimeout(() => expireLogin(login), LOGIN_TTL);
    login.timer.unref();
    logins.set(sid, login);
    sendJson(res, 200, { sid, code, expires });
  }

  function loginWait(req, res, url) {
    requireBrowserTransport(req);
    const sid = url.searchParams.get('sid') || '';
    const finish = () => {
      const login = logins.get(sid);
      if (!login || login.expires <= Date.now() || !store.devices.length) {
        if (login) expireLogin(login);
        return sendJson(res, 200, { approved: false, expired: true });
      }
      if (login.approved) {
        clearTimeout(login.timer);
        logins.delete(sid);
        return sendJson(res, 200, { approved: true, expired: false }, { 'Set-Cookie': newSessionCookie(req, login.by) });
      }
      return null;
    };
    if (finish() !== null || res.writableEnded) return;
    const login = logins.get(sid);
    let done = false;
    const waiter = () => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      login.waiters.delete(waiter);
      if (finish() === null && !res.writableEnded) sendJson(res, 200, { approved: false, expired: false });
    };
    const timer = setTimeout(waiter, WAIT_MS);
    login.waiters.add(waiter);
    res.on('close', () => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      login.waiters.delete(waiter);
    });
  }

  /** POST /api/v1/commands — команда с ПК на телефон. */
  async function postCommand(req, res) {
    browserGuard(req);
    const hash = requireSession(req);
    const body = await readJson(req, BODY_LIMIT);
    if (!limitCommands.allow(hash)) return sendError(res, 429, 'rate');
    if (!deviceById(body.device)) return sendError(res, 404, 'not_found');
    const v = validateCommand(body);
    if (v.error) return sendError(res, 400, v.error);
    const c = queueOf(body.device).add(randomToken(16), body.type, v.args);
    commandEvent(c);
    wakeWaiter(body.device);
    sendJson(res, 200, { id: c.id, state: c.state });
  }

  /** GET /api/v1/threads/<device>/<thread>?before=&limit= */
  function threadMessages(req, res, url, name) {
    requireSession(req);
    const parts = name.split('/');
    if (parts.length !== 3) return sendError(res, 404, 'not_found');
    let dev;
    try { dev = decodeURIComponent(parts[1]); } catch { return sendError(res, 400, 'bad_request'); }
    const thread = Number(parts[2]);
    if (!deviceById(dev)) return sendError(res, 404, 'not_found');
    if (!Number.isSafeInteger(thread)) return sendError(res, 400, 'bad_request');
    const b = url.searchParams.get('before');
    const before = b !== null && b !== '' && Number.isFinite(Number(b)) ? Number(b) : null;
    const l = Number(url.searchParams.get('limit') || 50);
    const limit = Number.isInteger(l) ? Math.min(Math.max(l, 1), 200) : 50;
    sendJson(res, 200, mirrorOf(dev).threadMessages(thread, before, limit));
  }

  /** POST /devices, /devices/approve, /devices/reject: от телефона (конверт) или от браузера (сессия). */
  async function devicesPost(req, res, route, name) {
    const body = await readJson(req, SMALL_BODY);
    if (typeof body.d === 'string' && typeof body.c === 'string') {
      return phoneRequest(req, res, route, phoneHandlers[name], body);
    }
    browserGuard(req);
    const hash = requireSession(req);
    if (name === 'devices') return sendJson(res, 200, { ...devicesView(), manage: sessionManages(hash) });
    if (!sessionManages(hash)) return sendError(res, 403, 'owner');
    const r = name === 'devices/approve' ? approvePending(body.pairId) : rejectPending(body.pairId);
    if (r.error) return sendError(res, r.status, r.error);
    return sendJson(res, 200, r);
  }

  // ---------- лента ----------

  function listEvents(req, res, url) {
    requireSession(req);
    const b = url.searchParams.get('before');
    const before = b !== null && b !== '' && Number.isFinite(Number(b)) ? Number(b) : null;
    const l = Number(url.searchParams.get('limit') || 50);
    const limit = Number.isInteger(l) ? Math.min(Math.max(l, 1), 200) : 50;
    const list = store.listEvents(before, limit + 1);
    sendJson(res, 200, { events: list.slice(0, limit), more: list.length > limit });
  }

  function stream(req, res) {
    const hash = requireSession(req);
    res.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Connection': 'keep-alive',
      'X-Accel-Buffering': 'no',
    });
    res.write('retry: 3000\n: ok\n\n');
    const s = { res, hash };
    streams.add(s);
    while (streams.size > MAX_STREAMS) {
      const oldest = streams.values().next().value;
      streams.delete(oldest);
      oldest.res.end();
    }
    req.on('close', () => streams.delete(s));
  }

  // ---------- маршрутизатор ----------

  async function route(req, res, url) {
    const p = url.pathname;
    const m = req.method;
    if (!p.startsWith(PREFIX)) {
      if (p.startsWith('/logos/') && await serveLogo(req, res, p)) return;
      const f = (m === 'GET' || m === 'HEAD') ? files.get(p) : null;
      if (!f) return sendError(res, 404, 'not_found');
      // Страница — только по HTTPS (или с этой машины); скрипты и стили без данных отдаём всегда.
      if (f.type.startsWith('text/html') && !browserTransportOk(req)) {
        const page = httpsRequiredPage(httpsUrl ? httpsUrl(req) : null);
        res.writeHead(403, { 'Content-Type': 'text/html; charset=utf-8', 'Content-Length': Buffer.byteLength(page) });
        return res.end(m === 'HEAD' ? undefined : page);
      }
      res.writeHead(200, { 'Content-Type': f.type, 'Content-Length': f.body.length });
      return res.end(m === 'HEAD' ? undefined : f.body);
    }
    const name = p.slice(PREFIX.length);

    if (m === 'POST') {
      switch (name) {
        case 'pair/start': return pairStart(req, res);
        case 'pair/reveal': return pairReveal(req, res);
        case 'pair/confirm': return pairConfirm(req, res, p);
        case 'hello':
        case 'approve':
        case 'sessions':
        case 'sessions/revoke':
        case 'unpair':
        case 'devices/remove':
          return phoneRequest(req, res, p, phoneHandlers[name]);
        case 'events':
        case 'commands/wait':
          return phoneRequest(req, res, p, phoneHandlers[name], null, BODY_LIMIT);
        case 'sync/messages':
          return phoneRequest(req, res, p, phoneHandlers[name], null, SYNC_BODY_LIMIT);
        case 'commands': return postCommand(req, res);
        case 'devices':
        case 'devices/approve':
        case 'devices/reject':
          // Один путь — два клиента: конверт телефона ({d,n,c}) или браузер с сессией.
          return devicesPost(req, res, p, name);
        case 'devices/rename': {
          browserGuard(req);
          const hash = requireSession(req);
          const body = await readJson(req, SMALL_BODY);
          const id = typeof body.id === 'string' ? body.id : '';
          // Сессия не от владельца переименовывает только телефон, который подтвердил её вход.
          if (!sessionManages(hash) && store.session(hash)?.by !== id) return sendError(res, 403, 'owner');
          const newName = typeof body.name === 'string' ? body.name.replace(/[\u0000-\u001f\u007f]/g, ' ').trim() : '';
          if (!newName || newName.length > NAME_MAX) return sendError(res, 400, 'name');
          if (!store.renameDevice(id, newName)) return sendError(res, 404, 'not_found');
          broadcastState();
          return sendJson(res, 200, { ok: true });
        }
        case 'login/start': return loginStart(req, res);
        case 'logout': {
          browserGuard(req);
          await readJson(req, SMALL_BODY);
          const hash = sessionHash(req);
          if (hash) {
            store.removeSession(hash);
            closeStreams((s) => s.hash === hash);
          }
          return sendJson(res, 200, { ok: true }, { 'Set-Cookie': cookie(req, '', 0) });
        }
        case 'settings': {
          browserGuard(req);
          requireSession(req);
          const body = await readJson(req, SMALL_BODY);
          const d = body.retentionDays;
          if (!Number.isInteger(d) || d < 0 || d > 3650) return sendError(res, 400, 'value');
          store.setRetention(d);
          return sendJson(res, 200, { ok: true, retentionDays: d });
        }
      }
    } else if (m === 'GET') {
      switch (name) {
        case 'state': {
          requireBrowserTransport(req);
          const st = { ...publicState(), authed: !!sessionHash(req) };
          // Без сессии заявки видны только пока сервер свободен (первый телефон).
          if (!store.devices.length) st.pending = revealedPending().map(({ pairId, name: n, sas, at }) => ({ pairId, name: n, sas, at }));
          return sendJson(res, 200, st);
        }
        case 'devices': {
          const hash = requireSession(req);
          return sendJson(res, 200, { ...devicesView(), manage: sessionManages(hash) });
        }
        case 'commands': {
          requireSession(req);
          const id = url.searchParams.get('device');
          if (id && !deviceById(id)) return sendError(res, 404, 'not_found');
          const list = (id ? [id] : store.devices.map((d) => d.id)).flatMap((d) => queueOf(d).list(50));
          list.sort((a, b) => b.created - a.created);
          return sendJson(res, 200, { commands: list.slice(0, 50).map(commandView) });
        }
        case 'threads': {
          requireSession(req);
          const id = url.searchParams.get('device');
          if (id && !deviceById(id)) return sendError(res, 404, 'not_found');
          const list = (id ? [id] : store.devices.map((d) => d.id))
            .flatMap((d) => mirrorOf(d).listThreads().map((t) => ({ device: d, ...t })));
          list.sort((a, b) => b.last.at - a.last.at);
          return sendJson(res, 200, { threads: list });
        }
        case 'search': {
          requireSession(req);
          const q = (url.searchParams.get('q') || '').trim().toLowerCase().slice(0, 100);
          if (!q) return sendJson(res, 200, { messages: [] });
          const found = store.devices.flatMap((d) => mirrorOf(d.id).search(q).map((m) => ({ ...m, device: d.id })));
          found.sort((a, b) => b.at - a.at);
          return sendJson(res, 200, { messages: found.slice(0, SEARCH_MAX) });
        }
        case 'login/wait': return loginWait(req, res, url);
        case 'events': return listEvents(req, res, url);
        case 'stream': return stream(req, res);
        case 'settings':
          requireSession(req);
          return sendJson(res, 200, { retentionDays: store.settings.retentionDays });
        default:
          if (name.startsWith('threads/')) return threadMessages(req, res, url, name);
      }
    } else if (m === 'DELETE') {
      if (name === 'events') {
        browserGuard(req);
        requireSession(req);
        const deleted = store.deleteAll();
        broadcast('deleted', { all: true });
        return sendJson(res, 200, { ok: true, deleted });
      }
      if (name.startsWith('devices/')) {
        browserGuard(req);
        if (!sessionManages(requireSession(req))) return sendError(res, 403, 'owner');
        let id;
        try { id = decodeURIComponent(name.slice('devices/'.length)); } catch { return sendError(res, 400, 'bad_request'); }
        if (!removeDevice(id)) return sendError(res, 404, 'not_found');
        return sendJson(res, 200, { ok: true });
      }
      if (name.startsWith('events/')) {
        browserGuard(req);
        requireSession(req);
        let id;
        try { id = decodeURIComponent(name.slice('events/'.length)); } catch { return sendError(res, 400, 'bad_request'); }
        if (!store.deleteEvent(id)) return sendError(res, 404, 'not_found');
        broadcast('deleted', { id });
        return sendJson(res, 200, { ok: true });
      }
    }
    return sendError(res, 404, 'not_found');
  }

  async function handler(req, res) {
    let url;
    try { url = new URL(req.url, 'http://localhost'); } catch { url = null; }
    baseHeaders(res, !!url && url.pathname.startsWith(PREFIX));
    if (!url) return sendError(res, 400, 'bad_request');
    // DNS rebinding: IP-адрес и localhost — всегда; имена — из ALLOWED_HOSTS, а без него — только домашней сети и VPN.
    if (!hostAllowed(hostName(req.headers.host), hosts)) return sendError(res, 421, 'host');
    try {
      await route(req, res, url);
    } catch (err) {
      if (err instanceof HttpError) {
        // Тело не дочитано (слишком большое, неверная подпись, занято): отвечаем и закрываем соединение, не читая его.
        const unread = !req.complete;
        if (unread) req.pause();
        sendError(res, err.status, err.code, unread ? { Connection: 'close' } : undefined);
      } else {
        console.error('pc-bridge: ошибка обработки запроса:', err);
        sendError(res, 500, 'internal');
      }
    }
  }

  // ---------- фоновые задачи ----------

  const timers = [];
  function startTimers() {
    timers.push(setInterval(() => {
      for (const s of [...streams]) {
        if (!store.hasSession(s.hash)) { streams.delete(s); s.res.end(); } else s.res.write(': ping\n\n');
      }
    }, HEARTBEAT_MS));
    timers.push(setInterval(tick, TICK_MS));
    timers.push(setInterval(() => {
      store.applyRetention();
      store.pruneSessions();
      store.pruneNonces();
      limitPairStart.prune();
      limitLoginStart.prune();
      limitCommands.prune();
      prunePending();
      pruneLogins();
    }, HOUR));
    for (const t of timers) t.unref();
  }

  function stop() {
    for (const t of timers) clearInterval(t);
    timers.length = 0;
    closeStreams();
    for (const l of [...logins.values()]) expireLogin(l);
    for (const w of [...waiters.values()]) w.finish(false);
  }

  /**
   * Команды tools/devices.js (через admin.sock или, если сервер остановлен, напрямую): list, remove <id>, owner <id>.
   * Выход, если владелец потерян или телефон не отвечает: сам сервер этих команд по сети не принимает.
   */
  function admin({ cmd, id } = {}) {
    if (cmd === 'list') {
      return { ok: true, devices: store.devices.map((d) => ({ id: d.id, name: d.name, pairedAt: d.pairedAt, lastSeen: d.lastSeen || null, owner: isOwner(d) })) };
    }
    if (cmd !== 'remove' && cmd !== 'owner') return { ok: false, error: 'command' };
    if (!deviceById(id)) return { ok: false, error: 'not_found' };
    if (cmd === 'remove') removeDevice(id);
    else if (store.devices[0]?.id !== id) {
      store.setOwner(id);
      ownerChanged(deviceById(id), 'назначен командой tools/devices.js');
      broadcastState();
    }
    return { ok: true };
  }

  /** setupCode() — текущий код настройки (null, когда телефоны есть); нужен тестам. */
  return { handler, store, startTimers, stop, tick, admin, setupCode: () => setup.code };
}

/** Слушать порт: tls = {cert, key} (PEM) — HTTPS, иначе HTTP. Закрытие сервера останавливает и app. */
export function listen(app, { port = 8790, host = '0.0.0.0', tls = null } = {}) {
  const onRequest = (req, res) => { app.handler(req, res); };
  const server = tls ? https.createServer({ cert: tls.cert, key: tls.key }, onRequest) : http.createServer(onRequest);
  server.headersTimeout = 20000;
  server.requestTimeout = 30000;
  const origClose = server.close.bind(server);
  server.close = (cb) => { app.stop(); app.adminServer?.close(); server.closeAllConnections?.(); return origClose(cb); };
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(port, host, () => {
      server.off('error', reject);
      resolve({ server, app, port: server.address().port });
    });
  });
}

/** Отвечает ли кто-то на сокете (другой процесс pc-bridge на той же папке). */
function socketAnswers(file) {
  return new Promise((resolve) => {
    const c = net.connect(file);
    const done = (v) => { c.destroy(); resolve(v); };
    c.setTimeout(1000, () => done(false));
    c.on('connect', () => done(true));
    c.on('error', () => done(false));
  });
}

function listenOn(server, file) {
  return new Promise((resolve, reject) => {
    const old = process.umask(0o177); // сокет сразу 600
    server.once('error', reject);
    server.listen(file, () => { server.off('error', reject); resolve(); });
    process.umask(old);
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/**
 * Занять <data>/admin.sock — он же замок папки данных: пока сокет слушает живой процесс (сервер или tools/devices.js
 * без сервера), второй не запустится и файлы не тронет. bind атомарен: из двух одновременных побеждает один.
 * EADDRINUSE: если на сокете отвечают — папка занята (ошибка); если нет (процесс убит, файл остался) — файл
 * старый: убираем его и занимаем заново. Уборку старого файла делает только один процесс за раз
 * (<data>/admin.sock.takeover — атомарный mkdir), иначе второй мог бы удалить уже свежий сокет первого.
 */
export async function claimAdminSocket(dir, onConnection) {
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  const file = path.join(dir, 'admin.sock');
  const takeover = file + '.takeover';
  const busy = () => new Error(`папка данных ${dir} занята: на ${file} отвечает другой процесс pc-bridge (сервер уже запущен?)`);
  // Хозяин метки держит её не дольше одной проверки сокета (1 с); метка старше 3 с — от процесса, умершего посреди
  // уборки. Ждём до 15 с, чтобы такая метка успела устареть, а не падаем сразу.
  const deadline = Date.now() + 15000;
  while (Date.now() < deadline) {
    const server = net.createServer(onConnection);
    try {
      await listenOn(server, file);
      fs.chmodSync(file, 0o600);
      return server;
    } catch (e) {
      if (e.code !== 'EADDRINUSE') throw e;
    }
    if (await socketAnswers(file)) throw busy();
    try { fs.mkdirSync(takeover, { mode: 0o700 }); } catch (e) {
      if (e.code !== 'EEXIST') throw e;
      // Старый файл уже убирает другой процесс; его метка старше 3 с — он умер посреди уборки.
      try { if (Date.now() - fs.statSync(takeover).mtimeMs > 3000) fs.rmSync(takeover, { recursive: true, force: true }); } catch { /* уже убрана */ }
      await sleep(20 + Math.random() * 30);
      continue;
    }
    try {
      if (await socketAnswers(file)) throw busy(); // пока ждали — занял другой
      fs.rmSync(file, { force: true });
      const fresh = net.createServer(onConnection);
      try {
        await listenOn(fresh, file);
        fs.chmodSync(file, 0o600);
        return fresh;
      } catch (e) { if (e.code !== 'EADDRINUSE') throw e; }
    } finally { fs.rmSync(takeover, { recursive: true, force: true }); }
  }
  throw new Error('не удалось занять ' + file);
}

/** Обработчик сокета команд: одна строка JSON в каждую сторону; handle(msg) → ответ. */
export function adminConnection(handle) {
  return (sock) => {
    let buf = '';
    sock.setEncoding('utf8');
    sock.setTimeout(5000, () => sock.destroy());
    sock.on('data', (d) => {
      buf += d;
      if (buf.length > 4096) { sock.destroy(); return; }
      const i = buf.indexOf('\n');
      if (i < 0) return;
      let out;
      try { out = handle(JSON.parse(buf.slice(0, i))); } catch { out = { ok: false, error: 'bad_request' }; }
      sock.end(JSON.stringify(out) + '\n');
    });
    sock.on('error', () => {});
  };
}

/**
 * Занять папку данных (admin.sock — сокет команд tools/devices.js и замок), создать app и запустить таймеры.
 * Папка занята другим процессом — ошибка, файлы не тронуты. Остальные параметры — как у createApp.
 */
export async function openApp({ dataDir = './data', ...opts } = {}) {
  const dir = path.resolve(dataDir);
  let app = null;
  const admin = await claimAdminSocket(dir, adminConnection((msg) => (app ? app.admin(msg) : { ok: false, error: 'starting' })));
  admin.on('error', (e) => console.error('pc-bridge: admin.sock: ' + e.message));
  admin.unref();
  try {
    app = createApp({ dataDir: dir, ...opts });
  } catch (e) { admin.close(); throw e; }
  app.adminServer = admin;
  app.startTimers();
  return app;
}

/** Создать app и запустить один сервер (HTTP или, с tls, HTTPS) и сокет команд. Остальные параметры — как у createApp. */
export async function startServer({ port = 8790, host = '0.0.0.0', dataDir = './data', tls = null, ...opts } = {}) {
  const app = await openApp({ dataDir, ...opts });
  try { return await listen(app, { port, host, tls }); } catch (e) { app.stop(); app.adminServer?.close(); throw e; }
}
