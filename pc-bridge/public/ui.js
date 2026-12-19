// Общие помощники интерфейса: иконки, создание элементов, API, уведомления, даты, диалоги.
// Весь текст от телефона выводится только через textContent.

export const API = '/api/v1';

// ---------- иконки (пути Material Icons, Apache 2.0) ----------

export const ICONS = {
  phone: 'M16 1H8C6.34 1 5 2.34 5 4v16c0 1.66 1.34 3 3 3h8c1.66 0 3-1.34 3-3V4c0-1.66-1.34-3-3-3zm-2 20h-4v-1h4v1zm3.25-3H6.75V4h10.5v14z',
  sms: 'M20 2H4c-1.1 0-1.99.9-1.99 2L2 22l4-4h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zM9 11H7V9h2v2zm4 0h-2V9h2v2zm4 0h-2V9h2v2z',
  call: 'M6.62 10.79c1.44 2.83 3.76 5.14 6.59 6.59l2.2-2.2c.27-.27.67-.36 1.02-.24 1.12.37 2.33.57 3.57.57.55 0 1 .45 1 1V20c0 .55-.45 1-1 1-9.39 0-17-7.61-17-17 0-.55.45-1 1-1h3.5c.55 0 1 .45 1 1 0 1.25.2 2.45.57 3.57.11.35.03.74-.25 1.02l-2.2 2.2z',
  missed: 'M6.5 5.5L12 11l7-7-1-1-6 6-4.5-4.5H11V3H5v6h1.5V5.5zm17.21 11.17C20.66 13.78 16.54 12 12 12 7.46 12 3.34 13.78.29 16.67c-.18.18-.29.43-.29.71s.11.53.29.71l2.48 2.48c.18.18.43.29.71.29.27 0 .52-.11.7-.28.79-.74 1.69-1.36 2.66-1.85.33-.16.56-.5.56-.9v-3.1c1.45-.48 3-.73 4.6-.73 1.6 0 3.15.25 4.6.72v3.1c0 .39.23.74.56.9.98.49 1.87 1.12 2.67 1.85.18.18.43.28.7.28.28 0 .53-.11.71-.29l2.48-2.48c.18-.18.29-.43.29-.71s-.12-.52-.3-.7z',
  settings: 'M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58c.18-.14.23-.41.12-.61l-1.92-3.32c-.12-.22-.37-.29-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54c-.04-.24-.24-.41-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58c-.18.14-.23.41-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z',
  close: 'M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z',
  copy: 'M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z',
  search: 'M15.5 14h-.79l-.28-.27C15.41 12.59 16 11.11 16 9.5 16 5.91 13.09 3 9.5 3S3 5.91 3 9.5 5.91 16 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zm-6 0C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z',
  sweep: 'M15 16h4v2h-4zm0-8h7v2h-7zm0 4h6v2h-6zM3 18c0 1.1.9 2 2 2h6c1.1 0 2-.9 2-2V8H3v10zM14 5h-3l-1-1H6L5 5H2v2h12z',
  logout: 'M17 7l-1.41 1.41L18.17 11H8v2h10.17l-2.58 2.58L17 17l5-5zM4 5h8V3H4c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h8v-2H4V5z',
  key: 'M12.65 10C11.83 7.67 9.61 6 7 6c-3.31 0-6 2.69-6 6s2.69 6 6 6c2.61 0 4.83-1.67 5.65-4H17v4h4v-4h2v-4H12.65zM7 14c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2z',
  chat: 'M20 2H4c-1.1 0-2 .9-2 2v18l4-4h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm0 14H5.17L4 17.17V4h16v12zM7 9h10v2H7zm0-3h10v2H7zm0 6h7v2H7z',
  feed: 'M3 13h2v-2H3v2zm0 4h2v-2H3v2zm0-8h2V7H3v2zm4 4h14v-2H7v2zm0 4h14v-2H7v2zM7 7v2h14V7H7z',
  send: 'M2.01 21L23 12 2.01 3 2 10l15 2-15 2z',
  back: 'M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z',
  done: 'M18 7l-1.41-1.41-6.34 6.34 1.41 1.41L18 7zm4.24-1.41L11.66 16.17 7.48 12l-1.41 1.41L11.66 19l12-12-1.42-1.41zM.41 13.41L6 19l1.41-1.41L1.83 12 .41 13.41z',
  trash: 'M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z',
  edit: 'M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34a.9959.9959 0 0 0-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z',
  spam: 'M15.73 3H8.27L3 8.27v7.46L8.27 21h7.46L21 15.73V8.27L15.73 3zM12 17.3c-.72 0-1.3-.58-1.3-1.3 0-.72.58-1.3 1.3-1.3.72 0 1.3.58 1.3 1.3 0 .72-.58 1.3-1.3 1.3zm1-4.3h-2V7h2v6z',
  inbox: 'M19 3H4.99c-1.11 0-1.98.89-1.98 2L3 19c0 1.1.88 2 1.99 2H19c1.1 0 2-.9 2-2V5c0-1.11-.9-2-2-2zm0 12h-4c0 1.66-1.35 3-3 3s-3-1.34-3-3H4.99V5H19v10z',
  check: 'M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z',
  person: 'M12 12c2.21 0 4-1.79 4-4s-1.79-4-4-4-4 1.79-4 4 1.79 4 4 4zm0 2c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z',
  bank: 'M4 10v7h3v-7H4zm6 0v7h3v-7h-3zM2 22h19v-3H2v3zm14-12v7h3v-7h-3zm-4.5-9L2 6v2h19V6l-9.5-5z',
  verified: 'M12 1L3 5v6c0 5.55 3.84 10.74 9 12 5.16-1.26 9-6.45 9-12V5l-9-4zm-2 16l-4-4 1.41-1.41L10 14.17l6.59-6.59L18 9l-8 8z',
  link: 'M3.9 12c0-1.71 1.39-3.1 3.1-3.1h4V7H7c-2.76 0-5 2.24-5 5s2.24 5 5 5h4v-1.9H7c-1.71 0-3.1-1.39-3.1-3.1zM8 13h8v-2H8v2zm9-6h-4v1.9h4c1.71 0 3.1 1.39 3.1 3.1s-1.39 3.1-3.1 3.1h-4V17h4c2.76 0 5-2.24 5-5s-2.24-5-5-5z',
};

