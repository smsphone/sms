// Логотипы отправителей: тот же путь к ресурсу, что в приложениях телефона ("logos/x.png", "orglogos/y.png").
// Файлы сервер берёт из public/logos/<папка>/ (их копирует tools/copy-logos.sh); без них страница рисует букву.
import fs from 'node:fs/promises';
import path from 'node:path';

export const LOGO_RE = /^(logos|orglogos)\/[a-z0-9_.-]+\.png$/;
const URL_RE = /^\/logos\/((?:logos|orglogos)\/[a-z0-9_.-]+\.png)$/;
const CACHE_MAX = 512; // файлов в памяти

/** Поле logo от телефона: путь по образцу или null. */
export function normLogo(v) {
  return typeof v === 'string' && v.length <= 128 && LOGO_RE.test(v) ? v : null;
}

/** Раздача /logos/<папка>/<файл>.png. Возвращает обработчик (req, res, pathname) → true, если запрос его. */
export function logoServer(publicDir) {
  const root = path.join(publicDir, 'logos');
  const cache = new Map(); // путь → Buffer (промахи не кэшируем: файлы могут скопировать позже)
  return async function serve(req, res, pathname) {
    const m = URL_RE.exec(pathname);
    if (!m || (req.method !== 'GET' && req.method !== 'HEAD')) return false;
    let body = cache.get(m[1]);
    if (!body) {
      try {
        body = await fs.readFile(path.join(root, m[1]));
      } catch {
        res.writeHead(404, { 'Content-Type': 'application/json; charset=utf-8' });
        res.end('{"error":"not_found"}');
        return true;
      }
      if (cache.size >= CACHE_MAX) cache.delete(cache.keys().next().value);
      cache.set(m[1], body);
    }
    res.writeHead(200, { 'Content-Type': 'image/png', 'Content-Length': body.length, 'Cache-Control': 'public, max-age=604800' });
    res.end(req.method === 'HEAD' ? undefined : body);
    return true;
  };
}
