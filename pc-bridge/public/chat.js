// «Переписка»: диалоги и сообщения с телефонов, отправка SMS и другие команды с ПК.
// Весь текст с телефона выводится только через textContent.
import { icon, h, api, snack, iconButton, dayKey, dayLabel, timeHM, copyText, confirmDialog, avatar, chipCheck } from './ui.js';

const PAGE = 50;
const GROUP_GAP = 10 * 60000; // сообщения ближе 10 минут — одна группа
const DONE_KEEP_MS = 60000; // сколько показывать «отправлено», если SMS ещё не пришла с телефона

// ---------- счётчик SMS ----------

const GSM_BASIC = '@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !"#¤%&\'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà';
const GSM_EXT = '^{}\\[~]|€';

/** Символы и число частей SMS: GSM-7 — 160 / 153 на часть, иначе UCS-2 — 70 / 67. */
export function smsInfo(text) {
  let septets = 0;
  let gsm = true;
  for (const ch of text) {
    if (GSM_BASIC.includes(ch)) septets += 1;
    else if (GSM_EXT.includes(ch)) septets += 2;
    else { gsm = false; break; }
  }
  if (gsm) {
    const parts = septets === 0 ? 0 : septets <= 160 ? 1 : Math.ceil(septets / 153);
    return { gsm, chars: septets, parts, cap: parts <= 1 ? 160 : parts * 153 };
  }
  const units = text.length; // UTF-16, как считает телефон
  const parts = units <= 70 ? 1 : Math.ceil(units / 67);
  return { gsm, chars: units, parts, cap: parts <= 1 ? 70 : parts * 67 };
}

/** Номер для сравнения: последние 10 цифр, буквенные отправители — как есть. */
export function normAddr(a) {
  const s = String(a || '').trim();
  const digits = s.replace(/\D/g, '');
  if (digits.length >= 10 && /^[\d\s()+\-.]+$/.test(s)) return digits.slice(-10);
  return s.toLowerCase();
}

function shortTime(ts) {
  const now = new Date();
  if (dayKey(ts) === dayKey(now.getTime())) return timeHM(ts);
  const y = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1);
  if (dayKey(ts) === dayKey(y.getTime())) return 'вчера';
  const d = new Date(ts);
  if (d.getFullYear() === now.getFullYear()) return d.toLocaleDateString('ru-RU', { day: 'numeric', month: 'short' }).replace('.', '');
  return d.toLocaleDateString('ru-RU');
}

const isOut = (m) => m.type !== 'in';
const newestFirst = (a, b) => (b.at - a.at) || (Number(b.mid) - Number(a.mid)) || 0;
const STATE_TEXT = { queued: 'в очереди', delivered: 'отправляется…', done: 'отправлено' };
/** Итог команды «подтвердите на телефоне»: телефон принял её, но выполнит только после подтверждения человеком. */
const needsConfirm = (c) => !!c.result && c.result.needsConfirm === true;
const TYPE_TEXT = { send: 'Отправка SMS', read: 'Отметка «прочитано»', delete: 'Удаление', call: 'Звонок', resync: 'Обновление переписки' };

export class Messenger {
  /**
   * host — лента (Feed): devices, devMap, devChip(e), deviceName(id), command(device, type, args), callNumber(device, number).
   */
  constructor(host) {
    this.host = host;
    this.threads = [];
    this.loaded = false;
    this.folder = 'inbox';
    this.query = '';
    this.hits = null; // результаты поиска по сообщениям
    this.cur = null; // {device, thread, address, name}
    this.msgs = new Map();
    this.more = false;
    this.loadingOlder = false;
    this.pending = new Map(); // id команды send → {id, device, address, text, state, error, mid, at, doneAt}
    this.mine = new Map(); // id → type: команды, отправленные с этой вкладки
    this.early = new Map(); // id → событие command, пришедшее раньше ответа на POST
    this.visible = false;
    this.build();
  }

  // ---------- разметка ----------

