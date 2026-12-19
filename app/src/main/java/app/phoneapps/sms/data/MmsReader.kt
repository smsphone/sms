package app.phoneapps.sms.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony.Mms
import android.telephony.TelephonyManager
import app.phoneapps.sms.receive.MmsDownloader
import app.phoneapps.sms.receive.MmsPdu
import app.phoneapps.sms.smart.Senders

/**
 * Чтение MMS из системного провайдера (content://mms, части — content://mms/part, адреса — content://mms/ID/addr)
 * в общий вид Msg. Даты MMS в базе — в секундах. Черновики не читаются, как и у SMS.
 */
internal object MmsReader {
    /** Типы адресов в content://mms/ID/addr (номера полей заголовка MMS). */
    const val ADDR_FROM = 0x89
    const val ADDR_TO = 0x97
    const val ADDR_CC = 0x82

    /** Отправитель неизвестен (поля From нет или оно подозрительное). */
    const val UNKNOWN = "Неизвестно"

    class Addrs(val from: String?, val to: List<String>)

    private const val TYPES = "${MmsPdu.SEND_REQ},${MmsPdu.NOTIFICATION_IND},${MmsPdu.RETRIEVE_CONF}"
    private val PART_URI: Uri = Uri.parse("content://mms/part")

    /**
     * Все MMS, кроме черновиков, новые первыми; null — провайдер не ответил.
     * cache — адреса по _id (они не меняются): провайдер отдаёт их только по одному сообщению за запрос.
     */
    fun all(ctx: Context, cache: MutableMap<Long, Addrs>): List<Msg>? =
        read(ctx, "${Mms.MESSAGE_BOX} != ${Mms.MESSAGE_BOX_DRAFTS} AND ${Mms.MESSAGE_TYPE} IN ($TYPES)", null, cache, Int.MAX_VALUE, evict = true)

    /** Загруженные непрочитанные входящие MMS диалога (для уведомления), новые первыми. */
    fun unread(ctx: Context, threadId: Long, limit: Int): List<Msg> =
        read(ctx, "${Mms.THREAD_ID}=? AND ${Mms.READ}=0 AND ${Mms.MESSAGE_BOX}=${Mms.MESSAGE_BOX_INBOX} AND ${Mms.MESSAGE_TYPE}=${MmsPdu.RETRIEVE_CONF}",
            arrayOf(threadId.toString()), HashMap(), limit, evict = false).orEmpty()

    private class Row(
        val id: Long, val thread: Long, val date: Long, val box: Int, val read: Boolean, val type: Int,
        val subject: String?, val size: Long, val expiry: Long, val state: Int, val sub: Int,
    )

    private fun read(ctx: Context, sel: String, args: Array<String>?, cache: MutableMap<Long, Addrs>, limit: Int, evict: Boolean): List<Msg>? {
        val cr = ctx.contentResolver
        val rows = ArrayList<Row>()
        cr.query(
            Mms.CONTENT_URI,
            arrayOf(Mms._ID, Mms.THREAD_ID, Mms.DATE, Mms.MESSAGE_BOX, Mms.READ, Mms.MESSAGE_TYPE, Mms.SUBJECT, Mms.SUBJECT_CHARSET,
                Mms.MESSAGE_SIZE, Mms.EXPIRY, Mms.STATUS, Mms.SUBSCRIPTION_ID),
            sel, args, "${Mms.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && rows.size < limit) rows += Row(
                id = c.getLong(0), thread = c.getLong(1), date = c.getLong(2) * 1000, box = c.getInt(3), read = c.getInt(4) != 0,
                type = c.getInt(5), subject = subject(c.getString(6), if (c.isNull(7)) 0 else c.getInt(7)),
                size = c.getLong(8), expiry = c.getLong(9) * 1000, state = c.getInt(10), sub = if (c.isNull(11)) -1 else c.getInt(11),
            )
        } ?: return null
        if (evict) cache.keys.retainAll(rows.mapTo(HashSet()) { it.id })
        if (rows.isEmpty()) return emptyList()

        // Части одним запросом: текст (text/plain) и вложения; SMIL и прочая разметка не показываются.
        val texts = HashMap<Long, StringBuilder>()
        val media = HashMap<Long, MutableList<MmsPart>>()
        val wanted = if (rows.size <= 50) rows.mapTo(HashSet()) { it.id } else null
        runCatching {
            val partSel = if (wanted != null) "${Mms.Part.MSG_ID} IN (${wanted.joinToString(",")})" else null
            cr.query(PART_URI, arrayOf(Mms.Part._ID, Mms.Part.MSG_ID, Mms.Part.CONTENT_TYPE, Mms.Part.TEXT, Mms.Part.NAME, Mms.Part.CONTENT_LOCATION),
                partSel, null, "${Mms.Part.MSG_ID}, ${Mms.Part.SEQ}, ${Mms.Part._ID}")?.use { c ->
                while (c.moveToNext()) {
                    val mid = c.getLong(1)
                    if (wanted != null && mid !in wanted) continue
                    val type = (c.getString(2) ?: "").lowercase()
                    when {
                        type == "text/plain" -> {
                            val t = c.getString(3) ?: continue
                            val sb = texts.getOrPut(mid) { StringBuilder() }
                            if (sb.length < MmsPdu.MAX_TEXT_CHARS) { if (sb.isNotEmpty()) sb.append('\n'); sb.append(t.take(MmsPdu.MAX_TEXT_CHARS - sb.length)) }
                        }
                        type == "application/smil" || type.startsWith("text/") && type != "text/x-vcard" && type != "text/x-vcalendar" -> Unit
                        else -> media.getOrPut(mid) { ArrayList() } += MmsPart(c.getLong(0), type, c.getString(4) ?: c.getString(5))
                    }
                }
            }
        }

