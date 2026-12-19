// Веб-интерфейс pc-bridge. Весь текст от телефона выводится только через textContent.
import {
  API, icon, h, $, api, sleep, snack, groupCode, setTopbar, iconButton,
  dayKey, dayLabel, timeHM, seenText, copyText, confirmDialog,
  avatar, chipCheck,
} from './ui.js';
import { Messenger } from './chat.js';

const BASE_TITLE = document.title;
const RING_MS = 60000;
const PAGE = 100;
const SCOPE_ONLY = 'Этот вход подтвердил не телефон-владелец: здесь можно управлять только тем телефоном, который его подтвердил.';
const OWNER_SETTINGS = 'Удалять всё и менять срок хранения может только браузер, вход которого подтвердил телефон-владелец.';
const OWNER_ONLY = 'Разрешать и отключать телефоны может телефон-владелец (подключённый первым) или браузер, вход которого он подтвердил.';

const main = $('main');

// ---------- переключение экранов ----------

let viewGen = 0; // каждый экран знает свой номер; старые циклы сами останавливаются
let feed = null;

async function refresh() {
  const gen = ++viewGen;
  if (feed) { feed.stop(); feed = null; }
  let st;
  for (;;) {
    try { st = await api('GET', '/state'); break; } catch {
      if (gen !== viewGen) return;
      showMessage('Сервер недоступен', 'Пробуем подключиться снова…');
      await sleep(3000);
      if (gen !== viewGen) return;
    }
  }
  if (gen !== viewGen) return;
  if (!st.paired) showPair(gen, st);
  else if (!st.authed) showLogin(gen, st);
  else feed = new Feed(gen, st);
}

function showMessage(title, text) {
  setTopbar('Телефон', '');
  main.replaceChildren(h('section', { class: 'panel center' }, h('h1', { text: title }), h('p', { class: 'muted', text })));
}

// ---------- 1. подключение телефона ----------

function showPair(gen, st) {
  setTopbar('Телефон', 'Не подключён');
  const isLocal = ['localhost', '127.0.0.1', '[::1]'].includes(location.hostname);
  const list = h('div', { class: 'pair-list' });
  const empty = h('div', { class: 'pair-empty' }, h('span', { class: 'spinner', 'aria-hidden': 'true' }), 'Заявок пока нет. Ждём телефон…');
  const cards = new Map();

  main.replaceChildren(h('section', { class: 'panel' },
    h('h1', { text: 'Подключите телефон' }),
    h('p', { class: 'lead', text: 'Откройте на телефоне: Сообщения → Настройки → Компьютер → Подключить, введите адрес этого сервера. Для первого телефона нужен код настройки из журнала сервера: journalctl -u pc-bridge или файл setup-code в папке данных' }),
    h('div', { class: 'address' }, icon('link'), h('span', { class: 'mono', text: location.origin })),
    isLocal ? h('p', { class: 'hint warn', text: 'Эта страница открыта по локальному адресу компьютера. Телефону нужен адрес сервера в сети (например, IP в локальной сети или адрес в VPN).' }) : null,
    h('h2', { text: 'Заявки на подключение' }),
    empty,
    list,
    h('p', { class: 'lead pair-instr', text: 'Сверьте код с телефоном. Если совпадает — нажмите на телефоне «Коды совпадают»' }),
    h('p', { class: 'hint', text: 'Если коды разные, кто-то пытается вклиниться в соединение: не подтверждайте на телефоне и начните подключение заново.' }),
  ));

  function render(pendingList) {
    empty.hidden = pendingList.length > 0;
    const seen = new Set();
    for (const p of pendingList) {
      seen.add(p.pairId);
      if (cards.has(p.pairId)) continue;
      const card = h('div', { class: 'pair-card' },
        h('div', { class: 'pair-head' }, icon('phone', 'icon lg'), h('div', { class: 'pair-name', text: p.name })),
        h('div', { class: 'pair-label', text: 'Код сверки' }),
        h('div', { class: 'big-code', text: groupCode(p.sas) }),
        h('div', { class: 'pair-wait' }, h('span', { class: 'spinner', 'aria-hidden': 'true' }), 'Ждём подтверждения на телефоне'),
      );
      cards.set(p.pairId, card);
      list.append(card);
    }
    for (const [id, card] of cards) if (!seen.has(id)) { card.remove(); cards.delete(id); }
  }
  render(st.pending || []);

  (async () => {
    while (gen === viewGen) {
      await sleep(2000);
      if (gen !== viewGen) return;
      try {
        const s = await api('GET', '/state');
        if (gen !== viewGen) return;
        if (s.paired) { snack('Телефон подключён'); refresh(); return; }
        render(s.pending || []);
      } catch { /* попробуем ещё раз */ }
    }
  })();
}

// ---------- 2. вход браузера ----------

