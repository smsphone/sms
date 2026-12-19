package app.phoneapps.sms.receive

import java.net.URI
import java.nio.charset.Charset

/**
 * Свой разбор MMS-PDU (OMA MMS Encapsulation, кодирование WSP) без скрытых API Android: извещение m-notification-ind
 * и само сообщение m-retrieve-conf. Проверяется юнит-тестом (MmsPduTest).
 *
 * Байты приходят от оператора, а значит от кого угодно: каждое чтение проверяет границы, длины полей, число адресов
 * и частей ограничены, размер файла ограничен до чтения. Битый PDU даёт null (или поля, разобранные до места поломки),
 * а не исключение и не огромное выделение памяти.
 */
object MmsPdu {
    const val SEND_REQ = 0x80
    const val NOTIFICATION_IND = 0x82
    const val RETRIEVE_CONF = 0x84
    const val DELIVERY_IND = 0x86
    const val READ_ORIG_IND = 0x88

    /** Предел файла загруженного MMS. У операторов обычно 300 КБ – 1 МБ; больше — не MMS, а мусор или атака. */
    const val MAX_PDU = 5 * 1024 * 1024
    /** Сколько частей берём из сообщения; остальные отбрасываются. */
    const val MAX_PARTS = 30
    /** Сколько получателей (To/Cc) берём. */
    const val MAX_ADDRESSES = 20
    /** Предел текстового поля заголовка (байт): длиннее — обрезается. */
    private const val MAX_FIELD = 1024
    /** Предел текста одной части (символов) для показа и классификатора. */
    const val MAX_TEXT_CHARS = 30_000

    /** X-Mms-Retrieve-Status: 0x80 — успех, 0xC0..0xDF — временная ошибка, 0xE0.. — постоянная. */
    const val RETRIEVE_OK = 0x80

    data class Head(val type: Int, val from: String?)

    /** Извещение о новом MMS: где его взять (content-location) и что о нём известно заранее. */
    data class Notification(
        val transactionId: String?,
        val contentLocation: String?,
        val from: String?,
        val subject: String?,
        /** Размер сообщения, байт (со слов отправителя; 0 — не указан). */
        val size: Long,
        /** Срок хранения на сервере оператора, секунды Unix (0 — не указан). */
        val expiry: Long,
        val messageClass: String?,
        val version: Int,
    )

    /** Часть сообщения. data — копия байтов части (общий объём ограничен MAX_PDU). */
    class Part(
        val type: String,
        /** MIBenum кодировки текста (106 — UTF-8); 0 — не указана. */
        val charset: Int,
        val name: String?,
        val contentId: String?,
        val contentLocation: String?,
        val data: ByteArray,
    ) {
        val isText get() = type.startsWith("text/") && type != "text/x-vcard" && type != "text/x-vcalendar"
        val isSmil get() = type == "application/smil"
        /** Текст части (обрезанный до MAX_TEXT_CHARS) или null, если это не текст. */
        fun text(): String? = if (!isText) null else decode(data, charset).take(MAX_TEXT_CHARS)
    }

    /** Полученное сообщение (m-retrieve-conf). */
    data class Message(
        val type: Int,
        val transactionId: String?,
        val messageId: String?,
        /** Дата отправки, секунды Unix (0 — не указана). */
        val date: Long,
        val from: String?,
        val to: List<String>,
        val cc: List<String>,
        val subject: String?,
        val messageClass: String?,
        val priority: Int,
        val retrieveStatus: Int,
        val version: Int,
        val contentType: String,
        val parts: List<Part>,
        /** Частей было больше MAX_PARTS: лишние отброшены. */
        val truncated: Boolean,
    )

    /** Тип PDU и отправитель — для извещений, отчётов о доставке и прочтении. */
    fun parse(pdu: ByteArray): Head? = headers(pdu)?.let { Head(it.type, it.from) }

