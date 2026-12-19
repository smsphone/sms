package app.phoneapps.sms.receive

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.Telephony
import android.provider.Telephony.Mms
import app.phoneapps.sms.data.MmsReader
import app.phoneapps.sms.smart.Senders

/**
 * Запись MMS в системный провайдер так же, как это делает системное приложение (PduPersister):
 * строка в content://mms (pdu), адреса в content://mms/ID/addr, части в content://mms/ID/part (текст — в столбце text,
 * файлы — через openOutputStream части, провайдер сам хранит их у себя). Так MMS видны другим приложениям
 * и остаются после смены SMS-приложения.
 */
internal object MmsStore {
    /** Состояние загрузки в столбце st (значения как у системного приложения «Сообщения»). */
    const val ST_UNSTARTED = 0x80
    const val ST_DOWNLOADING = 0x81
    const val ST_TRANSIENT_FAILURE = 0x82
    const val ST_PERMANENT_FAILURE = 0x87

    private const val UTF8 = 106

    /** Извещение, ждущее загрузки. */
    class Pending(val id: Long, val thread: Long, val location: String?, val transactionId: String?, val subId: Int, val from: String?, val state: Int)

    fun uri(id: Long): Uri = ContentUris.withAppendedId(Mms.CONTENT_URI, id)
    private fun sub(id: Long, path: String): Uri = Mms.CONTENT_URI.buildUpon().appendPath(id.toString()).appendPath(path).build()

    /**
     * Такое MMS уже есть (оператор повторил извещение): id извещения, ждущего загрузки, или -2, если сообщение
     * уже загружено; -1 — нового нет.
     */
    fun existing(ctx: Context, transactionId: String?, location: String): Long {
        val (sel, args) = if (!transactionId.isNullOrEmpty())
            "(${Mms.TRANSACTION_ID}=? OR ${Mms.CONTENT_LOCATION}=?)" to arrayOf(transactionId, location)
        else "${Mms.CONTENT_LOCATION}=?" to arrayOf(location)
        ctx.contentResolver.query(Mms.CONTENT_URI, arrayOf(Mms._ID, Mms.MESSAGE_TYPE),
            "$sel AND ${Mms.MESSAGE_BOX}=${Mms.MESSAGE_BOX_INBOX} AND ${Mms.MESSAGE_TYPE} IN (${MmsPdu.NOTIFICATION_IND},${MmsPdu.RETRIEVE_CONF})",
            args, null)?.use { c ->
            var pending = -1L
            while (c.moveToNext()) {
                if (c.getInt(1) == MmsPdu.RETRIEVE_CONF) return -2L
                pending = c.getLong(0)
            }
            return pending
        }
        return -1L
    }

    /** Записать извещение во «Входящие» (m-notification-ind со ссылкой content-location). Возвращает id и диалог. */
    fun insertNotification(ctx: Context, n: MmsPdu.Notification, location: String, from: String, subId: Int): Pair<Long, Long>? {
        val cr = ctx.contentResolver
        val thread = Telephony.Threads.getOrCreateThreadId(ctx, from)
        val v = ContentValues().apply {
            put(Mms.THREAD_ID, thread)
            put(Mms.DATE, System.currentTimeMillis() / 1000)
            put(Mms.MESSAGE_BOX, Mms.MESSAGE_BOX_INBOX)
            put(Mms.READ, 0); put(Mms.SEEN, 0)
            put(Mms.MESSAGE_TYPE, MmsPdu.NOTIFICATION_IND)
            put(Mms.MMS_VERSION, if (n.version > 0) n.version else 0x12)
            put(Mms.CONTENT_LOCATION, location)
            n.transactionId?.let { put(Mms.TRANSACTION_ID, it) }
            put(Mms.MESSAGE_SIZE, n.size.coerceIn(0, Int.MAX_VALUE.toLong()))
            if (n.expiry > 0) put(Mms.EXPIRY, n.expiry)
            n.subject?.let { put(Mms.SUBJECT, MmsReader.subjectForStore(it)); put(Mms.SUBJECT_CHARSET, UTF8) }
            n.messageClass?.let { put(Mms.MESSAGE_CLASS, it) }
            put(Mms.STATUS, ST_UNSTARTED)
            if (subId >= 0) put(Mms.SUBSCRIPTION_ID, subId)
        }
        val uri = cr.insert(Mms.Inbox.CONTENT_URI, v) ?: return null
        val id = ContentUris.parseId(uri)
        if (cr.insert(sub(id, "addr"), addr(from, MmsReader.ADDR_FROM)) == null) { cr.delete(uri, null, null); return null }
        return id to thread
    }

    private fun addr(a: String, type: Int) = ContentValues().apply {
        put(Mms.Addr.ADDRESS, a); put(Mms.Addr.TYPE, type); put(Mms.Addr.CHARSET, UTF8)
    }