function showLogin(gen, st) {
  setTopbar('Телефон', st.deviceName ? 'Подключён: ' + st.deviceName : '');
  const codeEl = h('div', { class: 'big-code', text: '··· ···' });
  const timerEl = h('div', { class: 'muted small' });
  const errEl = h('p', { class: 'hint warn', hidden: true });
  let login = null;
  let starting = false;
  let waitAbort = null;

  const renew = h('button', { class: 'btn text', type: 'button' }, 'Новый код');
  renew.addEventListener('click', () => start());

  main.replaceChildren(h('section', { class: 'panel center' },
    h('h1', { text: 'Войти' }),
    h('p', { class: 'lead', text: 'На телефоне: Сообщения → Настройки → Компьютер → Войти в браузере, введите код' }),
    codeEl,
    timerEl,
    errEl,
    renew,
  ));

  async function start() {
    if (starting) return;
    starting = true;
    try {
      for (;;) {
        try {
          login = await api('POST', '/login/start', {});
          if (waitAbort) waitAbort.abort(); // старое ожидание больше не нужно
          errEl.hidden = true;
          codeEl.textContent = groupCode(login.code);
          return;
        } catch (e) {
          if (gen !== viewGen) return;
          if (e.code === 'not_paired') { refresh(); return; }
          errEl.hidden = false;
          // rate — много попыток с этого адреса, busy — на сервере слишком много незавершённых входов.
          const wait = e.code === 'rate' || e.code === 'busy';
          errEl.textContent = e.code === 'rate' ? 'Слишком много попыток. Подождите минуту.'
            : e.code === 'busy' ? 'Сервер занят входами других браузеров. Подождите минуту.' : 'Сервер недоступен, пробуем снова…';
          await sleep(wait ? 60000 : 3000);
          if (gen !== viewGen) return;
        }
      }
    } finally { starting = false; }
  }

  const tick = setInterval(() => {
    if (gen !== viewGen) { clearInterval(tick); return; }
    if (!login) { timerEl.textContent = ''; return; }
    const left = Math.max(0, Math.round((login.expires - Date.now()) / 1000));
    timerEl.textContent = `Код действует ещё ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}`;
  }, 500);

  (async () => {
    await start();
    while (gen === viewGen) {
      if (!login) { await sleep(1000); continue; }
      const sid = login.sid;
      waitAbort = new AbortController();
      try {
        const r = await api('GET', '/login/wait?sid=' + encodeURIComponent(sid), undefined, waitAbort.signal);
        if (gen !== viewGen) return;
        if (r.approved) { snack('Вход выполнен'); refresh(); return; }
        if (r.expired && login && login.sid === sid) { login = null; await start(); }
      } catch (e) {
        if (gen !== viewGen) return;
        if (e.code !== 'abort') await sleep(3000);
      }
    }
  })();
}

// ---------- 3. лента ----------

const FILTERS = [
  { id: 'all', label: 'Все', test: () => true },
  { id: 'sms', label: 'SMS', test: (e) => e.kind === 'sms' },
  { id: 'calls', label: 'Звонки', test: (e) => e.kind === 'call' || e.kind === 'missed' },
  { id: 'codes', label: 'Коды', test: (e) => !!e.code || e.tag === 'code' },
];

const TAG_LABELS = { bank: 'Известный отправитель', code: 'Код', spam: 'Спам', service: 'Сервис' };
const TAG_ICONS = { bank: 'verified', code: 'key', spam: 'spam' };

const prefs = {
  get sound() { return localStorage.getItem('pb.sound') !== 'off'; },
  set sound(v) { localStorage.setItem('pb.sound', v ? 'on' : 'off'); },
  get notify() { return localStorage.getItem('pb.notify') === 'on'; },
  set notify(v) { localStorage.setItem('pb.notify', v ? 'on' : 'off'); },
};

const notifySupported = () => window.isSecureContext && 'Notification' in window;

// Короткий сигнал через WebAudio (без аудиофайлов). Контекст создаём после первого действия пользователя.
let audioCtx = null;
document.addEventListener('pointerdown', () => {
  if (!audioCtx && (window.AudioContext || window.webkitAudioContext)) {
    audioCtx = new (window.AudioContext || window.webkitAudioContext)();
  }
  if (audioCtx && audioCtx.state === 'suspended') audioCtx.resume();
}, { capture: true });

function beep(times = 1) {
  if (!prefs.sound || !audioCtx) return;
  const t0 = audioCtx.currentTime + 0.01;
  for (let i = 0; i < times; i++) {
    const osc = audioCtx.createOscillator();
    const gain = audioCtx.createGain();
    const t = t0 + i * 0.22;
    osc.type = 'sine';
    osc.frequency.value = 880;
    gain.gain.setValueAtTime(0.0001, t);
    gain.gain.exponentialRampToValueAtTime(0.2, t + 0.01);
    gain.gain.exponentialRampToValueAtTime(0.0001, t + 0.15);
    osc.connect(gain).connect(audioCtx.destination);
    osc.start(t);
    osc.stop(t + 0.16);
  }
}

let unread = 0;
function updateTitle() {
  document.title = unread > 0 ? `(${unread}) ${BASE_TITLE}` : BASE_TITLE;
}
document.addEventListener('visibilitychange', () => {
  if (!document.hidden) { unread = 0; updateTitle(); }
});

const titleOf = (e) => e.name || e.from || 'Скрытый номер';

