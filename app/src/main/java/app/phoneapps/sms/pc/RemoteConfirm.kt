package app.phoneapps.sms.pc

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.util.Log
import app.phoneapps.sms.Graph
import app.phoneapps.sms.Roles
import app.phoneapps.sms.notify.Notifier
import app.phoneapps.sms.smart.Classifier
import app.phoneapps.sms.smart.MsgClass
import app.phoneapps.sms.smart.Senders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Подтверждение на телефоне для команд с ПК: SMS на «опасный» адрес или сверх пределов (см. RemoteGuard), любой звонок,
 * «опасное» удаление. Запросы лежат в noBackupFilesDir (pc_confirm.json) и живут 10 минут, ждать ответа могут не больше трёх.
 * Там же (pc_sent.json) — время каждой части SMS, отправленной с ПК без подтверждения за последние сутки.
 */
object RemoteConfirm {
    internal const val FILE = "pc_confirm.json"
    internal const val SENT = "pc_sent.json"
    const val ACTION_OK = "app.phoneapps.sms.pc.CONFIRM_OK"
    const val ACTION_NO = "app.phoneapps.sms.pc.CONFIRM_NO"
    const val EXTRA_ID = "id"
    private val lock = Any()
    @Volatile private var bankPhones: Set<String>? = null

    private fun file(ctx: Context) = File(ctx.noBackupFilesDir, FILE)
    private fun sentFile(ctx: Context) = File(ctx.noBackupFilesDir, SENT)

    /**
     * Адрес с ПК так, как его увидит сеть: цифры Unicode — в ASCII, без пробелов, скобок и дефисов
     * (PhoneNumberUtils.extractNetworkPortion). null — это не номер телефона.
     */
    fun normalize(raw: String): String? {
        val a = RemoteGuard.ascii(raw).trim()
        if (!RemoteGuard.phoneAddress(a)) return null
        val n = runCatching { PhoneNumberUtils.extractNetworkPortion(a) }.getOrNull() ?: RemoteGuard.clean(a)
        return n.takeIf { RemoteGuard.phoneAddress(it) }
    }

    /** На сколько частей разделится SMS: как при отправке (divideMessage, при SecurityException — SmsSplit). */
    fun parts(text: String, sim: Int): Int = runCatching { Graph.repo.divide(text, sim).size }
        .getOrElse { app.phoneapps.sms.data.SmsSplit.parts(text).size }.coerceAtLeast(1)

    /** Почему SMS с ПК на этот адрес требует подтверждения; null — можно отправить сразу. */
    fun sendReason(ctx: Context, address: String, parts: Int): String? {
        // Не удалось опознать отправителя — считаем, что это может быть банк.
        val bank = runCatching { Graph.repo.identify(address) }.getOrNull()?.let { it.isBank || it.lookalikeOf != null } ?: true
        val now = System.currentTimeMillis()
        return RemoteGuard.sendReason(address, bank, emergency(ctx, address), phones(ctx), sentTimes(ctx, now), now, parts)
    }

    /** Экстренный номер. Ошибка проверки — считаем экстренным: значит, только с подтверждением. */
    private fun emergency(ctx: Context, address: String): Boolean = runCatching {
        ctx.getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(RemoteGuard.clean(address)) ?: true
    }.getOrDefault(true)

    /** Официальный номер банка из assets/bank_official.json (телефоны и номера, с которых звонит банк). */
    fun bankPhone(ctx: Context, address: String): Boolean = RemoteGuard.digitsKey(address) in phones(ctx)

    private fun phones(ctx: Context): Set<String> = bankPhones ?: runCatching {
        RemoteGuard.bankPhones(ctx.assets.open("bank_official.json").bufferedReader().use { it.readText() })
    }.getOrDefault(emptySet()).also { bankPhones = it }

    /** По записи на каждую часть SMS, ушедшую без подтверждения за последние сутки. */
    private fun sentTimes(ctx: Context, now: Long): List<Long> = synchronized(lock) {
        val a = runCatching { JSONArray(sentFile(ctx).readText()) }.getOrElse { JSONArray() }
        RemoteGuard.recentDay(List(a.length()) { a.optLong(it) }, now)
    }