  build() {
    this.search = h('input', { class: 'search-input', type: 'search', placeholder: 'Поиск по переписке', 'aria-label': 'Поиск по переписке', autocomplete: 'off', spellcheck: 'false' });
    let searchTimer = 0;
    this.search.addEventListener('input', () => {
      this.query = this.search.value.trim();
      clearTimeout(searchTimer);
      searchTimer = setTimeout(() => this.runSearch(), 300);
      this.renderList();
    });
    const newBtn = h('button', { class: 'btn filled', type: 'button' }, icon('edit'), 'Новое сообщение');
    newBtn.addEventListener('click', () => this.openNew());

    this.inboxTab = h('button', { class: 'chip', type: 'button', 'aria-pressed': 'true' }, chipCheck(), icon('inbox'), 'Диалоги');
    this.spamTab = h('button', { class: 'chip', type: 'button', 'aria-pressed': 'false' }, chipCheck(), icon('spam'), 'Спам');
    this.inboxTab.addEventListener('click', () => this.setFolder('inbox'));
    this.spamTab.addEventListener('click', () => this.setFolder('spam'));

    this.listEl = h('div', { class: 'thread-list', role: 'list' });
    this.side = h('aside', { class: 'chat-side' },
      h('div', { class: 'chat-side-top' }, h('label', { class: 'search' }, icon('search'), this.search), newBtn),
      h('div', { class: 'chips folder-chips' }, this.inboxTab, this.spamTab),
      this.listEl);

    this.mainEl = h('section', { class: 'chat-main' });
    this.el = h('div', { class: 'chat', hidden: true }, this.side, this.mainEl);
    this.renderMain();
  }

  show() {
    this.visible = true;
    this.el.hidden = false;
    if (!this.loaded) this.reload();
  }

  hide() {
    this.visible = false;
    this.el.hidden = true;
  }

  stop() {
    clearTimeout(this.syncTimer);
  }

  setFolder(f) {
    this.folder = f;
    this.inboxTab.setAttribute('aria-pressed', String(f === 'inbox'));
    this.spamTab.setAttribute('aria-pressed', String(f === 'spam'));
    this.renderList();
  }

  // ---------- данные ----------

  async reload() {
    try {
      const r = await api('GET', '/threads');
      this.threads = r.threads;
      this.loaded = true;
    } catch (e) {
      if (e.status === 401) { this.host.sessionLost(); return; }
      snack('Не удалось загрузить переписку');
      return;
    }
    this.adoptVirtual();
    this.renderList();
    if (this.cur && this.cur.thread !== null) await this.refreshCurrent();
    else this.renderMain();
  }

  /** Открыт «новый диалог» по номеру, а с телефона пришёл настоящий — переключаемся на него. */
  adoptVirtual() {
    if (!this.cur || this.cur.thread !== null) return;
    const t = this.findThread(this.cur.device, this.cur.address);
    if (t) this.cur = { device: t.device, thread: t.thread, address: t.address, name: t.name };
  }

  findThread(device, address) {
    const key = normAddr(address);
    return this.threads.find((t) => t.device === device && normAddr(t.address) === key)
      || (device ? null : this.threads.find((t) => normAddr(t.address) === key));
  }

  curThread() {
    if (!this.cur || this.cur.thread === null) return null;
    return this.threads.find((t) => t.device === this.cur.device && t.thread === this.cur.thread) || null;
  }

  /** SSE sync: перечитать список диалогов и, если затронут, открытый диалог (с небольшой задержкой — пачки идут подряд). */
  onSync(ev) {
    if (!this.loaded) return;
    this.syncQueue = this.syncQueue || { reset: false, devices: new Set(), threads: new Set() };
    if (ev.reset) this.syncQueue.reset = true;
    this.syncQueue.devices.add(ev.device);
    for (const t of ev.threads || []) this.syncQueue.threads.add(`${ev.device}:${t}`);
    clearTimeout(this.syncTimer);
    this.syncTimer = setTimeout(() => this.flushSync(), 300);
  }

  async flushSync() {
    const q = this.syncQueue;
    this.syncQueue = null;
    if (!q) return;
    const curKey = this.cur ? `${this.cur.device}:${this.cur.thread}` : null;
    const touchesCur = this.cur && q.devices.has(this.cur.device) && (q.reset || q.threads.has(curKey) || this.cur.thread === null);
    try {
      this.threads = (await api('GET', '/threads')).threads;
    } catch (e) {
      if (e.status === 401) this.host.sessionLost();
      return;
    }
    const wasVirtual = this.cur && this.cur.thread === null;
    this.adoptVirtual();
    this.renderList();
    if (this.cur && this.cur.thread !== null && (touchesCur || wasVirtual)) await this.refreshCurrent();
    else this.renderMain();
  }

