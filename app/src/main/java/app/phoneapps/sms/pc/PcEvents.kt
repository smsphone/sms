package app.phoneapps.sms.pc

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import app.phoneapps.sms.data.Peer
import app.phoneapps.sms.smart.MsgClass
import app.phoneapps.sms.smart.RiskLevel
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Verdict

/** Как SMS выглядит на компьютере: метка, логотип, пометка. Тот же разбор, что на экранах приложения. */
object PcEvents {
    /** Метка для компьютера: bank | code | spam | personal | service. */
    fun tag(v: Verdict, s: SenderInfo): String? = when {
        v.cls == MsgClass.OTP -> "code"
        // «Не спам», нажатое пользователем, сильнее фильтра: реклама с такой отметкой видна и на компьютере.
        v.hidden || (v.cls == MsgClass.AD && !v.userSet) -> "spam"
        s.bank != null || s.official != null -> "bank"
        v.cls == MsgClass.PERSONAL || s.contactName != null -> "personal"
        v.cls == MsgClass.OPERATION || v.cls == MsgClass.SECURITY || v.cls == MsgClass.SERVICE || v.cls == MsgClass.ALERT -> "service"
        else -> null
    }

    /** Логотип как в приложении: путь в assets (logos/… или orglogos/…), сервер показывает тот же файл. */
    fun logo(s: SenderInfo): String? = when {
        s.lookalikeOf != null || s.contactName != null -> null
        s.bank != null && !s.bank.shared && s.official?.logo != null -> s.official.logo
        else -> s.org?.logo
    }

    /** Имя отправителя: контакт, банк, организация или подпись из «Телефона». */
    fun name(s: SenderInfo): String? = s.contactName ?: bank(s) ?: s.org?.name ?: s.number?.name

    private fun bank(s: SenderInfo) = s.official?.bank ?: s.bank?.title

    /** Банк — только «известный отправитель», не «проверенный»: имя отправителя SMS можно подделать. */
    fun note(s: SenderInfo, v: Verdict?): String? {
        val bank = bank(s)
        return when {
            v != null && v.danger -> v.risks.firstOrNull { it.level == RiskLevel.DANGER }?.text
            bank != null -> "известный отправитель: $bank"
            s.lookalikeOf != null -> "похоже на ${s.lookalikeOf}"
            else -> null
        }
    }

    /** Новая входящая SMS — на компьютер (если подключено и такие выбраны). */
    fun sms(address: String, body: String, at: Long, s: SenderInfo, v: Verdict) {
        PcLink.report("sms", address, name(s), body, tag(v, s), v.code, note(s, v), at, logo(s))
    }
}

/**
 * Вход для «Телефона»: звонки он сообщает сюда, а на компьютер их отправляют «Сообщения» (сеть и ключ — здесь).
 *
 * insert content://app.phoneapps.sms.pcevents/call: kind (call | missed), from, name, tag, note, logo, at.
 *   «call» старше 2 минут отбрасывается. Если компьютер не подключён или вид события выключен — тоже.
 * query  content://app.phoneapps.sms.pcevents/state: linked, call, missed (1/0) — чтобы «Телефон» зря не опознавал номер.
 *
 * Доступ — разрешение NUMBER_INFO (signature) и ещё раз проверка подписи звонящего в каждом вызове.
 */
class PcEventsProvider : ContentProvider() {
    /** Провайдер создаётся раньше SmsApp.onCreate: связь с ПК поднимаем сами, иначе первый звонок «Телефона» потеряется. */
    override fun onCreate(): Boolean {
        context?.let(PcLink::init)
        return true
    }

    private fun trusted() = context?.let { PcLink.init(it); Peer.callerTrusted(it) } == true

    override fun insert(uri: Uri, v: ContentValues?): Uri? {
        if (!trusted() || uri.lastPathSegment != "call" || v == null) return null
        val kind = v.getAsString("kind")?.takeIf { it == "call" || it == "missed" } ?: return null
        val from = v.getAsString("from") ?: return null
        val at = v.getAsLong("at") ?: System.currentTimeMillis()
        if (kind == "call" && System.currentTimeMillis() - at > PcLink.CALL_TTL_MS) return null
        val tag = v.getAsString("tag")?.takeIf { it in TAGS }
        // null — «Телефон» не отметит пропущенный как отправленный и попробует снова при следующем.
        val ok = runCatching { PcLink.report(kind, from, v.getAsString("name"), null, tag, null, v.getAsString("note"), at, v.getAsString("logo")) }.getOrDefault(false)
        return if (ok) uri else null
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        if (!trusted()) return null
        val s = PcLink.state.value
        return MatrixCursor(arrayOf("linked", "call", "missed")).apply {
            addRow(arrayOf<Any>(if (s.linked) 1 else 0, if (PcLink.wants("call")) 1 else 0, if (PcLink.wants("missed")) 1 else 0))
        }
    }

    override fun getType(uri: Uri): String? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    private companion object { val TAGS = setOf("bank", "code", "spam", "personal", "service") }
}