    /** SMS из parts частей ушла с ПК без подтверждения: учесть в пределах за час и сутки. */
    fun countSent(ctx: Context, parts: Int) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            sentFile(ctx).writeText(JSONArray(sentTimes(ctx, now) + List(parts.coerceAtLeast(1)) { now }).toString())
        }
    }

    /** Запросы не старше 10 минут. */
    private fun pending(ctx: Context, now: Long): JSONObject {
        val all = runCatching { JSONObject(file(ctx).readText()) }.getOrElse { JSONObject() }
        all.keys().asSequence().toList().forEach { k ->
            val created = all.optJSONObject(k)?.optLong("created") ?: 0L
            if (now - created !in 0..RemoteGuard.MAX_AGE) all.remove(k)
        }
        return all
    }

    /**
     * Запомнить команду и показать запрос подтверждения. null — запрос показан; иначе текст ошибки для страницы:
     * уведомления выключены (подтвердить нечем) или уже ждут ответа MAX_PENDING запросов. Команда тогда не выполняется.
     */
    fun ask(ctx: Context, id: String, type: String, args: JSONObject, title: String, text: String, okLabel: String): String? {
        if (!Notifier.canAsk(ctx)) return "Нужно подтверждение на телефоне, но уведомления «Сообщений» выключены"
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val all = pending(ctx, now)
            val others = all.keys().asSequence().count { it != id }
            if (others >= RemoteGuard.MAX_PENDING)
                return "На телефоне уже ждут ответа ${RemoteGuard.MAX_PENDING} запроса с ПК: ответьте на них или подождите 10 минут"
            all.put(id, JSONObject().put("type", type).put("args", args).put("created", now))
            file(ctx).writeText(all.toString())
        }
        Notifier.notifyRemoteAsk(ctx, id, title, text, okLabel, intent(ctx, id, ACTION_OK), intent(ctx, id, ACTION_NO), RemoteGuard.MAX_AGE)
        return null
    }

    /** Явный неизменяемый PendingIntent в свой неэкспортированный приёмник; data делает его отдельным для каждого запроса. */
    private fun intent(ctx: Context, id: String, action: String) = PendingIntent.getBroadcast(
        ctx, 0,
        Intent(ctx, RemoteConfirmReceiver::class.java).setAction(action)
            .setData(Uri.fromParts("pcconfirm", id, null)).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Забрать запрос (один раз). null — нет такого или он старше 10 минут. */
    private fun take(ctx: Context, id: String): JSONObject? = synchronized(lock) {
        val all = pending(ctx, System.currentTimeMillis())
        val p = all.optJSONObject(id)
        all.remove(id)
        runCatching { file(ctx).writeText(all.toString()) }
        p
    }

    /** Ответ пользователя на запрос. Итог на сервер повторно не уходит: только короткое уведомление здесь. */
    suspend fun answer(ctx: Context, id: String, ok: Boolean) {
        Notifier.cancelRemoteAsk(ctx, id)
        val p = take(ctx, id)
        if (!ok) return
        if (p == null) { Notifier.notifyRemoteInfo(ctx, "Запрос с ПК устарел", "Ничего не сделано: подтвердить можно в течение 10 минут."); return }
        if (!PcRemote.wanted()) { Notifier.notifyRemoteInfo(ctx, "Управление с ПК выключено", "Ничего не сделано."); return }
        val a = p.optJSONObject("args") ?: JSONObject()
        when (p.optString("type")) {
            "send" -> {
                val address = a.optString("address"); val text = a.optString("text")
                (RemoteGuard.checkSend(address, text) ?: RemoteGuard.NOT_PHONE.takeIf { normalize(address) != address })
                    ?.let { Notifier.notifyRemoteInfo(ctx, "Не отправлено с ПК", it); return }
                runCatching { Graph.repo.send(address, text, a.optInt("sim", -1)) }
                    .onSuccess { sent(ctx, address, text) }
                    .onFailure { e -> Notifier.notifyRemoteInfo(ctx, "Не отправлено с ПК: " + who(address), errorText(ctx, e)) }
            }
            "call" -> {
                if (!PcLink.state.value.prefs.remoteCalls) { Notifier.notifyRemoteInfo(ctx, "Звонки с ПК выключены", "Ничего не сделано."); return }
                val number = a.optString("number")
                val err = Dialer.call(ctx, number)
                if (err == null) Notifier.notifyRemoteInfo(ctx, "Звонок с ПК: " + who(number))
                else Notifier.notifyRemoteInfo(ctx, "Не удалось позвонить с ПК: " + who(number), err)
            }
            "delete" -> runCatching { delete(ctx, a) }
                .onFailure { e -> if (e is CancellationException) throw e; Notifier.notifyRemoteInfo(ctx, "Не удалено с ПК", errorText(ctx, e)) }
        }
    }

    // ---------- Удаление и «прочитано» с ПК ----------

    /** Аргументы удаления: mids (список id SMS) или thread (весь чат). */
    private fun mids(a: JSONObject): List<Long>? = a.optJSONArray("mids")?.let { m -> List(m.length()) { m.getString(it).toLong() } }

    /** Почему удаление с ПК требует подтверждения; null — можно сразу. */
    fun deleteReason(ctx: Context, a: JSONObject): String? {
        val mids = mids(a) ?: return RemoteGuard.deleteReason(wholeThread = true, count = 0, fresh = false)
        return RemoteGuard.deleteReason(false, mids.size, mids.size <= RemoteGuard.MAX_DELETE && freshSensitive(ctx, mids = mids))
    }

    /** Запрос «С ПК: удалить …?» для удаления, которому нужно подтверждение. null — запрос показан, иначе текст ошибки. */
    fun askDelete(ctx: Context, id: String, a: JSONObject, why: String): String? {
        val mids = mids(a)
        val args = if (mids != null) JSONObject().put("mids", JSONArray(mids.map { it.toString() })) else JSONObject().put("thread", a.getLong("thread"))
        val title: String; val text: String
        if (mids != null) {
            title = "С ПК: удалить " + RemoteGuard.messages(mids.size) + "?"
            text = "Нужно подтверждение: $why."
        } else {
            val (count, address) = threadBrief(ctx, a.getLong("thread"))
            title = "С ПК: удалить весь чат" + (address?.let { " с " + who(it) } ?: "") + "?"
            text = RemoteGuard.messages(count) + ". Нужно подтверждение: $why."
        }
        return ask(ctx, id, "delete", args, title, text, "Удалить")
    }

    /** Удалить сообщения (mids) или весь чат (thread) и сообщить об этом уведомлением. */
    suspend fun delete(ctx: Context, a: JSONObject) {
        val repo = Graph.repo
        val mids = mids(a)
        if (mids != null) {
            for (m in mids) repo.deleteMessage(m)
            Notifier.notifyRemoteInfo(ctx, "Удалено с ПК: " + RemoteGuard.messages(mids.size))
        } else a.getLong("thread").let { t ->
            val (count, address) = threadBrief(ctx, t)
            repo.deleteThread(t); Notifier.cancel(ctx, t)
            Notifier.notifyRemoteInfo(ctx, "Удалено с ПК: " + RemoteGuard.messages(count),
                "Весь чат" + (address?.let { " с " + who(it) } ?: ""))
        }
    }

    /** Сколько SMS в диалоге и адрес собеседника: для запроса и уведомления об удалении с ПК. */
    private fun threadBrief(ctx: Context, threadId: Long): Pair<Int, String?> = runCatching {
        ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS), "${Telephony.Sms.THREAD_ID}=?", arrayOf(threadId.toString()), null)
            ?.use { c -> c.count to (if (c.moveToFirst()) c.getString(0) else null) }
    }.getOrNull() ?: (0 to null)

    /**
     * Есть ли среди входящих SMS моложе 15 минут (выбранных mids или всего диалога thread) код или SMS банка.
     * Не удалось проверить — считаем, что есть.
     */
    fun freshSensitive(ctx: Context, mids: List<Long>? = null, thread: Long? = null): Boolean = runCatching {
        val since = System.currentTimeMillis() - RemoteGuard.FRESH
        val where = StringBuilder("${Telephony.Sms.TYPE}=${Telephony.Sms.MESSAGE_TYPE_INBOX} AND ${Telephony.Sms.DATE}>=?")
        val args = arrayListOf(since.toString())
        when {
            mids != null -> { if (mids.isEmpty()) return@runCatching false; where.append(" AND ${Telephony.Sms._ID} IN (").append(mids.joinToString(",")).append(")") }
            thread != null -> { where.append(" AND ${Telephony.Sms.THREAD_ID}=?"); args += thread.toString() }
            else -> return@runCatching false
        }
        val repo = Graph.repo
        ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY), where.toString(), args.toTypedArray(), null)!!
            .use { c ->
                var hit = false
                while (!hit && c.moveToNext()) {
                    val info = repo.identify(c.getString(0) ?: "")
                    val v = Classifier.classify(c.getString(1) ?: "", info)
                    hit = info.isBank || info.official != null || v.code != null || v.cls == MsgClass.OTP
                }
                hit
            }
    }.getOrDefault(true)

    /** «Прочитано» с ПК: если в диалоге свежий код или SMS банка — заметное уведомление в канале подтверждений. */
    fun readAlert(ctx: Context, thread: Long) {
        if (!freshSensitive(ctx, thread = thread)) return
        val (_, address) = threadBrief(ctx, thread)
        Notifier.notifyRemoteAlert(ctx, "С ПК отмечено прочитанным: " + (address?.let { who(it) } ?: "чат"),
            "В чате код или SMS банка за последние 15 минут. Если это были не вы, выключите управление с ПК.")
    }

    /** «Отправлено с ПК: …» — после любой отправки с ПК, с подтверждением или без. */
    fun sent(ctx: Context, address: String, text: String) =
        Notifier.notifyRemoteInfo(ctx, "Отправлено с ПК: " + who(address), RemoteGuard.preview(text))

    /** Кому: название (контакт, банк) и технический адрес. */
    fun who(address: String): String {
        val tech = Senders.technical(address)
        val name = runCatching { Graph.repo.identify(address).display }.getOrNull()
        return if (name != null && name != tech) "$name ($tech)" else tech
    }

    /** Текст ошибки для ПК и уведомления. SecurityException бывает не только у «не основного» приложения — тогда показываем саму ошибку. */
    fun errorText(ctx: Context, e: Throwable): String {
        // В журнал — только класс: в сообщении и стеке могут быть номер или текст SMS.
        Log.w("PcRemote", "command failed: " + e.javaClass.name)
        return if (e is SecurityException && !Roles.isDefaultSms(ctx)) "«Сообщения» не выбраны приложением SMS по умолчанию"
        else e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
    }
}

/** Кнопки «Отправить» / «Позвонить» / «Удалить» / «Отклонить» в запросе подтверждения. Не экспортирован: только свои PendingIntent. */
class RemoteConfirmReceiver : BroadcastReceiver() {
    private companion object { const val UNLOCK_NOTE = -9 }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(RemoteConfirm.EXTRA_ID) ?: return
        val ok = when (intent.action) {
            RemoteConfirm.ACTION_OK -> true
            RemoteConfirm.ACTION_NO -> false
            else -> return
        }
        val ctx = context.applicationContext
        // До Android 12 setAuthenticationRequired не действует: кнопка нажимается и на заблокированном экране.
        // Тогда ничего не выполняем, запрос остаётся в силе.
        if (ok && Build.VERSION.SDK_INT < 31 && ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) {
            Notifier.notifyRemoteAlert(ctx, "Разблокируйте телефон и нажмите ещё раз", secret = false, id = UNLOCK_NOTE)
            return
        }
        val pending = goAsync()
        Graph.scope.launch {
            try { RemoteConfirm.answer(ctx, id, ok) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w("PcRemote", "confirm: " + e.javaClass.simpleName) }
            finally { pending.finish() }
        }
    }
}