        val started = MmsDownloader.startedTimes(ctx)
        val own = HashMap<Int, Set<String>>()
        return rows.map { r ->
            val a = cache.getOrPut(r.id) { addrs(cr, r.id) }
            val incoming = r.box == Mms.MESSAGE_BOX_INBOX
            val address = (if (incoming) a.from else a.to.firstOrNull()) ?: if (incoming) UNKNOWN else ""
            val members = if (incoming) groupOf(address, a.to, own.getOrPut(r.sub) { ownNumbers(ctx, r.sub) }) else a.to.takeIf { it.size > 1 }
            val text = texts[r.id]?.toString()?.trim().orEmpty()
            Msg(
                id = -r.id, threadId = r.thread, address = address,
                body = listOfNotNull(r.subject, text.ifEmpty { null }).joinToString("\n"),
                date = r.date, type = r.box, read = r.read, subId = r.sub,
                mms = MmsInfo(r.id, media[r.id].orEmpty(), members, r.type == MmsPdu.NOTIFICATION_IND, r.state, r.size, r.expiry, started[r.id] ?: 0L),
            )
        }
    }

    /**
     * Участники группы для входящего MMS: отправитель и получатели (To/Cc), кроме себя. null — это обычный диалог.
     * Свой номер SIM часто неизвестен: тогда единственный получатель — это мы, а при нескольких получателях
     * свой номер может остаться в списке.
     */
    fun groupOf(from: String, recipients: List<String>, mine: Set<String>): List<String>? {
        val fromKey = Senders.prefKey(from)
        val uniq = recipients.distinctBy { Senders.prefKey(it) }.filter { Senders.prefKey(it) != fromKey }
        val others = if (mine.isEmpty()) { if (uniq.size <= 1) emptyList() else uniq } else uniq.filter { Senders.prefKey(it) !in mine }
        return if (others.isEmpty()) null else listOf(from) + others
    }

    private fun addrs(cr: ContentResolver, id: Long): Addrs {
        var from: String? = null
        val to = ArrayList<String>()
        runCatching {
            cr.query(Mms.CONTENT_URI.buildUpon().appendPath(id.toString()).appendPath("addr").build(),
                arrayOf(Mms.Addr.ADDRESS, Mms.Addr.TYPE), null, null, Mms.Addr._ID)?.use { c ->
                while (c.moveToNext()) {
                    val raw = c.getString(0) ?: continue
                    // Служебные адреса системного провайдера и неправдоподобные адреса не показываем.
                    if (raw == "insert-address-token") continue
                    val addr = MmsPdu.plausibleSender(raw.substringBefore("/TYPE=")) ?: continue
                    when (c.getInt(1)) {
                        ADDR_FROM -> if (from == null) from = addr
                        ADDR_TO, ADDR_CC -> if (to.size < MmsPdu.MAX_ADDRESSES) to += addr
                    }
                }
            }
        }
        return Addrs(from, to)
    }

    /**
     * Тема MMS. Системный провайдер (PduPersister) хранит байты темы строкой ISO-8859-1 и кодировку отдельно (sub_cs);
     * так же пишет и это приложение. Строка, которую так не раскодировать, показывается как есть.
     */
    fun subject(raw: String?, charset: Int): String? {
        if (raw.isNullOrBlank()) return null
        val s = if (charset != 0 && charset != 4 && raw.all { it.code <= 0xff }) {
            MmsPdu.decode(raw.toByteArray(Charsets.ISO_8859_1), charset).takeIf { '\uFFFD' !in it || '\uFFFD' in raw } ?: raw
        } else raw
        return s.filter { !Character.isISOControl(it) || it == '\n' }.trim().take(500).ifEmpty { null }
    }

    /** Тема для записи в провайдер тем же способом: UTF-8 байты строкой ISO-8859-1, кодировка 106. */
    fun subjectForStore(s: String): String = String(s.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)

    /**
     * Свой номер на этой SIM (ключ Senders.prefKey), если оператор его записал. Чтение номера SIM разрешено
     * приложению с READ_SMS; у многих SIM номер не записан — тогда пусто.
     */
    @SuppressLint("HardwareIds", "MissingPermission")
    @Suppress("DEPRECATION")
    fun ownNumbers(ctx: Context, subId: Int): Set<String> {
        if (ctx.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return emptySet()
        return runCatching {
            val base = ctx.getSystemService(TelephonyManager::class.java) ?: return emptySet()
            val tm = if (subId >= 0) base.createForSubscriptionId(subId) else base
            setOfNotNull(tm.line1Number?.takeIf { it.isNotBlank() }?.let(Senders::prefKey)?.takeIf { it.isNotEmpty() })
        }.getOrDefault(emptySet())
    }
}