    /** Извещение с этим id, если оно ещё ждёт загрузки. */
    fun pending(ctx: Context, id: Long): Pending? {
        val cr = ctx.contentResolver
        return cr.query(uri(id), arrayOf(Mms.THREAD_ID, Mms.CONTENT_LOCATION, Mms.TRANSACTION_ID, Mms.SUBSCRIPTION_ID, Mms.MESSAGE_TYPE, Mms.STATUS),
            null, null, null)?.use { c ->
            if (!c.moveToFirst() || c.getInt(4) != MmsPdu.NOTIFICATION_IND) return null
            val from = cr.query(sub(id, "addr"), arrayOf(Mms.Addr.ADDRESS), "${Mms.Addr.TYPE}=${MmsReader.ADDR_FROM}", null, null)
                ?.use { a -> if (a.moveToFirst()) a.getString(0) else null }
            Pending(id, c.getLong(0), c.getString(1), c.getString(2), if (c.isNull(3)) -1 else c.getInt(3), from, c.getInt(5))
        }
    }

    fun setState(ctx: Context, id: Long, state: Int) {
        runCatching { ctx.contentResolver.update(uri(id), ContentValues().apply { put(Mms.STATUS, state) }, null, null) }
    }

    /**
     * Сохранить загруженное сообщение во «Входящие» и убрать извещение. Возвращает id нового MMS и его диалог.
     * Любая ошибка записи — новая строка удаляется целиком, извещение остаётся (можно загрузить ещё раз).
     */
    fun saveRetrieved(ctx: Context, p: Pending, m: MmsPdu.Message, size: Long): Pair<Long, Long>? {
        val cr = ctx.contentResolver
        val from = m.from ?: p.from?.let(MmsPdu::plausibleSender) ?: MmsReader.UNKNOWN
        val recipients = (m.to + m.cc)
        val members = MmsReader.groupOf(from, recipients, MmsReader.ownNumbers(ctx, p.subId))
        // Диалог: обычный — с отправителем; групповой — со всеми участниками, как у системного приложения.
        val thread = if (members == null) Telephony.Threads.getOrCreateThreadId(ctx, from)
            else Telephony.Threads.getOrCreateThreadId(ctx, members.distinctBy { Senders.prefKey(it) }.toSet())
        val textOnly = m.parts.all { it.isText || it.isSmil }
        val v = ContentValues().apply {
            put(Mms.THREAD_ID, thread)
            put(Mms.DATE, System.currentTimeMillis() / 1000)
            if (m.date > 0) put(Mms.DATE_SENT, m.date)
            put(Mms.MESSAGE_BOX, Mms.MESSAGE_BOX_INBOX)
            put(Mms.READ, 0); put(Mms.SEEN, 0)
            put(Mms.MESSAGE_TYPE, MmsPdu.RETRIEVE_CONF)
            put(Mms.MMS_VERSION, if (m.version > 0) m.version else 0x12)
            put(Mms.CONTENT_TYPE, m.contentType)
            (p.transactionId ?: m.transactionId)?.let { put(Mms.TRANSACTION_ID, it) }
            m.messageId?.let { put(Mms.MESSAGE_ID, it) }
            m.messageClass?.let { put(Mms.MESSAGE_CLASS, it) }
            if (m.priority > 0) put(Mms.PRIORITY, m.priority)
            put(Mms.RETRIEVE_STATUS, m.retrieveStatus)
            put(Mms.MESSAGE_SIZE, size.coerceIn(0, Int.MAX_VALUE.toLong()))
            m.subject?.let { put(Mms.SUBJECT, MmsReader.subjectForStore(it)); put(Mms.SUBJECT_CHARSET, UTF8) }
            put(Mms.TEXT_ONLY, if (textOnly) 1 else 0)
            if (p.subId >= 0) put(Mms.SUBSCRIPTION_ID, p.subId)
        }
        val uri = cr.insert(Mms.Inbox.CONTENT_URI, v) ?: return null
        val id = ContentUris.parseId(uri)
        try {
            val addrUri = sub(id, "addr")
            fun putAddr(a: String, type: Int) { cr.insert(addrUri, addr(a, type)) ?: error("addr") }
            putAddr(from, MmsReader.ADDR_FROM)
            m.to.forEach { putAddr(it, MmsReader.ADDR_TO) }
            m.cc.forEach { putAddr(it, MmsReader.ADDR_CC) }
            val partUri = sub(id, "part")
            m.parts.forEachIndexed { i, part ->
                val pv = ContentValues().apply {
                    put(Mms.Part.CONTENT_TYPE, part.type)
                    put(Mms.Part.SEQ, if (part.isSmil) -1 else i)
                    part.name?.let { put(Mms.Part.NAME, it); put(Mms.Part.FILENAME, it) }
                    part.contentId?.let { put(Mms.Part.CONTENT_ID, "<$it>") }
                    part.contentLocation?.let { put(Mms.Part.CONTENT_LOCATION, it) }
                    if (part.isText || part.isSmil) {
                        // Текст хранится раскодированным в столбце text, поэтому кодировка — UTF-8.
                        put(Mms.Part.CHARSET, UTF8)
                        put(Mms.Part.TEXT, if (part.isSmil) MmsPdu.decode(part.data, part.charset) else part.text())
                    } else if (part.charset > 0) put(Mms.Part.CHARSET, part.charset)
                }
                val pu = cr.insert(partUri, pv) ?: error("part")
                if (!part.isText && !part.isSmil) {
                    (cr.openOutputStream(pu) ?: error("data")).use { it.write(part.data) }
                }
            }
        } catch (e: Exception) {
            runCatching { cr.delete(uri, null, null) }
            return null
        }
        runCatching { cr.delete(uri(p.id), null, null) }
        return id to thread
    }
}
