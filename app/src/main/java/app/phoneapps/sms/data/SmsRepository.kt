package app.phoneapps.sms.data

import android.Manifest
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.provider.Telephony.Sms
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import app.phoneapps.sms.BuildConfig
import app.phoneapps.sms.demo.Demo
import app.phoneapps.sms.receive.SmsStatusReceiver
import app.phoneapps.sms.smart.BankRegistry
import app.phoneapps.sms.smart.Classifier
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Senders
import app.phoneapps.sms.smart.Verdict
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

/**
 * Источник истины для SMS и MMS — системный провайдер Telephony. Репозиторий держит в памяти
 * готовый снимок (диалоги, спам, сообщения по диалогам; SMS и MMS вместе, по дате) и пересобирает его при изменениях:
 * ContentObserver на Telephony.Sms, Mms и MmsSms (callbackFlow), смена настроек классификации, свои записи.
 */
@OptIn(FlowPreview::class)
class SmsRepository(
    private val ctx: Context,
    private val store: LocalStore,
    val registry: BankRegistry,
    private val contacts: ContactsCache,
    private val settings: SettingsRepo,
    scope: CoroutineScope,
) {
    /** Свои изменения, которых провайдер не видит: решения пользователя (LocalStore), смена роли, отправка. */
    private val trigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Те же сигналы для связи с компьютером: отметки «спам / не спам» и правила отправителей надо выгрузить на сервер. */
    val refreshes: SharedFlow<Unit> = trigger

    /**
     * Снимок для экранов. Пока на него подписаны, наблюдатель за SMS/MMS включён и список пересобирается сам
     * (пачка изменений за 150 мс — одно чтение). Без подписчиков через 5 с наблюдатель снимается,
     * а последний снимок остаётся в кеше: экран после возврата сразу видит прошлый список, затем свежий.
     */
    val state: StateFlow<Snapshot> = merge(
        // Демо-сборка: системные SMS не трогаем совсем, даже наблюдателем.
        if (BuildConfig.DEMO) emptyFlow() else ctx.contentResolver.contentChanges(Sms.CONTENT_URI, Telephony.Mms.CONTENT_URI, Telephony.MmsSms.CONTENT_URI),
        trigger,
        // Настройки, влияющие на классификацию, пересчитывают список.
        settings.flow.map { Triple(it.filterEnabled, it.bankBadges, it.riskWarnings) }.distinctUntilChanged().drop(1).map { },
    )
        .debounce(150)
        .onStart { emit(Unit) }
        // Ошибка чтения не затирает прошлый снимок.
        .mapNotNull { runCatching { load() }.getOrNull() }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), Snapshot.EMPTY)

    /** Сообщения одного диалога (из того же снимка, поэтому кеш и наблюдатель общие). */
    fun thread(threadId: Long): Flow<List<Item>> = state.map { it.threads[threadId].orEmpty() }.distinctUntilChanged()

    fun requestRefresh() { trigger.tryEmit(Unit) }

    /** Адреса MMS по _id: провайдер отдаёт их по одному сообщению, а они не меняются. */
    private val mmsAddrs = java.util.concurrent.ConcurrentHashMap<Long, MmsReader.Addrs>()

    /** Название группового чата: «Группа: имя, имя и ещё N». */
    fun groupTitle(members: List<String>, prefs: Map<String, SenderPref> = store.senderPrefs()): String {
        val names = members.take(3).joinToString { identify(it, prefs).display }
        return "Группа: " + names + if (members.size > 3) " и ещё " + (members.size - 3) else ""
    }

    private fun canRead() = ctx.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    /** Кто отправитель: контакт, банк из реестра, похожее на банк имя, решения пользователя. */
    fun identify(address: String, prefs: Map<String, SenderPref> = store.senderPrefs()): SenderInfo {
        val kind = Senders.kind(address)
        val pref = prefs[Senders.prefKey(address)]
        // Контакт из книги телефона или скрытый контакт «Телефона»: для логики это одно и то же.
        val hit = if (kind == Senders.Kind.PHONE || kind == Senders.Kind.SHORT) contacts.lookup(address) else null
        val contact = hit?.name
        val bank = registry.match(address, kind)
        val lookalike = if (bank == null && contact == null) registry.lookalike(address, kind) else null
        return SenderInfo(
            address = address,
            kind = kind,
            contactName = contact,
            hiddenContact = hit?.hidden == true,
            bank = bank,
            official = bank?.names?.singleOrNull()?.let { registry.official(it) },
            lookalikeOf = lookalike,
            userTrusted = pref?.trusted == true,
            allSpam = pref?.allSpam == true,
            org = if (bank == null && contact == null && lookalike == null) app.phoneapps.sms.smart.Orgs.match(address, kind) else null,
            number = if (kind == Senders.Kind.PHONE && contact == null && bank == null && lookalike == null)
                app.phoneapps.sms.smart.NumberInfo.get(ctx, address) else null,
        )
    }

    fun verdict(msgId: Long, body: String, sender: SenderInfo, s: AppSettings, overrides: Map<Long, Boolean>): Verdict {
        val base = Classifier.classify(body, sender)
        // Оповещения РСЧС и МЧС не прячем ни по какому правилу: ошибка здесь стоит дороже лишнего сообщения.
        if (base.cls == app.phoneapps.sms.smart.MsgClass.ALERT) return base
        var hidden = s.filterEnabled && base.hidden
        var user = false
        if (sender.allSpam) { hidden = true; user = true }
        overrides[msgId]?.let { hidden = it; user = true }
        return base.copy(hidden = hidden, userSet = user)
    }

    private suspend fun load(): Snapshot = withContext(Dispatchers.IO) {
        if (!BuildConfig.DEMO && !canRead()) return@withContext Snapshot(true, emptyList(), emptyList(), emptyMap())
        val s = settings.current()
        val overrides = store.overrides()
        val fps = store.overrideFingerprints()
        val stale = HashSet<Long>()
        val prefs = store.senderPrefs()
        val senders = HashMap<String, SenderInfo>()
        val all = ArrayList<Item>(1024)
        var scanned = false // системная база прочитана целиком: только тогда можно убирать отметки пропавших сообщений
        fun add(m: Msg) {
            val info = senders.getOrPut(m.address) { identify(m.address, prefs) }
            // Отметка «спам/не спам» другого сообщения с тем же id (старое удалили, id достался новому) — не наша.
            val fp = fps[m.id]
            if (fp != null && fp != LocalStore.fingerprint(m.address, m.date, m.body)) stale += m.id
            val v = if (m.incoming) verdict(m.id, m.body, info, s, if (m.id in stale) emptyMap() else overrides) else Verdict.NONE
            all += Item(m, v, info)
        }
        // Демо-сборка: вымышленные диалоги идут через тот же разбор (отправители, банки, спам, риски).
        if (BuildConfig.DEMO) Demo.messages().forEach(::add) else ctx.contentResolver.query(
            Sms.CONTENT_URI,
            arrayOf(Sms._ID, Sms.THREAD_ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.TYPE, Sms.READ, Sms.SUBSCRIPTION_ID),
            "${Sms.TYPE} != ${Sms.MESSAGE_TYPE_DRAFT}", null, "${Sms.DATE} DESC",
        )?.use { c ->
            scanned = true
            while (c.moveToNext()) {
                add(Msg(
                    id = c.getLong(0), threadId = c.getLong(1), address = c.getString(2) ?: "",
                    body = c.getString(3) ?: "", date = c.getLong(4), type = c.getInt(5),
                    read = c.getInt(6) != 0, subId = if (c.isNull(7)) -1 else c.getInt(7),
                ))
            }
        }
        // MMS из той же базы (демо-сборка их не читает). Не прочитались — отметки MMS не трогаем.
        if (!BuildConfig.DEMO) {
            val mms = runCatching { MmsReader.all(ctx, mmsAddrs) }.getOrNull()
            if (mms == null) scanned = false else mms.forEach(::add)
            all.sortByDescending { it.msg.date }
        }
        // Отметки сообщений, которых больше нет, убираем: их id может занять новое сообщение.
        if (scanned) {
            val ids = all.mapTo(HashSet()) { it.msg.id }
            overrides.keys.filterTo(stale) { it !in ids }
            runCatching { store.dropOverrides(stale) }
        }
        val byThread = LinkedHashMap<Long, MutableList<Item>>()
        for (it in all) byThread.getOrPut(it.msg.threadId) { ArrayList() }.add(it)
        val conversations = ArrayList<Conversation>()
        for ((tid, list) in byThread) {
            val visible = list.firstOrNull { !it.verdict.hidden } ?: continue
            val unread = list.count { it.msg.incoming && !it.msg.read && !it.verdict.hidden }
            val addr = list.firstOrNull { it.msg.address.isNotBlank() }?.msg?.address ?: ""
            val members = list.firstNotNullOfOrNull { it.msg.mms?.members }
            // Чат из чёрного списка не держим в общем списке из-за одних своих ответов: он открывается из папки «Чёрный список».
            if (members == null && senders[addr]?.allSpam == true && list.none { it.msg.incoming && !it.verdict.hidden }) continue
            conversations += Conversation(tid, addr, visible, unread, senders[addr] ?: identify(addr, prefs), members?.let { groupTitle(it, prefs) })
        }
        val (blocked, spam) = all.filter { it.verdict.hidden }.partition { it.sender.allSpam }
        val threads = byThread.mapValues { (_, v) -> v.asReversed().toList() }
        Snapshot(true, conversations, spam, threads, blocked, prefs.filterValues { it.allSpam }.keys)
    }

    suspend fun markRead(threadId: Long) = withContext(Dispatchers.IO) {
        if (BuildConfig.DEMO) Demo.markRead(threadId) else {
            runCatching {
                ctx.contentResolver.update(Sms.CONTENT_URI, ContentValues().apply { put(Sms.READ, 1); put(Sms.SEEN, 1) },
                    "${Sms.THREAD_ID}=? AND ${Sms.READ}=0", arrayOf(threadId.toString()))
            }
            runCatching {
                ctx.contentResolver.update(Telephony.Mms.CONTENT_URI, ContentValues().apply { put(Telephony.Mms.READ, 1); put(Telephony.Mms.SEEN, 1) },
                    "${Telephony.Mms.THREAD_ID}=? AND ${Telephony.Mms.READ}=0", arrayOf(threadId.toString()))
            }
        }
        requestRefresh()
    }

    suspend fun deleteMessage(id: Long) = withContext(Dispatchers.IO) {
        if (BuildConfig.DEMO) Demo.deleteMessage(id)
        else if (id < 0) runCatching {
            // MMS (ключ — минус _id): строка, её адреса и части (файлы удаляет сам провайдер).
            ctx.contentResolver.delete(ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, -id), null, null)
            app.phoneapps.sms.receive.MmsDownloader.forget(ctx, -id)
        }
        else runCatching { ctx.contentResolver.delete(ContentUris.withAppendedId(Sms.CONTENT_URI, id), null, null) }
        store.setOverride(id, null)
        requestRefresh()
    }

    suspend fun deleteThread(threadId: Long) = withContext(Dispatchers.IO) {
        if (BuildConfig.DEMO) Demo.deleteThread(threadId)
        else runCatching {
            // Сначала id сообщений диалога: их отметки «спам/не спам» уходят вместе с ними.
            val ids = ctx.contentResolver.query(Sms.CONTENT_URI, arrayOf(Sms._ID), "${Sms.THREAD_ID}=?", arrayOf(threadId.toString()), null)
                ?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
            ctx.contentResolver.delete(Sms.CONTENT_URI, "${Sms.THREAD_ID}=?", arrayOf(threadId.toString()))
            store.dropOverrides(ids)
        }
        // MMS диалога — отдельно: отметки у них с минусом.
        if (!BuildConfig.DEMO) runCatching {
            val mms = ctx.contentResolver.query(Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID), "${Telephony.Mms.THREAD_ID}=?", arrayOf(threadId.toString()), null)
                ?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
            ctx.contentResolver.delete(Telephony.Mms.CONTENT_URI, "${Telephony.Mms.THREAD_ID}=?", arrayOf(threadId.toString()))
            store.dropOverrides(mms.map { -it })
            mms.forEach { app.phoneapps.sms.receive.MmsDownloader.forget(ctx, it) }
        }
        requestRefresh()
    }

    suspend fun setHidden(id: Long, hidden: Boolean) = withContext(Dispatchers.IO) {
        // Отпечаток сообщения рядом с отметкой: если id потом достанется другому сообщению, отметка к нему не перейдёт.
        val fp = if (BuildConfig.DEMO) null else if (id < 0) {
            // MMS: отпечаток по тому же адресу, дате и тексту, что видит снимок.
            state.value.threads.values.firstNotNullOfOrNull { l -> l.firstOrNull { it.msg.id == id } }?.msg?.let { LocalStore.fingerprint(it.address, it.date, it.body) }
        } else runCatching {
            ctx.contentResolver.query(ContentUris.withAppendedId(Sms.CONTENT_URI, id), arrayOf(Sms.ADDRESS, Sms.DATE, Sms.BODY), null, null, null)
                ?.use { c -> if (c.moveToFirst()) LocalStore.fingerprint(c.getString(0) ?: "", c.getLong(1), c.getString(2) ?: "") else null }
        }.getOrNull()
        store.setOverride(id, hidden, fp); requestRefresh()
    }

    suspend fun setSender(address: String, trusted: Boolean, allSpam: Boolean) = withContext(Dispatchers.IO) {
        store.setSender(Senders.prefKey(address), trusted, allSpam); requestRefresh()
    }

    fun threadIdFor(address: String): Long =
        if (BuildConfig.DEMO) Demo.threadIdFor(address) else Telephony.Threads.getOrCreateThreadId(ctx, address)

    /** Отправка: сначала запись в «Исходящие» (это обязанность SMS-приложения по умолчанию), затем SmsManager. Возвращает id записи. */
    suspend fun send(address: String, text: String, subId: Int = -1): Long = withContext(Dispatchers.IO) {
        // Демо-сборка: ничего не отправляется и не записывается в «Исходящие».
        if (BuildConfig.DEMO) { Demo.toast(ctx); return@withContext -1L }
        // В базу пишем ту SIM, с которой действительно уходит: по ней подпись у сообщения и следующий ответ.
        val sub = realSub(subId)
        val values = ContentValues().apply {
            put(Sms.ADDRESS, address); put(Sms.BODY, text); put(Sms.DATE, System.currentTimeMillis())
            put(Sms.READ, 1); put(Sms.SEEN, 1); put(Sms.TYPE, Sms.MESSAGE_TYPE_OUTBOX)
            if (sub >= 0) put(Sms.SUBSCRIPTION_ID, sub)
        }
        val uri = ctx.contentResolver.insert(Sms.Outbox.CONTENT_URI, values) ?: error("Не удалось сохранить сообщение")
        try {
            val sm = smsManager(sub)
            val parts = divide(sm, text)
            val intents = ArrayList<PendingIntent>(parts.size)
            parts.indices.forEach { i ->
                val it = Intent(ctx, SmsStatusReceiver::class.java)
                    .setAction(SmsStatusReceiver.ACTION_SENT)
                    .setData(uri.buildUpon().appendQueryParameter("part", i.toString()).build())
                    .putExtra(SmsStatusReceiver.EXTRA_URI, uri.toString())
                    .putExtra(SmsStatusReceiver.EXTRA_PART, i)
                    .putExtra(SmsStatusReceiver.EXTRA_PARTS, parts.size)
                intents += PendingIntent.getBroadcast(ctx, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            if (parts.size > 1) sm.sendMultipartTextMessage(address, null, parts, intents, null)
            else sm.sendTextMessage(address, null, text, intents[0], null)
        } catch (e: Exception) {
            setType(uri, Sms.MESSAGE_TYPE_FAILED)
            requestRefresh()
            throw e
        }
        requestRefresh()
        ContentUris.parseId(uri)
    }

    /** Части SMS ровно так, как их разделит send (для пределов команд с ПК). */
    fun divide(text: String, subId: Int = -1): ArrayList<String> = divide(smsManager(subId), text)

    /** На Pixel divideMessage для кириллицы без READ_PHONE_STATE падает с SecurityException — тогда делим сами (SmsSplit). */
    private fun divide(sm: SmsManager, text: String): ArrayList<String> = try { sm.divideMessage(text) } catch (e: SecurityException) { SmsSplit.parts(text) }

    fun setType(uri: Uri, type: Int) {
        if (BuildConfig.DEMO) return
        runCatching { ctx.contentResolver.update(uri, ContentValues().apply { put(Sms.TYPE, type) }, null, null) }
    }

    /**
     * SIM не указана (команда с ПК, ответ из уведомления) — явно берём SIM для SMS по умолчанию. Если список карт известен,
     * вынутая карта заменяется, а при «спрашивать каждый раз» (умолчания нет) берётся первая: без неё Android не отправит.
     */
    private fun realSub(subId: Int): Int {
        val def = SubscriptionManager.getDefaultSmsSubscriptionId()
        val active = Sims.state.value.map { it.subId }
        return if (active.isEmpty()) (if (subId >= 0) subId else def) else SimPick.of(subId, -1, def, active)
    }

    @Suppress("DEPRECATION")
    fun smsManager(subId: Int): SmsManager {
        val sub = realSub(subId)
        val valid = SubscriptionManager.isValidSubscriptionId(sub)
        return if (Build.VERSION.SDK_INT >= 31) {
            val base = ctx.getSystemService(SmsManager::class.java)
            if (valid) base.createForSubscriptionId(sub) else base
        } else {
            if (valid) SmsManager.getSmsManagerForSubscriptionId(sub) else SmsManager.getDefault()
        }
    }
}