const SVG_NS = 'http://www.w3.org/2000/svg';

export function icon(name, cls = 'icon') {
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('class', cls);
  const path = document.createElementNS(SVG_NS, 'path');
  path.setAttribute('d', ICONS[name]);
  path.setAttribute('fill', 'currentColor');
  svg.append(path);
  return svg;
}

/** Создать элемент. Строки детей — текстовые узлы (никакого innerHTML). */
export function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === null || v === undefined || v === false) continue;
    if (k === 'class') el.className = v;
    else if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k === 'text') el.textContent = v;
    else el.setAttribute(k, v === true ? '' : v);
  }
  for (const c of children.flat()) {
    if (c === null || c === undefined || c === false) continue;
    el.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return el;
}

export const $ = (id) => document.getElementById(id);

// ---------- аватар отправителя ----------

const LOGO_RE = /^(logos|orglogos)\/[a-z0-9_.-]+\.png$/;
const missingLogos = new Set(); // логотипы, которых нет на сервере: больше не запрашиваем
const AV_TONES = ['p', 's', 't']; // primary / secondary / tertiary container, как в приложении

/** String.hashCode() из Java: тот же цвет буквы, что у этого отправителя в приложении. */
function javaHash(s) {
  let x = 0;
  for (let i = 0; i < s.length; i++) x = (Math.imul(31, x) + s.charCodeAt(i)) | 0;
  return x & 0x7fffffff;
}

/**
 * Круглый аватар: логотип (logos/… или orglogos/…, если файл есть на сервере), иначе цветной круг
 * с первой буквой имени (цвет стабилен для номера/имени), иначе значок человека.
 * size: 'sm' 32 px, 'md' 40 px (по умолчанию), 'lg' 56 px.
 */
export function avatar({ logo, name, address }, size = 'md') {
  const key = String(address || name || '');
  const el = h('span', { class: `av av-${size} av-${AV_TONES[javaHash(key) % AV_TONES.length]}`, 'aria-hidden': 'true' });
  const src = name || (address && /\p{L}/u.test(address) ? address : '');
  const letter = (String(src).match(/\p{L}|\p{N}/u) || [''])[0].toUpperCase();
  el.append(letter ? h('span', { class: 'av-letter', text: letter }) : icon('person'));
  if (typeof logo === 'string' && LOGO_RE.test(logo) && !missingLogos.has(logo)) {
    const img = h('img', { class: 'av-img', src: '/logos/' + logo, alt: '', decoding: 'async', loading: 'lazy' });
    img.addEventListener('load', () => el.classList.add('has-logo'));
    img.addEventListener('error', () => { missingLogos.add(logo); img.remove(); }); // файла нет — остаётся буква
    el.append(img);
  }
  return el;
}