class Feed {
  constructor(gen, st) {
    this.gen = gen;
    this.st = st;
    this.items = new Map(); // id → событие
    this.more = false;
    this.loading = false;
    this.filter = 'all';
    this.query = '';
    this.ring = null; // {ev, until}
    this.devices = []; // [{id, name, pairedAt, lastSeen, color}]
    this.devMap = new Map();
    this.pending = []; // [{pairId, name, sas, at, phoneConfirmed, ip}]
    this.deviceFilter = 'all';
    this.phones = null; // открытый диалог «Телефоны»
    this.es = null;
    this.connected = false;
    this.stopped = false;
    this.view = localStorage.getItem('pb.view') === 'chat' ? 'chat' : 'feed';
    this.messenger = new Messenger(this);
    this.build();
    this.showView(this.view);
    this.loadDevices();
    this.loadFirst();
    this.connect();
    this.ringTimer = setInterval(() => this.renderRing(), 1000);
  }

  stop() {
    this.stopped = true;
    clearInterval(this.ringTimer);
    clearTimeout(this.reconnectTimer);
    if (this.es) this.es.close();
    if (this.observer) this.observer.disconnect();
    this.messenger.stop();
    main.classList.remove('chat-mode');
    document.body.classList.remove('chat-view');
  }

  // ----- разметка -----

  build() {
    this.statusEl = h('span', { class: 'status' });
    this.phonesBtn = iconButton('phone', 'Телефоны', () => this.openPhones());
    this.badge = h('span', { class: 'badge', hidden: true });
    this.phonesBtn.append(this.badge);
    this.tabFeed = h('button', { class: 'tab', type: 'button', role: 'tab' }, icon('feed'), h('span', { text: 'Лента' }));
    this.tabChat = h('button', { class: 'tab', type: 'button', role: 'tab' }, icon('chat'), h('span', { text: 'Переписка' }));
    this.tabFeed.addEventListener('click', () => this.showView('feed'));
    this.tabChat.addEventListener('click', () => this.showView('chat'));
    setTopbar(this.st.deviceName || 'Телефон', [this.statusEl], [
      this.phonesBtn,
      iconButton('settings', 'Настройки', () => this.openSettings()),
    ], [this.tabFeed, this.tabChat]);
    this.setStatus(false, true);

    this.chips = FILTERS.map((f) => {
      const b = h('button', { class: 'chip', type: 'button', 'aria-pressed': String(f.id === this.filter) }, chipCheck(), f.label);
      b.addEventListener('click', () => {
        this.filter = f.id;
        for (const c of this.chips) c.setAttribute('aria-pressed', String(c === b));
        this.render();
      });
      return b;
    });
    const search = h('input', { class: 'search-input', type: 'search', placeholder: 'Поиск', 'aria-label': 'Поиск', autocomplete: 'off', spellcheck: 'false' });
    search.addEventListener('input', () => { this.query = search.value.trim().toLowerCase(); this.render(); });

    const clearBtn = h('button', { class: 'btn text', type: 'button' }, icon('sweep'), 'Очистить всё');
    clearBtn.addEventListener('click', () => this.clearAll());

    this.ringEl = h('div', { class: 'ring-slot' });
    this.pendingEl = h('div', { class: 'pending-slot' });
    this.devChipsEl = h('div', { class: 'chips dev-chips', role: 'group', 'aria-label': 'Телефон', hidden: true });
    this.listEl = h('div', { class: 'feed', role: 'list' });
    this.emptyEl = h('div', { class: 'empty', hidden: true });
    this.moreBtn = h('button', { class: 'btn tonal', type: 'button', hidden: true }, 'Показать ещё');
    this.moreBtn.addEventListener('click', () => this.loadMore());
    this.sentinel = h('div', { class: 'sentinel' });

    this.feedEl = h('div', { class: 'feed-view' },
      h('div', { class: 'toolbar' },
        h('div', { class: 'chips', role: 'group', 'aria-label': 'Фильтр' }, this.chips),
        h('label', { class: 'search' }, icon('search'), search),
        clearBtn,
      ),
      this.devChipsEl,
      this.listEl,
      this.emptyEl,
      h('div', { class: 'more' }, this.moreBtn),
      this.sentinel,
    );
    // Баннеры (новый телефон, «Звонит сейчас») видны в обоих разделах.
    main.replaceChildren(this.pendingEl, this.ringEl, this.feedEl, this.messenger.el);

    if ('IntersectionObserver' in window) {
      this.observer = new IntersectionObserver((entries) => {
        if (entries.some((e) => e.isIntersecting)) this.loadMore();
      }, { rootMargin: '400px' });
      this.observer.observe(this.sentinel);
    }
  }

  /** «Лента» или «Переписка». */
  showView(v) {
    this.view = v;
    localStorage.setItem('pb.view', v);
    this.tabFeed.setAttribute('aria-selected', String(v === 'feed'));
    this.tabChat.setAttribute('aria-selected', String(v === 'chat'));
    this.feedEl.hidden = v !== 'feed';
    main.classList.toggle('chat-mode', v === 'chat');
    document.body.classList.toggle('chat-view', v === 'chat');
    if (v === 'chat') this.messenger.show(); else this.messenger.hide();
  }