  async openThread(device, thread) {
    const t = this.threads.find((x) => x.device === device && x.thread === thread);
    this.cur = { device, thread, address: t ? t.address : '', name: t ? t.name : null };
    this.msgs = new Map();
    this.more = false;
    this.el.classList.add('show-thread');
    this.renderList();
    this.renderMain();
    await this.refreshCurrent(true);
  }

  /** Открыть диалог по телефону и номеру (кнопка «Ответить» в ленте, новое сообщение). */
  async openAddress(device, address) {
    if (!this.loaded) await this.reload();
    const t = this.findThread(device, address);
    if (t) return this.openThread(t.device, t.thread);
    this.cur = { device: device || (this.host.devices[0] && this.host.devices[0].id), thread: null, address, name: null };
    this.msgs = new Map();
    this.more = false;
    this.el.classList.add('show-thread');
    this.renderList();
    this.renderMain();
    this.focusCompose();
  }

  /** Перечитать первую страницу открытого диалога; удалённые с телефона сообщения убираем. */
  async refreshCurrent(scrollBottom = false) {
    const cur = this.cur;
    if (!cur || cur.thread === null) return;
    let r;
    try {
      r = await api('GET', `/threads/${encodeURIComponent(cur.device)}/${cur.thread}?limit=${PAGE}`);
    } catch (e) {
      if (e.status === 401) this.host.sessionLost();
      else if (e.status === 404) { this.cur = null; this.renderMain(); }
      return;
    }
    if (this.cur !== cur) return;
    const page = new Map(r.messages.map((m) => [m.mid, m]));
    const boundary = r.more && r.messages.length ? r.messages[r.messages.length - 1].at : -Infinity;
    for (const [mid, m] of this.msgs) if (m.at >= boundary && !page.has(mid)) this.msgs.delete(mid);
    for (const m of r.messages) this.msgs.set(m.mid, m);
    if (scrollBottom || this.msgs.size <= r.messages.length) this.more = r.more;
    const t = this.curThread();
    if (t) { cur.address = t.address; cur.name = t.name; }
    this.renderMain(scrollBottom ? 'bottom' : 'keep');
  }

  async loadOlder() {
    if (this.loadingOlder || !this.more || !this.cur || this.cur.thread === null) return;
    const cur = this.cur;
    const oldest = [...this.msgs.values()].sort(newestFirst).pop();
    if (!oldest) return;
    this.loadingOlder = true;
    try {
      const r = await api('GET', `/threads/${encodeURIComponent(cur.device)}/${cur.thread}?limit=${PAGE}&before=${oldest.at}`);
      if (this.cur !== cur) return;
      for (const m of r.messages) this.msgs.set(m.mid, m);
      this.more = r.more;
      this.renderMain('older');
    } catch (e) {
      if (e.status === 401) this.host.sessionLost();
    } finally {
      this.loadingOlder = false;
    }
  }

  async runSearch() {
    if (this.query.length < 2) { this.hits = null; this.renderList(); return; }
    const q = this.query;
    try {
      const r = await api('GET', '/search?q=' + encodeURIComponent(q));
      if (q !== this.query) return;
      this.hits = r.messages;
    } catch { this.hits = []; }
    this.renderList();
  }

  // ---------- команды ----------

  /**
   * Отправить команду. Событие SSE об её исполнении может прийти раньше ответа на POST
   * (телефон быстрый) — такие события копятся в this.early и проигрываются, когда id известен.
   */
  async command(device, type, args, deferReplay = false) {
    const id = await this.host.command(device, type, args);
    if (id) {
      this.mine.set(id, type);
      if (!deferReplay) this.replayEarly(id);
    }
    return id;
  }

  replayEarly(id) {
    const c = this.early.get(id);
    if (!c) return;
    this.early.delete(id);
    this.onCommand(c);
  }