    /** Извещение m-notification-ind или null (другой тип, битый заголовок). */
    fun parseNotification(pdu: ByteArray): Notification? {
        val h = headers(pdu) ?: return null
        if (h.type != NOTIFICATION_IND) return null
        return Notification(h.transactionId, h.contentLocation, h.from, h.subject, h.size, h.expiry, h.messageClass, h.version)
    }

    /**
     * Полученное сообщение m-retrieve-conf. null — не тот тип, слишком большой или битый PDU.
     * Заголовок должен быть разобран целиком до Content-Type; части — каждая в своих границах.
     */
    fun parseMessage(pdu: ByteArray): Message? {
        if (pdu.size > MAX_PDU) return null
        val h = headers(pdu) ?: return null
        if (h.type != RETRIEVE_CONF || h.broken || h.contentType == null) return null
        val ct = h.contentType!!
        val r = R(pdu, h.bodyStart, pdu.size)
        val parts = ArrayList<Part>()
        var truncated = false
        try {
            if (ct.mime.startsWith("application/vnd.wap.multipart.") || ct.mime.startsWith("multipart/")) {
                val n = r.uintvar()
                var i = 0
                while (i < n) {
                    if (parts.size >= MAX_PARTS) { truncated = true; break }
                    parts += r.part()
                    i++
                }
            } else if (r.p < r.end) {
                // Сообщение из одной части без multipart: всё тело — эта часть.
                parts += Part(safeType(ct.mime), ct.charset, ct.name, null, null, pdu.copyOfRange(r.p, r.end))
            }
        } catch (_: Bad) {
            // Части, разобранные до поломки, оставляем; если не разобрано ничего — сообщение битое.
            if (parts.isEmpty()) return null
            truncated = true
        }
        return Message(h.type, h.transactionId, h.messageId, h.date, h.from, h.to, h.cc, h.subject, h.messageClass,
            h.priority, h.retrieveStatus, h.version, ct.mime, parts, truncated)
    }

    /**
     * Адрес отправителя, который можно показать: 1–40 символов (адрес почты — до 64), без управляющих и невидимых
     * символов (смена направления текста, нулевая ширина), иначе null — сообщение без отправителя.
     */
    fun plausibleSender(raw: String): String? {
        val t = raw.trim()
        val max = if ('@' in t) 64 else 40
        if (t.isEmpty() || t.length > max) return null
        if (t.any { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() || it == '\uFFFD' }) return null
        return t
    }

    /**
     * Ссылка на сообщение у оператора, если ей можно доверить загрузку: только http/https, с хостом,
     * без пробелов и управляющих символов, не длиннее 2048. Иначе null.
     */
    fun safeLocation(raw: String?): String? {
        val t = raw?.trim() ?: return null
        if (t.isEmpty() || t.length > 2048 || t.any { it.code <= 0x20 || it.code >= 0x7f }) return null
        val u = runCatching { URI(t) }.getOrNull() ?: return null
        val scheme = u.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (u.host.isNullOrEmpty() || u.rawUserInfo != null) return null
        return t
    }

    /** Текст в кодировке MIBenum (как в MMS); неизвестная кодировка — UTF-8. */
    fun decode(bytes: ByteArray, mib: Int): String {
        val cs = charsetName(mib)?.let { n -> runCatching { Charset.forName(n) }.getOrNull() } ?: Charsets.UTF_8
        return String(bytes, cs).trimEnd('\u0000')
    }

    fun charsetName(mib: Int): String? = when (mib) {
        0, 106 -> "UTF-8"
        3 -> "US-ASCII"
        4 -> "ISO-8859-1"; 5 -> "ISO-8859-2"; 6 -> "ISO-8859-3"; 7 -> "ISO-8859-4"; 8 -> "ISO-8859-5"
        9 -> "ISO-8859-6"; 10 -> "ISO-8859-7"; 11 -> "ISO-8859-8"; 12 -> "ISO-8859-9"; 109 -> "ISO-8859-13"; 111 -> "ISO-8859-15"
        17 -> "Shift_JIS"; 18 -> "EUC-JP"; 38 -> "EUC-KR"; 39 -> "ISO-2022-JP"
        113 -> "GBK"; 114 -> "GB18030"; 2025 -> "GB2312"; 2026 -> "Big5"
        1000, 1013 -> "UTF-16BE"; 1014 -> "UTF-16LE"; 1015 -> "UTF-16"
        2084 -> "KOI8-R"; 2088 -> "KOI8-U"; 2086 -> "IBM866"
        2250 -> "windows-1250"; 2251 -> "windows-1251"; 2252 -> "windows-1252"
        else -> null
    }