  /** Команда с ПК на телефон. Возвращает id или null (ошибку показывает сама). */
  async command(device, type, args = {}) {
    try {
      const r = await api('POST', '/commands', { device, type, ...args });
      return r.id;
    } catch (e) {
      if (e.status === 401) { this.sessionLost(); return null; }
      snack(e.code === 'rate' ? 'Слишком много команд — подождите минуту'
        : e.code === 'queue_full' ? 'Телефон давно не забирает команды: в очереди уже слишком много'
        : e.code === 'device' ? SCOPE_ONLY
        : e.status === 404 ? 'Телефон не найден — возможно, его отключили'
          : e.code === 'args' ? 'Неверные данные команды (номер до 40 символов, текст до 2000)'
            : 'Не удалось отправить команду на телефон');
      return null;
    }
  }

  deviceName(id) {
    const d = this.devMap.get(id);
    return d ? d.name : 'Телефон';
  }

  /** Позвонить с телефона (после подтверждения). */
  async callNumber(device, number) {
    if (!device || !number) return;
    if (!(await confirmDialog(`Позвонить с телефона «${this.deviceName(device)}» на номер ${number}?`, 'Позвонить'))) return;
    const id = await this.messenger.command(device, 'call', { number });
    // Итог мог прийти раньше ответа на POST — тогда его снэкбар уже показан.
    if (id && this.messenger.mine.has(id)) snack('Команда отправлена на телефон');
  }

  sessionLost() {
    this.checkAuth();
  }

  setStatus(ok, first = false) {
    this.connected = ok;
    this.statusEl.className = 'status ' + (ok ? 'ok' : 'wait');
    this.statusEl.replaceChildren(h('span', { class: 'dot' }), ok ? 'На связи' : (first ? 'Подключение…' : 'Переподключение…'));
  }

  // ----- данные -----

  sorted() {
    return [...this.items.values()].sort((a, b) => b.at - a.at);
  }

  merge(list) {
    for (const e of list) this.items.set(e.id, e);
  }

  async loadFirst() {
    try {
      const r = await api('GET', `/events?limit=${PAGE}`);
      if (this.stopped) return;
      this.merge(r.events);
      if (this.items.size <= r.events.length) this.more = r.more;
      // Звонок, который ещё идёт (меньше минуты назад).
      const call = r.events.find((e) => e.kind === 'call' && Date.now() - e.at < RING_MS);
      if (call && !this.ring) this.ring = { ev: call, until: call.at + RING_MS };
      this.render();
    } catch (e) {
      if (e.status === 401) refresh();
    }
  }

  async loadMore() {
    if (this.loading || !this.more || this.stopped) return;
    const all = this.sorted();
    if (!all.length) return;
    this.loading = true;
    this.moreBtn.disabled = true;
    try {
      const r = await api('GET', `/events?limit=${PAGE}&before=${all[all.length - 1].at}`);
      if (this.stopped) return;
      this.merge(r.events);
      this.more = r.more;
      this.render();
    } catch (e) {
      if (e.status === 401) refresh();
    } finally {
      this.loading = false;
      this.moreBtn.disabled = false;
    }
  }

  connect() {
    if (this.stopped) return;
    const es = new EventSource(API + '/stream');
    this.es = es;
    let wasDown = false;
    es.addEventListener('open', () => {
      if (wasDown) { // догоняем пропущенное
        this.loadFirst();
        this.loadDevices();
        if (this.messenger.loaded) this.messenger.reload();
      }
      this.setStatus(true);
    });
    es.addEventListener('error', () => {
      if (this.stopped) return;
      wasDown = true;
      this.setStatus(false);
      // Поток оборвался: сразу проверяем, жива ли сессия (её могли отозвать с телефона).
      this.checkAuth();
      if (es.readyState === EventSource.CLOSED) {
        // Сервер отказал в переподключении: пробуем сами через 3 с, если сессия на месте.
        this.reconnectTimer = setTimeout(async () => {
          if (await this.checkAuth()) this.connect();
        }, 3000);
      }
    });
    es.addEventListener('event', (m) => {
      let ev;
      try { ev = JSON.parse(m.data); } catch { return; }
      this.onNew(ev);
    });
    es.addEventListener('sync', (m) => {
      try { this.messenger.onSync(JSON.parse(m.data)); } catch { /* пропускаем */ }
    });
    es.addEventListener('command', (m) => {
      try { this.messenger.onCommand(JSON.parse(m.data)); } catch { /* пропускаем */ }
    });
    es.addEventListener('deleted', (m) => {
      let d;
      try { d = JSON.parse(m.data); } catch { return; }
      if (d.all) this.items.clear(); else this.items.delete(d.id);
      this.render();
    });
    es.addEventListener('state', (m) => {
      let s;
      try { s = JSON.parse(m.data); } catch { return; }
      if (!s.paired) { refresh(); return; }
      this.st.deviceName = s.deviceName;
    });
    // Телефоны, заявки и права этой сессии (manage): сервер шлёт при любом их изменении, в том числе смене владельца.
    es.addEventListener('devices', (m) => {
      let d;
      try { d = JSON.parse(m.data); } catch { return; }
      if (Array.isArray(d.devices)) this.applyDevices(d);
    });
  }

  /** true — сессия жива (или сервер недоступен); иначе переключаемся на нужный экран. */
  async checkAuth() {
    try {
      const st = await api('GET', '/state');
      if (this.stopped) return false;
      if (!st.paired || !st.authed) { refresh(); return false; }
    } catch { /* сервер недоступен — EventSource переподключится сам */ }
    return !this.stopped;
  }