  async send(device, address, text) {
    const id = await this.command(device, 'send', { address, text }, true);
    if (!id) return false;
    this.pending.set(id, { id, device, address, text, state: 'queued', error: null, mid: null, at: Date.now(), doneAt: 0 });
    this.replayEarly(id);
    this.renderMain('bottom');
    return true;
  }

  /** SSE command. */
  onCommand(c) {
    if (!this.pending.has(c.id) && !this.mine.has(c.id)) {
      // Может быть наша команда, ответ на POST которой ещё не пришёл: запомним последнее состояние.
      this.early.set(c.id, c);
      if (this.early.size > 50) this.early.delete(this.early.keys().next().value);
      return;
    }
    const p = this.pending.get(c.id);
    if (p) {
      p.state = c.state;
      p.error = c.error || null;
      if (c.result && typeof c.result.mid === 'string') p.mid = c.result.mid;
      p.confirm = c.state === 'done' && needsConfirm(c);
      if (c.state === 'done') p.doneAt = Date.now();
      this.renderMain('keep');
      if (c.state === 'done') setTimeout(() => this.renderMain('keep'), DONE_KEEP_MS + 500);
    }
    const type = this.mine.get(c.id);
    if (!type) return;
    if (c.state === 'failed') {
      snack(c.error || `${TYPE_TEXT[type] || 'Команда'}: не выполнено`);
      this.mine.delete(c.id);
    } else if (c.state === 'expired') {
      snack(`${TYPE_TEXT[type] || 'Команда'}: телефон не забрал её вовремя`);
      this.mine.delete(c.id);
    } else if (c.state === 'done' && needsConfirm(c)) {
      snack(`${TYPE_TEXT[type] || 'Команда'}: подтвердите на телефоне`);
      this.mine.delete(c.id);
    } else if (c.state === 'done') {
      if (type === 'call') snack('Телефон набирает номер');
      if (type === 'read') snack('Отмечено прочитанным на телефоне');
      if (type === 'delete') snack('Удалено на телефоне');
      if (type === 'resync') snack('Телефон выгружает переписку заново');
      this.mine.delete(c.id);
    }
  }

  // ---------- список диалогов ----------

  threadItem(t) {
    const title = t.name || t.address || 'Без номера';
    const active = this.cur && this.cur.device === t.device && this.cur.thread === t.thread;
    const preview = (isOut(t.last) ? 'Вы: ' : '') + (t.last.body || '').replace(/\s+/g, ' ');
    const top = h('div', { class: 'ti-top' }, h('span', { class: 'ti-name', text: title }), h('span', { class: 'ti-time', text: shortTime(t.last.at) }));
    const bottom = h('div', { class: 'ti-bottom' }, h('span', { class: 'ti-preview', text: preview }));
    if (this.host.devices.length > 1) bottom.append(this.host.devChip({ device: t.device }));
    if (t.unread) bottom.append(h('span', { class: 'unread', text: String(t.unread) }));
    const el = h('button', { class: 'thread-item' + (active ? ' active' : '') + (t.unread ? ' has-unread' : ''), type: 'button', role: 'listitem' },
      avatar({ logo: t.logo, name: t.name, address: t.address }),
      h('div', { class: 'ti-body' }, top, bottom));
    el.addEventListener('click', () => this.openThread(t.device, t.thread));
    return el;
  }