    // ---------- Внутреннее ----------

    /** Ошибка разбора: без стека, ловится внутри. */
    private class Bad : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    private class ContentType(val mime: String, val charset: Int, val name: String?, val start: String?)

    private class Headers(val type: Int) {
        var from: String? = null
        var transactionId: String? = null
        var messageId: String? = null
        var contentLocation: String? = null
        var subject: String? = null
        var messageClass: String? = null
        var date = 0L
        var size = 0L
        var expiry = 0L
        var version = 0
        var priority = 0
        var retrieveStatus = RETRIEVE_OK
        val to = ArrayList<String>()
        val cc = ArrayList<String>()
        var contentType: ContentType? = null
        var bodyStart = 0
        /** Заголовок оборвался или испорчен: поля до этого места есть, остальных нет. */
        var broken = false
    }

    /** Заголовок MMS: первое поле — X-Mms-Message-Type (0x8C). Поля после поломки не читаются. */
    private fun headers(pdu: ByteArray): Headers? {
        if (pdu.size < 2 || (pdu[0].toInt() and 0xff) != 0x8C) return null
        val h = Headers(pdu[1].toInt() and 0xff)
        val r = R(pdu, 2, pdu.size)
        try {
            while (r.p < r.end) {
                val f = r.u8()
                if (f < 0x80) { r.p--; r.textBytes(); r.skipValue(); continue } // поле с текстовым именем — не наше
                when (f) {
                    0x98 -> h.transactionId = r.text()                                  // X-Mms-Transaction-Id
                    0x8B -> h.messageId = r.text()                                      // Message-ID
                    0x8D -> h.version = r.u8() and 0x7f                                 // X-Mms-MMS-Version
                    0x89 -> h.from = r.from()                                           // From
                    0x97 -> r.address()?.let { if (h.to.size < MAX_ADDRESSES) h.to += it }  // To
                    0x82 -> r.address()?.let { if (h.cc.size < MAX_ADDRESSES) h.cc += it }  // Cc
                    0x81 -> r.skipValue()                                               // Bcc
                    0x96 -> h.subject = clean(r.encodedString(), 500)                   // Subject
                    0x85 -> h.date = r.longInt()                                        // Date
                    0x8E -> h.size = r.integer()                                        // X-Mms-Message-Size
                    0x88 -> h.expiry = r.expiry()                                       // X-Mms-Expiry
                    0x83 -> h.contentLocation = r.text()                                // X-Mms-Content-Location
                    0x8A -> h.messageClass = r.messageClass()                           // X-Mms-Message-Class
                    0x8F -> h.priority = r.u8()                                         // X-Mms-Priority
                    0x99 -> h.retrieveStatus = r.u8()                                   // X-Mms-Retrieve-Status
                    0x84 -> { h.contentType = r.contentType(); h.bodyStart = r.p; return h } // Content-Type — всегда последнее поле
                    else -> r.skipValue()
                }
            }
        } catch (_: Bad) {
            h.broken = true
        }
        return h
    }

    private fun clean(s: String?, max: Int): String? =
        s?.filter { !Character.isISOControl(it) || it == '\n' }?.trim()?.take(max)?.takeIf { it.isNotEmpty() }

    /** Адрес из заголовка: без «/TYPE=PLMN», только правдоподобный. */
    private fun address(raw: String?): String? = raw?.substringBefore("/TYPE=")?.let(::plausibleSender)

    /** Тип содержимого части: только «тип/подтип» из безопасных символов. */
    private fun safeType(t: String): String {
        val s = t.trim().lowercase()
        return if (s.length <= 80 && TYPE_RX.matches(s)) s else "application/octet-stream"
    }
    private val TYPE_RX = Regex("[a-z0-9][a-z0-9.+_-]*/[a-z0-9][a-z0-9.+_-]*")