  onNew(ev) {
    if (this.items.has(ev.id)) return;
    this.items.set(ev.id, ev);
    if (ev.kind === 'call') this.ring = { ev, until: Date.now() + RING_MS };
    this.render();
    if (document.hidden) { unread++; updateTitle(); }
    // События самого сервера (смена владельца) — только в ленте: без звука и уведомления.
    if (ev.tag !== 'spam' && ev.kind !== 'server') {
      beep(ev.kind === 'call' ? 3 : 1);
      this.notify(ev);
    }
  }

  notify(ev) {
    if (!prefs.notify || !notifySupported() || Notification.permission !== 'granted') return;
    if (!document.hidden && document.hasFocus()) return;
    let head = ev.kind === 'call' ? 'Звонит: ' : ev.kind === 'missed' ? 'Пропущенный: ' : '';
    if (this.devices.length > 1) head = this.deviceNameOf(ev) + ' · ' + head;
    const body = ev.code ? `Код ${ev.code}` + (ev.text ? '\n' + ev.text : '') : (ev.text || (ev.kind === 'missed' ? 'Пропущенный звонок' : ev.kind === 'call' ? 'Входящий звонок' : ''));
    try {
      const n = new Notification(head + titleOf(ev), { body: body.slice(0, 300), tag: ev.id, icon: '/icon.svg' });
      n.onclick = () => { window.focus(); n.close(); };
    } catch { /* уведомления недоступны */ }
  }

  // ----- действия -----

  async remove(id) {
    try {
      await api('DELETE', '/events/' + encodeURIComponent(id));
      this.items.delete(id);
      this.render();
    } catch (e) {
      if (e.status === 401) refresh(); else if (e.status === 404 && this.manage) { this.items.delete(id); this.render(); }
      else snack(e.status === 404 ? SCOPE_ONLY : 'Не удалось удалить');
    }
  }

  async clearAll() {
    if (!(await confirmDialog('Удалить все события с сервера?', 'Удалить всё'))) return;
    try {
      await api('DELETE', '/events');
      this.items.clear();
      this.more = false;
      this.render();
      snack('Все события удалены');
    } catch (e) {
      if (e.status === 401) refresh(); else snack(e.code === 'owner' ? OWNER_SETTINGS : 'Не удалось удалить');
    }
  }

  async openSettings() {
    const retention = h('select', { class: 'select', 'aria-label': 'Хранить события' },
      [[7, '7 дней'], [30, '30 дней'], [90, '90 дней'], [365, '1 год'], [0, 'Всегда']].map(([v, t]) => h('option', { value: String(v) }, t)));
    retention.disabled = true;
    api('GET', '/settings').then((s) => {
      const v = String(s.retentionDays);
      if (![...retention.options].some((o) => o.value === v)) retention.append(h('option', { value: v }, `${v} дн.`));
      retention.value = v;
      retention.disabled = !this.manage;
    }).catch(() => snack('Не удалось загрузить настройки'));
    retention.addEventListener('change', async () => {
      try {
        await api('POST', '/settings', { retentionDays: Number(retention.value) });
        snack('Сохранено');
        this.items.clear();
        this.loadFirst();
      } catch (e) { snack(e.code === 'owner' ? OWNER_SETTINGS : 'Не удалось сохранить'); }
    });

    const sound = h('input', { type: 'checkbox', class: 'switch', role: 'switch' });
    sound.checked = prefs.sound;
    sound.addEventListener('change', () => { prefs.sound = sound.checked; if (sound.checked) beep(1); });

    let notifyRow;
    if (notifySupported()) {
      const nt = h('input', { type: 'checkbox', class: 'switch', role: 'switch' });
      nt.checked = prefs.notify && Notification.permission === 'granted';
      nt.addEventListener('change', async () => {
        if (nt.checked) {
          const p = Notification.permission === 'granted' ? 'granted' : await Notification.requestPermission();
          if (p !== 'granted') {
            nt.checked = false;
            snack('Браузер не разрешил уведомления');
          }
        }
        prefs.notify = nt.checked;
      });
      notifyRow = h('label', { class: 'setting' }, h('span', { text: 'Уведомления Windows' }), nt);
    } else {
      notifyRow = h('div', { class: 'setting column' },
        h('span', { text: 'Уведомления Windows' }),
        h('span', { class: 'muted small', text: 'Уведомления Windows работают только по HTTPS-адресу (через VPN)' }));
    }

    const logout = h('button', { class: 'btn outlined', type: 'button' }, icon('logout'), 'Выйти');
    const dlg = h('dialog', { class: 'dialog' },
      h('div', { class: 'dialog-head' }, h('h2', { text: 'Настройки' }), iconButton('close', 'Закрыть', () => dlg.close())),
      h('label', { class: 'setting' }, h('span', { text: 'Хранить события' }), retention),
      h('label', { class: 'setting' }, h('span', { text: 'Звук' }), sound),
      notifyRow,
      h('div', { class: 'setting' },
        h('span', { text: 'Телефоны' }),
        h('button', { class: 'btn tonal small', type: 'button', onclick: () => { dlg.close(); this.openPhones(); } }, icon('phone'), 'Открыть')),
      h('div', { class: 'dialog-actions' }, logout),
    );
    logout.addEventListener('click', async () => {
      try { await api('POST', '/logout', {}); } catch { /* всё равно выходим */ }
      dlg.close();
      refresh();
    });
    dlg.addEventListener('close', () => dlg.remove());
    document.body.append(dlg);
    dlg.showModal();
  }