/** Галочка выбранного фильтра (видна только у нажатого чипа). */
export const chipCheck = () => icon('check', 'icon chip-check');

// ---------- API ----------

export class ApiError extends Error {
  constructor(status, code) { super(code); this.status = status; this.code = code; }
}

export async function api(method, path, body, signal) {
  const opts = { method, headers: {}, credentials: 'same-origin', cache: 'no-store', signal };
  if (body !== undefined) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body);
  }
  let res;
  try { res = await fetch(API + path, opts); } catch (e) { throw new ApiError(0, e && e.name === 'AbortError' ? 'abort' : 'network'); }
  let data = null;
  try { data = await res.json(); } catch { /* пусто */ }
  if (!res.ok) throw new ApiError(res.status, data && data.error || 'http');
  return data;
}

export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------- общие элементы ----------

let snackTimer = 0;
export function snack(text) {
  const el = $('snackbar');
  el.textContent = text;
  el.classList.add('show');
  clearTimeout(snackTimer);
  snackTimer = setTimeout(() => el.classList.remove('show'), 3000);
}

export const groupCode = (c) => (c && c.length === 6 ? c.slice(0, 3) + ' ' + c.slice(3) : c || '');

export function setTopbar(title, sub, actions = [], tabs = []) {
  $('topbar-tabs').replaceChildren(...tabs);
  $('brand-title').textContent = title;
  $('brand-sub').replaceChildren(...(Array.isArray(sub) ? sub : [sub || '']));
  $('topbar-actions').replaceChildren(...actions);
}

export function iconButton(name, label, onclick, cls = '') {
  return h('button', { class: 'icon-btn ' + cls, type: 'button', title: label, 'aria-label': label, onclick }, icon(name));
}

$('brand-icon').append(icon('phone'));

export function dayKey(ts) {
  const d = new Date(ts);
  return `${d.getFullYear()}-${d.getMonth()}-${d.getDate()}`;
}

export function dayLabel(ts) {
  const now = new Date();
  const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1);
  if (dayKey(ts) === dayKey(now.getTime())) return 'Сегодня';
  if (dayKey(ts) === dayKey(yesterday.getTime())) return 'Вчера';
  const d = new Date(ts);
  const opts = { day: 'numeric', month: 'long', weekday: 'long' };
  if (d.getFullYear() !== now.getFullYear()) opts.year = 'numeric';
  const s = d.toLocaleDateString('ru-RU', opts);
  return s.charAt(0).toUpperCase() + s.slice(1);
}

export const timeHM = (ts) => new Date(ts).toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit' });

/** «был …» для телефона. */
export function seenText(ts) {
  if (!ts) return 'ещё не был на связи';
  const diff = Date.now() - ts;
  if (diff < 2 * 60000) return 'был только что';
  if (diff < 60 * 60000) return `был ${Math.round(diff / 60000)} мин назад`;
  if (dayKey(ts) === dayKey(Date.now())) return `был сегодня в ${timeHM(ts)}`;
  const y = new Date();
  y.setDate(y.getDate() - 1);
  if (dayKey(ts) === dayKey(y.getTime())) return `был вчера в ${timeHM(ts)}`;
  const d = new Date(ts);
  const opts = { day: 'numeric', month: 'long' };
  if (d.getFullYear() !== new Date().getFullYear()) opts.year = 'numeric';
  return 'был ' + d.toLocaleDateString('ru-RU', opts);
}
export async function copyText(text) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      snack('Скопировано');
      return;
    }
  } catch { /* попробуем запасной способ */ }
  const ta = h('textarea', { class: 'offscreen', readonly: true });
  ta.value = text;
  document.body.append(ta);
  ta.select();
  ta.setSelectionRange(0, text.length);
  let ok = false;
  try { ok = document.execCommand('copy'); } catch { ok = false; }
  ta.remove();
  snack(ok ? 'Скопировано' : 'Не удалось скопировать — выделите код вручную');
}

export function confirmDialog(text, okLabel) {
  return new Promise((resolve) => {
    const dlg = h('dialog', { class: 'dialog' },
      h('h2', { text }),
      h('div', { class: 'dialog-actions' },
        h('button', { class: 'btn text', type: 'button', value: 'no', onclick: () => dlg.close('no') }, 'Отмена'),
        h('button', { class: 'btn filled danger', type: 'button', onclick: () => dlg.close('yes') }, okLabel),
      ),
    );
    dlg.addEventListener('close', () => { resolve(dlg.returnValue === 'yes'); dlg.remove(); });
    document.body.append(dlg);
    dlg.showModal();
  });
}

