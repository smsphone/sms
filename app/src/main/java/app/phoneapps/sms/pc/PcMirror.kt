package app.phoneapps.sms.pc

import android.content.Context
import android.provider.Telephony.Sms
import app.phoneapps.sms.Graph
import app.phoneapps.sms.data.Msg
import app.phoneapps.sms.data.SenderPref
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Senders
import app.phoneapps.sms.smart.Verdict
import org.json.JSONArray
import org.json.JSONObject

/**
 * Переписка для зеркала на сервере (формат Msg в pc-bridge/PROTOCOL.md): SMS читаются из системы напрямую
 * и размечаются тем же разбором, что и экраны приложения (отправитель, банк, код, спам).
 * Выключены «Коды подтверждения» или «Спам и реклама» — текст таких SMS на сервер не уходит, вместо него заглушка.
 */
internal object PcMirror {
    private const val NOT_DRAFT = "${Sms.TYPE} != ${Sms.MESSAGE_TYPE_DRAFT}"
    const val CODE_HIDDEN = "Код скрыт: выключено в настройках"
    const val SPAM_HIDDEN = "Спам скрыт: выключено в настройках"

    /**
     * Что скрыто в зеркале и какой версией размечено: при смене индекс выгрузки не годится, переписка выгружается заново.
     * Версия нужна потому, что новый фильтр может иначе оценить старые SMS, а сами SMS при этом не меняются.
     */
    fun view(p: PcPrefs, version: Int = app.phoneapps.sms.BuildConfig.VERSION_CODE): String = "codes=${p.codes};spam=${p.spam};v=$version"

    fun typeName(t: Int) = when (t) {
        Sms.MESSAGE_TYPE_INBOX -> "in"; Sms.MESSAGE_TYPE_SENT -> "out"; Sms.MESSAGE_TYPE_OUTBOX -> "outbox"
        Sms.MESSAGE_TYPE_FAILED -> "failed"; Sms.MESSAGE_TYPE_QUEUED -> "queued"; else -> "out"
    }

    /**
     * Решение пользователя о входящем SMS для индекса: отметка «спам / не спам» и правило отправителя. Без решений — пусто.
     * Сами SMS при этом не меняются, поэтому без этой части старые сообщения не выгрузились бы с новой оценкой.
     */
    fun mark(hidden: Boolean?, pref: SenderPref?): String {
        val m = when (hidden) { true -> "h"; false -> "s"; null -> "" } +
            (if (pref?.trusted == true) "t" else "") + (if (pref?.allSpam == true) "b" else "")
        return if (m.isEmpty()) "" else "|$m"
    }

    /** Краткий индекс для поиска изменений: mid → «прочитано|тип» и решение пользователя, если оно есть (см. mark). */
    fun brief(ctx: Context): Map<String, String> {
        val out = HashMap<String, String>()
        val overrides = Graph.store.overrides()
        val prefs = Graph.store.senderPrefs()
        val rules = HashMap<String, SenderPref?>()
        ctx.contentResolver.query(Sms.CONTENT_URI, arrayOf(Sms._ID, Sms.READ, Sms.TYPE, Sms.ADDRESS), NOT_DRAFT, null, null)?.use { r ->
            while (r.moveToNext()) {
                val id = r.getLong(0); val type = r.getInt(2); val address = r.getString(3) ?: ""
                val mark = if (type != Sms.MESSAGE_TYPE_INBOX) "" else
                    mark(overrides[id], if (prefs.isEmpty()) null else rules.getOrPut(address) { prefs[Senders.prefKey(address)] })
                out[id.toString()] = r.getInt(1).toString() + "|" + typeName(type) + mark
            }
        }
        return out
    }

    /** Выбранные сообщения целиком; p — что отправлять на компьютер (коды, спам). */
    suspend fun messages(ctx: Context, mids: List<String>, p: PcPrefs): JSONArray {
        val out = JSONArray()
        val ids = mids.mapNotNull { it.toLongOrNull() }
        if (ids.isEmpty()) return out
        val repo = Graph.repo
        val s = Graph.settings.current()
        val overrides = Graph.store.overrides()
        val prefs = Graph.store.senderPrefs()
        val senders = HashMap<String, SenderInfo>()
        ctx.contentResolver.query(Sms.CONTENT_URI,
            arrayOf(Sms._ID, Sms.THREAD_ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.TYPE, Sms.READ, Sms.SUBSCRIPTION_ID),
            "$NOT_DRAFT AND ${Sms._ID} IN (${ids.joinToString(",")})", null, "${Sms.DATE} DESC")?.use { c ->
            while (c.moveToNext()) {
                val m = Msg(c.getLong(0), c.getLong(1), c.getString(2) ?: "", c.getString(3) ?: "", c.getLong(4), c.getInt(5), c.getInt(6) != 0,
                    if (c.isNull(7)) -1 else c.getInt(7))
                val info = senders.getOrPut(m.address) { repo.identify(m.address, prefs) }
                val v = if (m.incoming) repo.verdict(m.id, m.body, info, s, overrides) else Verdict.NONE
                val bank = info.official?.bank ?: info.bank?.title
                val tag = if (m.incoming) PcEvents.tag(v, info) else null
                val hideCode = !p.codes && (tag == "code" || v.code != null)
                val hideSpam = !p.spam && tag == "spam"
                val body = when { hideCode -> CODE_HIDDEN; hideSpam -> SPAM_HIDDEN; else -> m.body }
                out.put(JSONObject().apply {
                    put("mid", m.id.toString()); put("thread", m.threadId); put("address", m.address)
                    put("name", PcEvents.name(info) ?: JSONObject.NULL); put("body", body); put("at", m.date)
                    put("type", typeName(m.type)); put("read", m.read); put("sim", if (m.subId >= 0) m.subId else JSONObject.NULL)
                    put("tag", tag ?: JSONObject.NULL)
                    // Коды выключены — поля code нет совсем.
                    if (!hideCode) put("code", v.code ?: JSONObject.NULL)
                    put("note", (if (m.incoming && bank != null) "известный отправитель: $bank" else null) ?: JSONObject.NULL)
                    put("logo", PcEvents.logo(info) ?: JSONObject.NULL)
                })
            }
        }
        return out
    }
}