  // ----- телефоны -----

  async loadDevices() {
    try {
      const r = await api('GET', '/devices');
      if (!this.stopped) this.applyDevices(r);
    } catch (e) {
      if (e.status === 401) refresh();
    }
  }

  applyDevices({ devices, pending, manage, scope }) {
    // manage — в ответе GET /devices и в SSE `devices`: после смены владельца кнопки появляются и прячутся сами.
    if (manage !== undefined) this.manage = manage;
    // scope — id телефона, данными которого ограничена эта сессия (null — все телефоны).
    if (scope !== undefined) this.scope = scope;
    this.devices = devices || [];
    this.devMap = new Map(this.devices.map((d) => [d.id, d]));
    const prevPending = new Set(this.pending.map((p) => p.pairId));
    this.pending = pending || [];
    if (this.deviceFilter !== 'all' && !this.devMap.has(this.deviceFilter)) this.deviceFilter = 'all';
    const n = this.devices.length;
    $('brand-title').textContent = n === 1 ? this.devices[0].name : n > 1 ? this.devices.map((d) => d.name).join(' · ') : 'Телефон';
    this.badge.hidden = this.pending.length === 0;
    this.badge.textContent = String(this.pending.length);
    if (this.pending.some((p) => !prevPending.has(p.pairId))) beep(2);
    this.renderDevChips();
    this.renderPending();
    this.render();
    if (this.phones) this.phones.update();
    if (this.messenger.loaded) {
      // телефон могли удалить: его диалоги исчезают
      if (this.messenger.cur && !this.devMap.has(this.messenger.cur.device)) this.messenger.cur = null;
      this.messenger.reload();
    }
  }

  deviceNameOf(e) {
    const d = this.devMap.get(e.device);
    return d ? d.name : (e.deviceName || 'Отключённый телефон');
  }

  devChip(e) {
    const d = this.devMap.get(e.device);
    const name = this.deviceNameOf(e);
    return h('span', { class: 'dev-chip ' + (d ? 'dev-c' + d.color : 'dev-gone'), title: d ? 'Телефон: ' + name : name + ' (отключён)' },
      h('span', { class: 'dev-dot' }), name);
  }

  renderDevChips() {
    if (this.devices.length < 2) { this.devChipsEl.hidden = true; this.devChipsEl.replaceChildren(); return; }
    this.devChipsEl.hidden = false;
    const make = (id, label, color) => {
      const b = h('button', { class: 'chip', type: 'button', 'aria-pressed': String(this.deviceFilter === id) },
        chipCheck(), color === undefined ? null : h('span', { class: 'dev-dot dev-c' + color }), label);
      b.addEventListener('click', () => { this.deviceFilter = id; this.renderDevChips(); this.render(); });
      return b;
    };
    this.devChipsEl.replaceChildren(make('all', 'Все телефоны'), ...this.devices.map((d) => make(d.id, d.name, d.color)));
  }

  async decidePending(p, approve) {
    try {
      const r = await api('POST', approve ? '/devices/approve' : '/devices/reject', { pairId: p.pairId });
      if (!approve) snack('Заявка отклонена');
      else snack(r.deviceId ? `Телефон «${p.name}» подключён` : 'Разрешено. Ждём подтверждения на новом телефоне');
    } catch (e) {
      if (e.status === 401) { refresh(); return; }
      snack(e.code === 'expired' ? 'Заявка устарела' : e.code === 'owner' ? OWNER_ONLY : 'Не получилось: ' + e.code);
    }
    this.loadDevices();
  }

  pendingActions(p) {
    const box = h('div', { class: 'np-actions' });
    if (!this.manage) return h('span', { class: 'muted small', text: OWNER_ONLY });
    if (p.phoneConfirmed) {
      box.append(h('button', { class: 'btn filled', type: 'button', onclick: () => this.decidePending(p, true) }, 'Разрешить'));
    } else {
      box.append(h('span', { class: 'np-wait' }, h('span', { class: 'spinner', 'aria-hidden': 'true' }), 'ждём подтверждения на новом телефоне'));
    }
    box.append(h('button', { class: 'btn text', type: 'button', onclick: () => this.decidePending(p, false) }, 'Отклонить'));
    return box;
  }

  renderPending() {
    this.pendingEl.replaceChildren(...this.pending.map((p) => h('div', { class: 'newphone', role: 'alert' },
      h('span', { class: 'np-icon' }, icon('phone', 'icon lg')),
      h('div', { class: 'np-text' },
        h('div', { class: 'np-title', text: `Новый телефон «${p.name}» просит подключиться — код ${groupCode(p.sas)}` }),
        h('div', { class: 'small np-hint', text: `Адрес заявки: ${p.ip || 'неизвестен'}. Разрешайте, только если код совпадает с кодом на экране нового телефона.` })),
      this.pendingActions(p),
    )));
  }

