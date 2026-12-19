package app.phoneapps.sms.receive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import app.phoneapps.sms.Graph
import app.phoneapps.sms.notify.Notifier
import kotlinx.coroutines.launch

/**
 * MMS в первой версии не загружаются. Чтобы сообщение не потерялось молча (требование ТЗ),
 * показываем уведомление с объяснением — только на само извещение о новом MMS (m-notification-ind),
 * не на отчёты о доставке и прочтении. Касание открывает диалог с отправителем.
 * Отправитель проверяется так же, как у SMS: реестр банков, похожие на банк имена, «всё от отправителя — в спам».
 */
class MmsWapPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Не разобрали заголовок — лучше лишнее уведомление, чем молча потерянное MMS. Но без отправителя:
        // имя из неразобранного заголовка показывать нельзя.
        val head = intent.getByteArrayExtra("data")?.let(MmsPdu::parse) ?: MmsPdu.Head(MmsPdu.NOTIFICATION_IND, null)
        if (head.type != MmsPdu.NOTIFICATION_IND) return
        val ctx = context.applicationContext
        val pending = goAsync()
        Graph.scope.launch {
            try {
                val s = Graph.settings.current()
                val sender = head.from?.let { a -> runCatching { Graph.repo.identify(a) }.getOrNull() }
                // Пользователь отправил всё от этого отправителя в спам — как у SMS, без уведомления (если не включено иное).
                if (sender != null && sender.allSpam && !s.notifySpam) return@launch
                val thread = sender?.let { runCatching { Telephony.Threads.getOrCreateThreadId(ctx, it.address) }.getOrNull() } ?: -1L
                Notifier.notifyMms(ctx, thread, sender, s.bankBadges)
            } finally { pending.finish() }
        }
    }
}

/** Начало заголовка MMS (OMA MMS Encapsulation): тип PDU и адрес отправителя. Без Android, проверяется юнит-тестом. */
object MmsPdu {
    const val NOTIFICATION_IND = 0x82
    const val DELIVERY_IND = 0x86
    const val READ_ORIG_IND = 0x88

    data class Head(val type: Int, val from: String?)

    fun parse(pdu: ByteArray): Head? {
        if (pdu.size < 2 || (pdu[0].toInt() and 0xff) != 0x8C) return null
        val type = pdu[1].toInt() and 0xff
        var i = 2
        var from: String? = null
        fun u(k: Int) = pdu[k].toInt() and 0xff
        fun text(start: Int): Pair<String, Int>? {
            var e = start
            while (e < pdu.size && pdu[e].toInt() != 0) e++
            if (e >= pdu.size) return null
            return String(pdu, start, e - start, Charsets.UTF_8) to e + 1
        }
        // Идём по известным полям в начале заголовка, пока не найдём «From» (0x89).
        while (i < pdu.size && from == null) {
            when (u(i)) {
                0x98 -> i = text(i + 1)?.second ?: return Head(type, null)          // X-Mms-Transaction-Id
                0x8D -> i += 2                                                       // X-Mms-MMS-Version
                0x89 -> {                                                            // From: длина, 0x80 (адрес есть), строка
                    if (i + 2 >= pdu.size) break
                    var p = i + 1
                    var len = u(p)
                    if (len == 0x1F) { p++; len = 0; while (p < pdu.size) { val b = u(p); len = (len shl 7) or (b and 0x7f); if ((b and 0x80) == 0) break; p++ } }
                    p++
                    if (p < pdu.size && u(p) == 0x80) {
                        var q = p + 1
                        if (q < pdu.size && u(q) in 0x01..0x1E) q += 2                  // набор символов перед строкой
                        from = text(q)?.first?.substringBefore("/TYPE=")?.let(::plausibleSender)
                    }
                    break
                }
                else -> break
            }
        }
        return Head(type, from)
    }

    /**
     * Адрес отправителя, который можно показать: 1–40 символов, без управляющих и невидимых символов
     * (смена направления текста, нулевая ширина), иначе null — уведомление без отправителя.
     */
    fun plausibleSender(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty() || t.length > 40) return null
        if (t.any { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() || it == '\uFFFD' }) return null
        return t
    }
}
