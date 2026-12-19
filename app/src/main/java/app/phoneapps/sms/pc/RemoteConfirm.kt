package app.phoneapps.sms.pc

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telephony.TelephonyManager
import android.util.Log
import app.phoneapps.sms.Graph
import app.phoneapps.sms.Roles
import app.phoneapps.sms.notify.Notifier
import app.phoneapps.sms.smart.Senders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Подтверждение на телефоне для команд с ПК: SMS на «опасный» адрес (см. RemoteGuard) и любой звонок.
 * Запросы лежат в noBackupFilesDir (pc_confirm.json) и живут 10 минут. Там же (pc_sent.json) — время SMS,
 * отправленных с ПК без подтверждения за последний час.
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

    /** Почему SMS с ПК на этот адрес требует подтверждения; null — можно отправить сразу. */
    fun sendReason(ctx: Context, address: String): String? {
        // Не удалось опознать отправителя — считаем, что это может быть банк.
        val bank = runCatching { Graph.repo.identify(address) }.getOrNull()?.let { it.isBank || it.lookalikeOf != null } ?: true
        val now = System.currentTimeMillis()
        return RemoteGuard.sendReason(address, bank, emergency(ctx, address), phones(ctx), sentTimes(ctx, now), now)
    }

    /** Экстренный номер. Ошибка проверки — считаем экстренным: значит, только с подтверждением. */
    private fun emergency(ctx: Context, address: String): Boolean = runCatching {
        ctx.getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(RemoteGuard.clean(address)) ?: true
    }.getOrDefault(true)

    private fun phones(ctx: Context): Set<String> = bankPhones ?: runCatching {
        RemoteGuard.bankPhones(ctx.assets.open("bank_official.json").bufferedReader().use { it.readText() })
    }.getOrDefault(emptySet()).also { bankPhones = it }

    private fun sentTimes(ctx: Context, now: Long): List<Long> = synchronized(lock) {
        val a = runCatching { JSONArray(sentFile(ctx).readText()) }.getOrElse { JSONArray() }
        RemoteGuard.recent(List(a.length()) { a.optLong(it) }, now)
    }

    /** SMS с ПК ушла без подтверждения: учесть в часовом пределе. */
    fun countSent(ctx: Context) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            sentFile(ctx).writeText(JSONArray(sentTimes(ctx, now) + now).toString())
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
     * Запомнить команду и показать запрос подтверждения. false — уведомления выключены:
     * подтвердить нечем, команда не выполняется.
     */
    fun ask(ctx: Context, id: String, type: String, args: JSONObject, title: String, text: String, okLabel: String): Boolean {
        if (!Notifier.canAsk(ctx)) return false
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val all = pending(ctx, now)
            all.put(id, JSONObject().put("type", type).put("args", args).put("created", now))
            file(ctx).writeText(all.toString())
        }
        Notifier.notifyRemoteAsk(ctx, id, title, text, okLabel, intent(ctx, id, ACTION_OK), intent(ctx, id, ACTION_NO), RemoteGuard.MAX_AGE)
        return true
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
                RemoteGuard.checkSend(address, text)?.let { Notifier.notifyRemoteInfo(ctx, "Не отправлено с ПК", it); return }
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
        }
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
        Log.w("PcRemote", "command failed", e)
        return if (e is SecurityException && !Roles.isDefaultSms(ctx)) "«Сообщения» не выбраны приложением SMS по умолчанию"
        else e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
    }
}

/** Кнопки «Отправить» / «Позвонить» / «Отклонить» в запросе подтверждения. Не экспортирован: только свои PendingIntent. */
class RemoteConfirmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(RemoteConfirm.EXTRA_ID) ?: return
        val ok = when (intent.action) {
            RemoteConfirm.ACTION_OK -> true
            RemoteConfirm.ACTION_NO -> false
            else -> return
        }
        val ctx = context.applicationContext
        val pending = goAsync()
        Graph.scope.launch {
            try { RemoteConfirm.answer(ctx, id, ok) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w("PcRemote", "confirm: " + e.javaClass.simpleName) }
            finally { pending.finish() }
        }
    }
}