  openPhones() {
    if (this.phones) return;
    const devList = h('div', { class: 'dev-list' });
    const pendList = h('div', { class: 'dev-list' });
    let editing = null;

    const row = (d) => {
      const info = h('div', { class: 'dev-info' },
        h('div', { class: 'dev-name', text: d.name }),
        h('div', { class: 'muted small', text: seenText(d.lastSeen) + ' · подключён ' + new Date(d.pairedAt).toLocaleDateString('ru-RU') }));
      const rename = h('button', { class: 'btn text small', type: 'button' }, 'Переименовать');
      const off = h('button', { class: 'btn text small danger-text', type: 'button' }, 'Отключить');
      const el = h('div', { class: 'dev-row' }, h('span', { class: 'dev-dot big dev-c' + d.color }), info, h('div', { class: 'dev-btns' }, rename, this.manage ? off : null));

      rename.addEventListener('click', () => {
        editing = d.id;
        const input = h('input', { class: 'rename-input', type: 'text', maxlength: '40', 'aria-label': 'Название телефона' });
        input.value = d.name;
        const save = async () => {
          const name = input.value.trim();
          if (!name) { snack('Название не может быть пустым'); return; }
          try {
            await api('POST', '/devices/rename', { id: d.id, name });
            snack('Сохранено');
          } catch (e) {
            if (e.status === 401) { refresh(); return; }
            snack('Не удалось переименовать');
          }
          editing = null;
          this.loadDevices();
        };
        const cancel = () => { editing = null; renderDevs(); };
        input.addEventListener('keydown', (ev) => {
          if (ev.key === 'Enter') { ev.preventDefault(); save(); }
          if (ev.key === 'Escape') { ev.preventDefault(); ev.stopPropagation(); cancel(); }
        });
        info.replaceChildren(input);
        el.querySelector('.dev-btns').replaceChildren(
          h('button', { class: 'btn filled small', type: 'button', onclick: save }, 'Сохранить'),
          h('button', { class: 'btn text small', type: 'button', onclick: cancel }, 'Отмена'));
        input.focus();
        input.select();
      });

      off.addEventListener('click', async () => {
        const last = this.devices.length === 1;
        const text = `Отключить телефон «${d.name}»?` + (last ? ' Это последний телефон: сервер освободится, все браузеры выйдут. События останутся.' : '');
        if (!(await confirmDialog(text, 'Отключить'))) return;
        try {
          await api('DELETE', '/devices/' + encodeURIComponent(d.id));
          snack('Телефон отключён');
        } catch (e) {
          if (e.code === 'owner') snack(OWNER_ONLY);
          else if (e.status !== 404 && e.status !== 401) snack('Не удалось отключить');
        }
        if (last) { dlg.close(); refresh(); } else this.loadDevices();
      });
      return el;
    };

    const renderDevs = () => {
      if (editing && this.devMap.has(editing)) return; // не мешаем вводу
      editing = null;
      devList.replaceChildren(...this.devices.map(row));
    };
    const renderPend = () => {
      if (!this.pending.length) {
        pendList.replaceChildren(h('p', { class: 'muted small', text: `Чтобы добавить телефон, откройте на нём: Сообщения → Настройки → Компьютер → Подключить, адрес ${location.origin}. Заявка появится здесь.` }));
        return;
      }
      pendList.replaceChildren(...this.pending.map((p) => h('div', { class: 'pend-row' },
        h('div', { class: 'dev-name', text: p.name }),
        h('div', { class: 'muted small', text: `адрес ${p.ip || 'неизвестен'}` }),
        h('div', { class: 'big-code small-code', text: groupCode(p.sas) }),
        h('div', { class: 'muted small', text: p.phoneConfirmed ? 'Коды совпадают? Тогда разрешите.' : 'ждёт подтверждения на новом телефоне' }),
        h('div', { class: 'np-actions' },
          h('button', { class: 'btn filled', type: 'button', disabled: !p.phoneConfirmed, onclick: () => this.decidePending(p, true) }, 'Разрешить'),
          h('button', { class: 'btn text', type: 'button', onclick: () => this.decidePending(p, false) }, 'Отклонить')),
      )));
    };

    const dlg = h('dialog', { class: 'dialog wide' },
      h('div', { class: 'dialog-head' }, h('h2', { text: 'Телефоны' }), iconButton('close', 'Закрыть', () => dlg.close())),
      h('h3', { class: 'dialog-sub', text: 'Подключённые' }),
      devList,
      h('h3', { class: 'dialog-sub', text: 'Заявки на подключение' }),
      pendList,
      h('p', { class: 'muted small', text: 'Новые телефоны и входы в браузер можно разрешать и с любого подключённого телефона.' }),
    );
    this.phones = { update: () => { renderDevs(); renderPend(); } };
    this.phones.update();
    dlg.addEventListener('close', () => { this.phones = null; dlg.remove(); });
    document.body.append(dlg);
    dlg.showModal();
    this.loadDevices();
  }

  // ----- отрисовка -----