  renderList() {
    const spamCount = this.threads.filter((t) => t.tag === 'spam').length;
    this.spamTab.lastChild.textContent = spamCount ? `Спам (${spamCount})` : 'Спам';
    if (!this.loaded) { this.listEl.replaceChildren(h('div', { class: 'list-note' }, h('span', { class: 'spinner' }), 'Загружаем…')); return; }
    const q = this.query.toLowerCase();
    let list = this.threads.filter((t) => (this.folder === 'spam') === (t.tag === 'spam'));
    if (q) list = this.threads.filter((t) => (t.name || '').toLowerCase().includes(q) || (t.address || '').toLowerCase().includes(q));
    const out = [];
    if (q) out.push(h('div', { class: 'list-head', text: 'Диалоги' }));
    out.push(...list.map((t) => this.threadItem(t)));
    if (!list.length) {
      out.push(h('div', { class: 'list-note', text: q ? 'Нет диалогов с таким именем или номером' : this.folder === 'spam' ? 'В папке «Спам» пусто' : 'Диалогов пока нет' }));
    }
    if (q && this.hits) {
      out.push(h('div', { class: 'list-head', text: this.hits.length >= 100 ? 'Сообщения (первые 100)' : 'Сообщения' }));
      if (!this.hits.length) out.push(h('div', { class: 'list-note', text: 'Ничего не найдено' }));
      for (const m of this.hits) {
        const b = h('button', { class: 'thread-item hit', type: 'button' },
          h('div', { class: 'ti-body' },
            h('div', { class: 'ti-top' }, h('span', { class: 'ti-name', text: m.name || m.address || 'Без номера' }), h('span', { class: 'ti-time', text: shortTime(m.at) })),
            h('div', { class: 'ti-bottom' }, h('span', { class: 'ti-preview', text: (isOut(m) ? 'Вы: ' : '') + m.body.replace(/\s+/g, ' ') }))));
        b.addEventListener('click', () => this.openThread(m.device, m.thread));
        out.push(b);
      }
    }
    this.listEl.replaceChildren(...out);
  }

  // ---------- открытый диалог ----------

  noMirror() {
    return this.loaded && this.threads.length === 0;
  }

  renderMain(scroll) {
    if (!this.cur) {
      this.el.classList.remove('show-thread');
      const resync = h('button', { class: 'btn tonal', type: 'button' }, 'Запросить переписку с телефона');
      resync.addEventListener('click', () => {
        // Сессия не от владельца управляет только своим телефоном (scope).
        for (const d of this.host.devices) if (!this.host.scope || d.id === this.host.scope) this.command(d.id, 'resync', {});
      });
      this.mainEl.replaceChildren(this.noMirror()
        ? h('div', { class: 'chat-empty' },
          icon('chat', 'icon xl'),
          h('p', { class: 'lead', text: 'Переписки с телефона пока нет.' }),
          h('p', { text: 'Включите на телефоне: Настройки → Компьютер → Разрешить управление с ПК' }),
          h('p', { class: 'muted small', text: 'После этого телефон сам выгрузит SMS. Если включено, а переписки нет — запросите её заново.' }),
          resync)
        : h('div', { class: 'chat-empty' }, icon('chat', 'icon xl'), h('p', { class: 'muted', text: this.loaded ? 'Выберите диалог слева или напишите новое сообщение' : 'Загружаем…' })));
      return;
    }
    this.renderThread(scroll);
  }

  /** Пузырьки отправки, которые относятся к открытому диалогу. */
  pendingForCur() {
    const key = normAddr(this.cur.address);
    const now = Date.now();
    const out = [];
    for (const [id, p] of this.pending) {
      if (p.mid && this.msgs.has(p.mid)) { this.pending.delete(id); continue; } // пришла настоящая SMS
      if (p.state === 'done' && now - p.doneAt > DONE_KEEP_MS) { this.pending.delete(id); continue; }
      if (normAddr(p.address) === key) out.push(p);
    }
    return out.sort((a, b) => a.at - b.at);
  }