    /** Имя файла или идентификатор части: печатные символы без путей, до 100. */
    private fun safeName(s: String?): String? =
        s?.trim()?.trim('"', '<', '>')?.filter { !Character.isISOControl(it) && Character.getType(it) != Character.FORMAT.toInt() && it != '/' && it != '\\' }
            ?.take(100)?.takeIf { it.isNotEmpty() && it != "." && it != ".." }

    /** Известные типы содержимого WSP (кодируются одним байтом). */
    private fun wellKnownType(i: Int): String = when (i) {
        0x02 -> "text/html"; 0x03 -> "text/plain"; 0x06 -> "text/x-vcalendar"; 0x07 -> "text/x-vcard"
        0x1D -> "image/gif"; 0x1E -> "image/jpeg"; 0x1F -> "image/tiff"; 0x20 -> "image/png"; 0x21 -> "image/vnd.wap.wbmp"
        0x0C -> "multipart/mixed"; 0x0F -> "multipart/alternative"
        0x22 -> "application/vnd.wap.multipart.*"; 0x23 -> "application/vnd.wap.multipart.mixed"
        0x26 -> "application/vnd.wap.multipart.alternative"; 0x33 -> "application/vnd.wap.multipart.related"
        0x27 -> "application/xml"; 0x28 -> "text/xml"; 0x3E -> "application/vnd.wap.mms-message"
        else -> "application/octet-stream"
    }

    private class R(val b: ByteArray, var p: Int, val end: Int) {
        fun u8(): Int { if (p >= end) throw Bad(); return b[p++].toInt() and 0xff }
        fun peek(): Int { if (p >= end) throw Bad(); return b[p].toInt() and 0xff }
        fun skip(n: Int) { if (n < 0 || n > end - p) throw Bad(); p += n }
        /** Граница вложенного значения длиной n от текущего места. */
        fun limit(n: Int): Int { if (n < 0 || n > end - p) throw Bad(); return p + n }

        /** Uintvar: до 5 байт, не больше Int.MAX_VALUE. */
        fun uintvar(): Int {
            var v = 0L
            repeat(5) {
                val x = u8()
                v = (v shl 7) or (x and 0x7f).toLong()
                if (x and 0x80 == 0) { if (v > Int.MAX_VALUE) throw Bad(); return v.toInt() }
            }
            throw Bad()
        }

        /** Value-length: короткая длина 0..30 или 31 + uintvar. */
        fun valueLength(): Int {
            val x = u8()
            return when { x < 31 -> x; x == 31 -> uintvar(); else -> throw Bad() }
        }

        /** Long-integer: длина 1..8 и столько байт. */
        fun longInt(): Long {
            val n = u8()
            if (n < 1 || n > 8) throw Bad()
            var v = 0L
            repeat(n) { v = (v shl 8) or u8().toLong() }
            return v
        }

        /** Integer-value: Short-integer или Long-integer. */
        fun integer(): Long = if (peek() and 0x80 != 0) (u8() and 0x7f).toLong() else longInt()

        /** Text-string до нуля (кавычка 0x7F в начале снимается). Длиннее MAX_FIELD — обрезается, но читается до конца. */
        fun textBytes(): ByteArray {
            var s = p
            if (s < end && b[s].toInt() == 0x7f) s++
            var e = s
            while (e < end && b[e].toInt() != 0) e++
            if (e >= end) throw Bad()
            p = e + 1
            return b.copyOfRange(s, minOf(e, s + MAX_FIELD))
        }

        fun text(): String = String(textBytes(), Charsets.UTF_8)

        /** Encoded-string-value: Text-string или Value-length Char-set Text-string. */
        fun encodedString(): String {
            if (peek() >= 32) return text()
            val stop = limit(valueLength())
            val sub = R(b, p, stop)
            val cs = sub.integer().toInt()
            val s = decode(sub.textBytes(), cs)
            p = stop
            return s
        }

