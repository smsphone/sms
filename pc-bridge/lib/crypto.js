// Криптография протокола phonepc1 (см. PROTOCOL.md).
// P-256 ECDH → Z (X-координата), HKDF-SHA256 → ключ K и код сверки, AES-256-GCM для конвертов.
import crypto from 'node:crypto';

export const CURVE = 'prime256v1';
export const INFO_KEY = 'phonepc1 key';
export const INFO_SAS = 'phonepc1 sas';
export const NONCE_LEN = 12;
export const TAG_LEN = 16;

const B64URL_RE = /^[A-Za-z0-9_-]*={0,2}$/;

/** Байты → base64url без '='. */
export function b64u(buf) {
  return Buffer.from(buf).toString('base64url');
}

/** base64url (допускаем хвостовые '=') → Buffer; мусор → null. */
export function unb64u(s) {
  if (typeof s !== 'string' || !B64URL_RE.test(s)) return null;
  return Buffer.from(s.replace(/=+$/, ''), 'base64url');
}

/** Новая пара ключей сервера. priv — 32 байта, pub — несжатая точка 65 байт. */
export function newKeyPair(privHex) {
  const ecdh = crypto.createECDH(CURVE);
  if (privHex) ecdh.setPrivateKey(Buffer.from(privHex, 'hex'));
  else ecdh.generateKeys();
  return { ecdh, priv: ecdh.getPrivateKey(), pub: ecdh.getPublicKey(null, 'uncompressed') };
}

/** Проверка формы открытого ключа: 65 байт, начинается с 0x04. Сама точка проверяется в computeSecret. */
export function isUncompressedPoint(buf) {
  return Buffer.isBuffer(buf) && buf.length === 65 && buf[0] === 0x04;
}

/** Z = X-координата общей точки (32 байта). Неверная точка → исключение. */
export function sharedSecret(ecdh, peerPub) {
  if (!isUncompressedPoint(peerPub)) throw new Error('bad point');
  const z = ecdh.computeSecret(peerPub);
  if (z.length !== 32) throw new Error('bad secret');
  return z;
}

export function hkdf(ikm, salt, info, len) {
  return Buffer.from(crypto.hkdfSync('sha256', ikm, salt, Buffer.from(info, 'utf8'), len));
}

/** K и код сверки. salt = phonePub || serverPub. */
export function deriveKeys(z, phonePub, serverPub) {
  const salt = Buffer.concat([phonePub, serverPub]);
  const k = hkdf(z, salt, INFO_KEY, 32);
  const sasRaw = hkdf(z, salt, INFO_SAS, 4);
  const sas = String(sasRaw.readUInt32BE(0) % 1000000).padStart(6, '0');
  return { salt, k, sasRaw, sas };
}

/** Зашифровать объект (или строку/Buffer) → {n, c}. nonce можно задать только для тестов. */
export function seal(k, aad, plain, nonce = crypto.randomBytes(NONCE_LEN)) {
  const data = Buffer.isBuffer(plain) ? plain : Buffer.from(typeof plain === 'string' ? plain : JSON.stringify(plain), 'utf8');
  const cipher = crypto.createCipheriv('aes-256-gcm', k, nonce, { authTagLength: TAG_LEN });
  cipher.setAAD(Buffer.from(aad, 'utf8'));
  const ct = Buffer.concat([cipher.update(data), cipher.final(), cipher.getAuthTag()]);
  return { n: b64u(nonce), c: b64u(ct) };
}

/** Расшифровать {n, c} → Buffer открытого текста или null (неверный тег, формат, AAD). */
export function open(k, aad, n, c) {
  const nonce = unb64u(n);
  const ct = unb64u(c);
  if (!nonce || nonce.length !== NONCE_LEN || !ct || ct.length < TAG_LEN) return null;
  try {
    const decipher = crypto.createDecipheriv('aes-256-gcm', k, nonce, { authTagLength: TAG_LEN });
    decipher.setAAD(Buffer.from(aad, 'utf8'));
    decipher.setAuthTag(ct.subarray(ct.length - TAG_LEN));
    return Buffer.concat([decipher.update(ct.subarray(0, ct.length - TAG_LEN)), decipher.final()]);
  } catch {
    return null;
  }
}

/** SHA-256 → Buffer (32 байта). */
export function sha256(buf) {
  return crypto.createHash('sha256').update(buf).digest();
}

export function sha256hex(s) {
  return crypto.createHash('sha256').update(s).digest('hex');
}

export function randomToken(bytes = 32) {
  return b64u(crypto.randomBytes(bytes));
}

/** Сравнение строк за постоянное время (длина не скрывается — она и так публична). */
export function safeEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const ba = Buffer.from(a, 'utf8');
  const bb = Buffer.from(b, 'utf8');
  if (ba.length !== bb.length) return false;
  return crypto.timingSafeEqual(ba, bb);
}

/** Сравнение буферов за постоянное время. */
export function safeEqualBuf(a, b) {
  if (!Buffer.isBuffer(a) || !Buffer.isBuffer(b) || a.length !== b.length) return false;
  return crypto.timingSafeEqual(a, b);
}

/** Случайный 6-значный код (равномерно). */
/** Код настройки первого телефона: 8 цифр. */
export function randomCode8() {
  return String(crypto.randomInt(0, 100000000)).padStart(8, '0');
}

export const INFO_HEADER = 'phonepc1 header';

/** Ключ подписи заголовка X-Phonepc-Auth: HKDF-SHA256(K, пустая соль, "phonepc1 header"). */
export function headerKey(k) {
  return hkdf(k, Buffer.alloc(0), INFO_HEADER, 32);
}

/** Подпись заголовка: HMAC-SHA256(headerKey, "METHOD|path|ts|contentLength"). */
export function headerMac(hk, method, path, ts, length) {
  return crypto.createHmac('sha256', hk).update(`${method}|${path}|${ts}|${length}`, 'utf8').digest();
}

export function randomCode6() {
  return String(crypto.randomInt(0, 1000000)).padStart(6, '0');
}

export const AAD = {
  request: (path) => 'phonepc1 ' + path,
  // Ответ привязан к запросу: n — nonce запроса ровно в том виде, как его прислал телефон.
  response: (path, n) => 'phonepc1 resp ' + path + ' ' + n,
};