  renderThread(scroll = 'keep') {
    const cur = this.cur;
    const t = this.curThread();
    const unread = t ? t.unread : 0;
    const title = cur.name || cur.address || 'Без номера';
    const devName = this.host.deviceName(cur.device);

    const back = iconButton('back', 'К списку', () => { this.cur = null; this.renderList(); this.renderMain(); }, 'back-btn');
    const actions = h('div', { class: 'th-actions' });
    if (cur.thread !== null) {
      const read = h('button', { class: 'btn ' + (unread ? 'filled' : 'text'), type: 'button', title: 'Отметить диалог прочитанным на телефоне' }, icon('done'), unread ? `Прочитано (${unread})` : 'Прочитано');
      read.addEventListener('click', () => this.command(cur.device, 'read', { thread: cur.thread }));
      actions.append(read);
    }
    if (cur.address) {
      actions.append(h('button', { class: 'btn text', type: 'button', onclick: () => this.host.callNumber(cur.device, cur.address) }, icon('call'), 'Позвонить'));
    }
    if (cur.thread !== null) {
      const del = h('button', { class: 'btn text danger-text', type: 'button' }, icon('trash'), 'Удалить диалог');
      del.addEventListener('click', async () => {
        if (!(await confirmDialog(`Удалить диалог с «${title}» на телефоне «${devName}»? Переписка удалится на самом телефоне.`, 'Удалить'))) return;
        this.command(cur.device, 'delete', { thread: cur.thread });
      });
      actions.append(del);
    }
    const head = h('header', { class: 'thread-head' },
      back,
      avatar(this.senderOf(cur, t)),
      h('div', { class: 'th-title' },
        h('div', { class: 'th-name', text: title }),
        h('div', { class: 'th-sub' },
          cur.name && cur.address ? h('span', { text: cur.address }) : null,
          this.host.devices.length > 1 ? this.host.devChip({ device: cur.device }) : null)),
      actions);

    // сообщения
    const list = [...this.msgs.values()].sort((a, b) => -newestFirst(a, b));
    const out = [];
    if (this.more) out.push(h('div', { class: 'older-note' }, h('span', { class: 'spinner' }), 'Загружаем более старые…'));
    else if (cur.thread === null) out.push(h('div', { class: 'older-note', text: 'Новый диалог. Сообщение уйдёт с телефона «' + devName + '».' }));
    // Группы как в Google Messages: подряд идущие сообщения одной стороны в один день и с разрывом
    // меньше 10 минут. Хвостик и аватар (у входящих) — только у последнего сообщения группы.
    const sender = this.senderOf(cur, t);
    const side = (m) => (isOut(m) ? 'out' : 'in');
    const joined = (a, b) => a && b && side(a) === side(b) && dayKey(a.at) === dayKey(b.at) && Math.abs(b.at - a.at) < GROUP_GAP;
    let lastDay = null;
    list.forEach((m, i) => {
      const dk = dayKey(m.at);
      if (dk !== lastDay) { lastDay = dk; out.push(h('div', { class: 'day-sep' }, h('span', { text: dayLabel(m.at) }))); }
      out.push(this.bubble(m, { first: !joined(list[i - 1], m), last: !joined(m, list[i + 1]), sender }));
    });
    for (const p of this.pendingForCur()) out.push(this.pendingBubble(p));
    if (!list.length && cur.thread !== null && !this.more) out.push(h('div', { class: 'older-note', text: 'Сообщений нет' }));

    const prev = this.scroller;
    const prevTop = prev ? prev.scrollTop : 0;
    const prevHeight = prev ? prev.scrollHeight : 0;
    const nearBottom = prev ? prev.scrollHeight - prev.scrollTop - prev.clientHeight < 80 : true;
    const sameThread = this.renderedKey === `${cur.device}:${cur.thread}:${cur.address}`;

    this.scroller = h('div', { class: 'msgs' }, ...out);
    this.scroller.addEventListener('scroll', () => { if (this.scroller.scrollTop < 150) this.loadOlder(); });
    // Поле ввода сохраняем (с набранным текстом), пока тот же диалог и тот же набор телефонов.
    const devKey = this.host.devices.map((d) => d.id + '=' + d.name).join(',');
    let compose;
    if (sameThread && this.composeEl && this.composeDevKey === devKey) compose = this.composeEl;
    else {
      const typed = sameThread && this.composeInput ? this.composeInput.value : '';
      compose = this.buildCompose();
      if (typed) { this.composeInput.value = typed; this.composeInput.dispatchEvent(new Event('input')); }
    }
    this.composeDevKey = devKey;
    this.mainEl.replaceChildren(head, this.scroller, compose);
    this.renderedKey = `${cur.device}:${cur.thread}:${cur.address}`;

    if (scroll === 'bottom' || !sameThread || (scroll === 'keep' && nearBottom)) this.scroller.scrollTop = this.scroller.scrollHeight;
    else if (scroll === 'older') this.scroller.scrollTop = this.scroller.scrollHeight - prevHeight + prevTop;
    else this.scroller.scrollTop = prevTop;
    // Если страница не заполнила экран — догружаем.
    if (this.more && this.scroller.scrollHeight <= this.scroller.clientHeight + 150) this.loadOlder();
  }