  renderRing() {
    if (this.stopped) return;
    const r = this.ring;
    if (!r || Date.now() > r.until) {
      if (r) this.ring = null;
      if (this.ringEl.firstChild) this.ringEl.replaceChildren();
      return;
    }
    if (this.ringEl.dataset.id === r.ev.id && this.ringEl.firstChild) return;
    this.ringEl.dataset.id = r.ev.id;
    const e = r.ev;
    this.ringEl.replaceChildren(h('div', { class: 'ring', role: 'alert' },
      h('span', { class: 'ring-av' }, avatar({ logo: e.logo, name: e.name, address: e.from }, 'lg'), h('span', { class: 'ring-badge' }, icon('call'))),
      h('div', { class: 'ring-text' },
        h('div', { class: 'ring-label' }, icon('call'), 'Звонит сейчас'),
        h('div', { class: 'ring-name', text: titleOf(e) }),
        e.name && e.from ? h('div', { class: 'ring-num', text: e.from }) : null,
        this.devices.length > 1 ? this.devChip(e) : null,
        e.note ? h('div', { class: 'note', text: e.note }) : null),
      iconButton('close', 'Скрыть', () => { this.ring = null; this.renderRing(); }, 'on-ring'),
    ));
  }

  matches(e) {
    if (this.deviceFilter !== 'all' && e.device !== this.deviceFilter) return false;
    const f = FILTERS.find((x) => x.id === this.filter);
    if (f && !f.test(e)) return false;
    if (!this.query) return true;
    return [e.name, e.from, e.text, e.code, e.note].some((v) => v && v.toLowerCase().includes(this.query));
  }

  renderItem(e, withDevice) {
    const title = h('div', { class: 'item-title' }, h('span', { class: 'name', text: titleOf(e) }));
    const tags = h('div', { class: 'item-tags' });
    if (TAG_LABELS[e.tag]) tags.append(h('span', { class: 'tag tag-' + e.tag }, TAG_ICONS[e.tag] ? icon(TAG_ICONS[e.tag]) : null, TAG_LABELS[e.tag]));
    if (withDevice && e.kind !== 'server') tags.append(this.devChip(e)); // событие самого сервера (смена владельца)

    const body = h('div', { class: 'item-body' }, title);
    if (e.name && e.from) body.append(h('div', { class: 'number', text: e.from }));
    if (tags.firstChild) body.append(tags);
    if (e.kind === 'missed') body.append(h('div', { class: 'kind missed-text' }, icon('missed'), 'Пропущенный звонок'));
    if (e.kind === 'call') body.append(h('div', { class: 'kind call-text' }, icon('call'), 'Входящий звонок'));
    if (e.text) body.append(h('div', { class: 'text', text: e.text }));
    if (e.code) {
      const copy = h('button', { class: 'btn tonal small', type: 'button' }, icon('copy'), 'Копировать');
      copy.addEventListener('click', () => copyText(e.code));
      body.append(h('div', { class: 'code-box' }, icon('key'), h('span', { class: 'code', text: e.code }), copy));
    }
    if (e.note) body.append(h('div', { class: 'note', text: e.note }));
    const device = e.device && this.devMap.has(e.device) ? e.device : (this.devices[0] && this.devices[0].id);
    if (e.from && device && (e.kind === 'missed' || e.kind === 'sms')) {
      const act = e.kind === 'missed'
        ? h('button', { class: 'btn tonal small', type: 'button', onclick: () => this.callNumber(device, e.from) }, icon('call'), 'Перезвонить')
        : h('button', { class: 'btn tonal small', type: 'button', onclick: () => this.reply(device, e.from) }, icon('chat'), 'Ответить');
      body.append(h('div', { class: 'item-actions' }, act));
    }

    const del = iconButton('close', 'Удалить', () => this.remove(e.id), 'small');
    return h('article', { class: 'item kind-' + e.kind + (e.tag === 'spam' ? ' is-spam' : ''), role: 'listitem' },
      avatar({ logo: e.logo, name: e.name, address: e.from }),
      body,
      h('div', { class: 'item-side' }, h('time', { datetime: new Date(e.at).toISOString(), text: timeHM(e.at) }), del),
    );
  }

  /** «Ответить» в ленте: открыть диалог в «Переписке» по телефону и номеру. */
  reply(device, address) {
    this.showView('chat');
    this.messenger.openAddress(device, address);
  }

  render() {
    if (this.stopped) return;
    this.renderRing();
    const all = this.sorted();
    const shown = all.filter((e) => this.matches(e));
    // Метка телефона нужна, только если телефонов больше одного (сейчас или среди отправителей).
    const senders = new Set(all.map((e) => e.device).filter(Boolean));
    const withDevice = this.devices.length > 1 || senders.size > 1;
    const out = [];
    let lastDay = null;
    for (const e of shown) {
      const dk = dayKey(e.at);
      if (dk !== lastDay) {
        lastDay = dk;
        out.push(h('h3', { class: 'day', text: dayLabel(e.at) }));
      }
      out.push(this.renderItem(e, withDevice));
    }
    this.listEl.replaceChildren(...out);
    this.emptyEl.hidden = shown.length > 0;
    this.emptyEl.textContent = all.length === 0
      ? 'Событий пока нет. Новые SMS и звонки появятся здесь сразу.'
      : 'Ничего не найдено' + (this.more ? '. Можно загрузить более старые события.' : '.');
    this.moreBtn.hidden = !this.more;
  }
}

refresh();