        /** Любое значение по общему правилу WSP: длина, текст или один байт. */
        fun skipValue() {
            val x = peek()
            when {
                x < 31 -> { p++; skip(x) }
                x == 31 -> { p++; skip(uintvar()) }
                x < 128 -> textBytes()
                else -> p++
            }
        }

        fun from(): String? {
            val stop = limit(valueLength())
            val sub = R(b, p, stop)
            val token = sub.u8()
            val s = if (token == 0x80) address(sub.encodedString()) else null // 0x81 — адрес подставит сервер, нам его нет
            p = stop
            return s
        }

        fun address(): String? = address(encodedString())

        fun expiry(): Long {
            val stop = limit(valueLength())
            val sub = R(b, p, stop)
            val token = sub.u8()
            val v = sub.integer()
            p = stop
            return when (token) {
                0x80 -> v
                0x81 -> System.currentTimeMillis() / 1000 + v.coerceAtMost(10L * 365 * 86400)
                else -> 0L
            }
        }

        fun messageClass(): String? = if (peek() >= 0x80) when (u8()) {
            0x80 -> "personal"; 0x81 -> "advertisement"; 0x82 -> "informational"; 0x83 -> "auto"; else -> null
        } else clean(text(), 40)

        /** Content-Type: известный тип одним байтом, текстом или общей формой с параметрами (charset, name, start). */
        fun contentType(): ContentType {
            val x = peek()
            if (x >= 0x80) { p++; return ContentType(wellKnownType(x and 0x7f), 0, null, null) }
            if (x >= 32) return ContentType(safeType(text()), 0, null, null)
            val stop = limit(valueLength())
            val sub = R(b, p, stop)
            val m = sub.peek()
            val mime = when {
                m >= 0x80 -> wellKnownType(sub.u8() and 0x7f)
                m < 31 -> wellKnownType(sub.longInt().toInt())
                else -> safeType(sub.text())
            }
            var charset = 0
            var name: String? = null
            var start: String? = null
            try {
                while (sub.p < sub.end) {
                    val t = sub.peek()
                    when {
                        t >= 0x80 -> {
                            sub.p++
                            when (t and 0x7f) {
                                0x01 -> charset = sub.integer().toInt().coerceIn(0, 0xffff)  // Charset
                                0x05, 0x06, 0x17, 0x18 -> name = safeName(sub.text())       // Name, Filename
                                0x0A, 0x19 -> start = sub.text()                            // Start
                                else -> sub.skipValue()
                            }
                        }
                        t >= 32 -> { sub.textBytes(); sub.skipValue() }  // параметр с текстовым именем
                        else -> { sub.longInt(); sub.skipValue() }       // номер параметра длинным числом
                    }
                }
            } catch (_: Bad) { /* параметры испорчены — тип уже известен */ }
            p = stop
            return ContentType(mime, charset, name, start)
        }

        /** Одна часть multipart: длины заголовков и данных, Content-Type, заголовки, данные. */
        fun part(): Part {
            val hl = uintvar()
            val dl = uintvar()
            val hstop = limit(hl)
            val hs = R(b, p, hstop)
            var ct = ContentType("application/octet-stream", 0, null, null)
            var cid: String? = null
            var cl: String? = null
            try {
                ct = hs.contentType()
                while (hs.p < hs.end) {
                    val f = hs.u8()
                    if (f < 0x80) { hs.p--; hs.textBytes(); hs.skipValue(); continue }
                    when (f and 0x7f) {
                        0x0E -> cl = safeName(hs.text())   // Content-Location
                        0x40 -> cid = safeName(hs.text())  // Content-ID
                        else -> hs.skipValue()
                    }
                }
            } catch (_: Bad) { /* заголовки части испорчены: берём то, что разобрали */ }
            p = hstop
            val dstop = limit(dl)
            val data = b.copyOfRange(p, dstop)
            p = dstop
            return Part(safeType(ct.mime), ct.charset, ct.name, cid, cl, data)
        }
    }
}