  /** Кто на той стороне диалога: имя, номер и логотип (из сводки диалога или последнего сообщения). */
  senderOf(cur, t) {
    const lastIn = [...this.msgs.values()].filter((m) => !isOut(m) && m.logo).sort(newestFirst)[0];
    return { name: cur.name, address: cur.address, logo: (t && t.logo) || (lastIn && lastIn.logo) || null };
  }

  bubble(m, g = { first: true, last: true, sender: null }) {
    const out = isOut(m);
    const body = h('div', { class: 'b-text', text: m.body });
    const meta = h('div', { class: 'b-meta' }, h('time', { text: timeHM(m.at) }));
    if (m.type === 'outbox' || m.type === 'queued') meta.append(h('span', { class: 'b-state', text: 'отправляется…' }));
    if (m.type === 'failed') meta.append(h('span', { class: 'b-state failed', text: 'не отправлено' }));
    if (m.sim && this.host.showSim) meta.append(h('span', { text: 'SIM ' + m.sim }));
    const del = iconButton('trash', 'Удалить сообщение', async () => {
      if (!(await confirmDialog('Удалить это сообщение на телефоне?', 'Удалить'))) return;
      this.command(this.cur.device, 'delete', { mids: [m.mid] });
    }, 'small b-del');
    const box = h('div', { class: 'bubble ' + (out ? 'out' : 'in') + (m.type === 'failed' ? ' failed' : '') + (m.tag === 'spam' ? ' spam' : '') + (g.first ? ' g-first' : '') + (g.last ? ' g-last' : '') }, body);
    if (m.code) {
      const copy = h('button', { class: 'btn tonal small', type: 'button' }, icon('copy'), 'Копировать');
      copy.addEventListener('click', () => copyText(m.code));
      box.append(h('div', { class: 'code-box' }, icon('key'), h('span', { class: 'code', text: m.code }), copy));
    }
    if (m.note) box.append(h('div', { class: 'b-note', text: m.note }));
    box.append(meta);
    const slot = out ? null : h('span', { class: 'b-av' }, g.last && g.sender ? avatar(g.sender, 'sm') : null);
    return h('div', { class: 'b-row ' + (out ? 'out' : 'in') + (g.last ? ' g-last' : '') }, slot, box, del);
  }

  pendingBubble(p) {
    const meta = h('div', { class: 'b-meta' }, h('time', { text: timeHM(p.at) }));
    const failed = p.state === 'failed' || p.state === 'expired';
    if (failed) {
      const why = p.state === 'expired' ? 'телефон не забрал команду вовремя' : (p.error || 'ошибка');
      meta.append(h('span', { class: 'b-state failed', text: 'не отправлено: ' + why }));
    } else {
      meta.append(h('span', { class: 'b-state', text: p.confirm ? 'подтвердите на телефоне' : (STATE_TEXT[p.state] || p.state) }));
    }
    if (this.host.devices.length > 1 && p.device !== this.cur.device) meta.append(this.host.devChip({ device: p.device }));
    const box = h('div', { class: 'bubble out pending g-first g-last' + (failed ? ' failed' : '') }, h('div', { class: 'b-text', text: p.text }), meta);
    const row = h('div', { class: 'b-row out g-last' }, box);
    if (failed) {
      const retry = h('button', { class: 'btn text small', type: 'button' }, 'Повторить');
      retry.addEventListener('click', async () => {
        this.pending.delete(p.id);
        if (!(await this.send(p.device, p.address, p.text))) this.pending.set(p.id, p);
        this.renderMain('bottom');
      });
      box.append(h('div', { class: 'b-actions' }, retry,
        h('button', { class: 'btn text small', type: 'button', onclick: () => { this.pending.delete(p.id); this.renderMain('keep'); } }, 'Убрать')));
    }
    return row;
  }

  // ---------- поле ввода ----------

  deviceSelect(selected) {
    if (this.host.devices.length < 2) return null;
    const sel = h('select', { class: 'select dev-select', 'aria-label': 'С какого телефона отправить' },
      this.host.devices.map((d) => h('option', { value: d.id }, d.name)));
    sel.value = this.host.devMap.has(selected) ? selected : this.host.devices[0].id;
    return sel;
  }

  buildCompose() {
    const cur = this.cur;
    const ta = h('textarea', { class: 'compose-input', rows: '1', maxlength: '2000', placeholder: 'Сообщение', 'aria-label': 'Текст сообщения' });
    const counter = h('span', { class: 'counter' });
    const sel = this.deviceSelect(cur.device);
    const sendBtn = h('button', { class: 'icon-btn send-btn', type: 'button', title: 'Отправить (Enter)', 'aria-label': 'Отправить' }, icon('send'));
    const update = () => {
      const info = smsInfo(ta.value);
      counter.textContent = ta.value ? `${info.chars}/${info.cap} · ${info.parts} SMS` : '';
      counter.title = info.gsm ? 'Латиница (GSM-7): 160 символов, в длинных — 153 на часть' : 'Кириллица и др. (UCS-2): 70 символов, в длинных — 67 на часть';
      ta.style.height = 'auto';
      ta.style.height = Math.min(ta.scrollHeight, 180) + 'px';
      ta.style.overflowY = ta.scrollHeight > 180 ? 'auto' : 'hidden';
      sendBtn.disabled = !ta.value.trim();
    };
    const doSend = async () => {
      const text = ta.value;
      if (!text.trim() || !this.cur || !this.cur.address) return;
      const device = sel ? sel.value : this.cur.device;
      sendBtn.disabled = true;
      if (await this.send(device, this.cur.address, text)) { ta.value = ''; }
      update();
      ta.focus();
    };
    ta.addEventListener('input', update);
    ta.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); doSend(); }
    });
    sendBtn.addEventListener('click', doSend);
    update();
    this.composeInput = ta;
    this.composeEl = h('div', { class: 'compose' },
      sel ? h('label', { class: 'compose-dev' }, h('span', { class: 'muted small', text: 'С телефона' }), sel) : null,
      h('div', { class: 'compose-row' }, ta, sendBtn),
      h('div', { class: 'compose-foot' }, h('span', { class: 'muted small', text: 'Enter — отправить, Shift+Enter — новая строка' }), counter));
    return this.composeEl;
  }

  focusCompose() {
    if (this.composeInput) this.composeInput.focus();
  }

  /** Диалог «Новое сообщение». */
  openNew() {
    const num = h('input', { class: 'text-input', type: 'tel', maxlength: '40', placeholder: '+7 900 000-00-00', 'aria-label': 'Номер', autocomplete: 'off' });
    const ta = h('textarea', { class: 'text-input area', rows: '4', maxlength: '2000', placeholder: 'Текст сообщения', 'aria-label': 'Текст сообщения' });
    const counter = h('span', { class: 'counter' });
    const sel = this.deviceSelect(this.cur ? this.cur.device : null);
    const sendBtn = h('button', { class: 'btn filled', type: 'button' }, icon('send'), 'Отправить');
    const update = () => {
      const info = smsInfo(ta.value);
      counter.textContent = ta.value ? `${info.chars}/${info.cap} · ${info.parts} SMS` : '';
      sendBtn.disabled = !num.value.trim() || !ta.value.trim();
    };
    num.addEventListener('input', update);
    ta.addEventListener('input', update);
    const dlg = h('dialog', { class: 'dialog wide' },
      h('div', { class: 'dialog-head' }, h('h2', { text: 'Новое сообщение' }), iconButton('close', 'Закрыть', () => dlg.close())),
      h('label', { class: 'field' }, h('span', { text: 'Номер' }), num),
      h('label', { class: 'field' }, h('span', { text: 'Текст' }), ta),
      h('div', { class: 'compose-foot' }, sel ? h('label', { class: 'compose-dev' }, h('span', { class: 'muted small', text: 'С телефона' }), sel) : h('span'), counter),
      h('div', { class: 'dialog-actions' }, sendBtn));
    sendBtn.addEventListener('click', async () => {
      const device = sel ? sel.value : (this.host.devices[0] && this.host.devices[0].id);
      const address = num.value.trim();
      if (!device || !address || !ta.value.trim()) return;
      sendBtn.disabled = true;
      await this.openAddress(device, address);
      if (await this.send(device, address, ta.value)) dlg.close();
      else sendBtn.disabled = false;
    });
    dlg.addEventListener('close', () => dlg.remove());
    document.body.append(dlg);
    update();
    dlg.showModal();
    num.focus();
  }
}
