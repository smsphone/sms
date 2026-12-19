package app.phoneapps.sms.receive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random

/** Заголовки и сообщения MMS собраны вручную по OMA MMS Encapsulation и WSP; номера и адреса вымышлены. */
class MmsPduTest {
    private fun bytes(vararg parts: Any): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) when (p) {
            is Int -> out.write(p)
            is String -> { out.write(p.toByteArray()); out.write(0) }
            is ByteArray -> out.write(p)
        }
        return out.toByteArray()
    }
    private val addr = "+70000000101/TYPE=PLMN"

    private fun uintvar(v: Int): ByteArray {
        val out = ArrayList<Int>()
        var x = v
        out += x and 0x7f
        x = x ushr 7
        while (x > 0) { out.add(0, (x and 0x7f) or 0x80); x = x ushr 7 }
        return ByteArray(out.size) { out[it].toByte() }
    }

    /** Value-length: короткая (до 30) или 31 + uintvar. */
    private fun vlen(n: Int): ByteArray = if (n < 31) byteArrayOf(n.toByte()) else byteArrayOf(31) + uintvar(n)

    /** Encoded-string-value с кодировкой (MIBenum одним байтом, если < 128). */
    private fun encoded(s: String, mib: Int, cs: java.nio.charset.Charset): ByteArray {
        val text = s.toByteArray(cs) + 0
        val charset = if (mib < 0x80) byteArrayOf((mib or 0x80).toByte()) else byteArrayOf(2, (mib shr 8).toByte(), mib.toByte())
        val body = charset + text
        return vlen(body.size) + body
    }

    private fun from(a: String): ByteArray { val t = a.toByteArray() + 0; return vlen(t.size + 1) + byteArrayOf(0x80.toByte()) + t }

    /** Часть multipart: Content-Type (общая форма с charset, если задан), заголовки, данные. */
    private fun part(type: Int?, typeText: String?, charset: Int?, headers: ByteArray, data: ByteArray): ByteArray {
        val ct = when {
            charset != null -> {
                val media = if (type != null) byteArrayOf((type or 0x80).toByte()) else typeText!!.toByteArray() + 0
                val body = media + byteArrayOf(0x81.toByte()) + (if (charset < 0x80) byteArrayOf((charset or 0x80).toByte()) else byteArrayOf(2, (charset shr 8).toByte(), charset.toByte()))
                vlen(body.size) + body
            }
            type != null -> byteArrayOf((type or 0x80).toByte())
            else -> typeText!!.toByteArray() + 0
        }
        val h = ct + headers
        return uintvar(h.size) + uintvar(data.size) + h + data
    }

    private fun retrieveConf(parts: List<ByteArray>, extra: ByteArray = byteArrayOf(), count: Int = parts.size): ByteArray {
        val head = bytes(0x8C, 0x84, 0x98, "TX1", 0x8D, 0x92, 0x85, 4, 0x65, 0x00, 0x00, 0x00, 0x89, from(addr),
            0x97, "+70000000202/TYPE=PLMN", 0x96, encoded("Привет", 106, Charsets.UTF_8), extra,
            0x84, 0xB3 /* application/vnd.wap.multipart.related */)
        return head + uintvar(count) + parts.fold(byteArrayOf()) { a, b -> a + b }
    }

    @Test fun notificationWithSender() {
        val pdu = bytes(0x8C, 0x82, 0x98, "T1", 0x8D, 0x92, 0x89, addr.length + 2, 0x80, addr, 0x8A, 0x80)
        val h = MmsPdu.parse(pdu)!!
        assertEquals(MmsPdu.NOTIFICATION_IND, h.type)
        assertEquals("+70000000101", h.from)
    }

    @Test fun senderWithCharset() {
        val pdu = bytes(0x8C, 0x82, 0x98, "T2", 0x8D, 0x92, 0x89, addr.length + 4, 0x80, addr.length + 2, 0xEA, addr)
        assertEquals("+70000000101", MmsPdu.parse(pdu)!!.from)
    }

    @Test fun deliveryAndReadReportsAreNotNotifications() {
        assertEquals(MmsPdu.DELIVERY_IND, MmsPdu.parse(bytes(0x8C, 0x86, 0x8D, 0x92))!!.type)
        assertEquals(MmsPdu.READ_ORIG_IND, MmsPdu.parse(bytes(0x8C, 0x88, 0x8D, 0x92))!!.type)
        assertNull(MmsPdu.parseNotification(bytes(0x8C, 0x86, 0x8D, 0x92)))
    }

    /** Отправитель с невидимыми символами или слишком длинный — не показывается (уведомление без отправителя). */
    @Test fun implausibleSenderIsDropped() {
        assertEquals("+70000000101", MmsPdu.plausibleSender(" +70000000101 "))
        assertEquals("SENDER", MmsPdu.plausibleSender("SENDER"))
        assertNull(MmsPdu.plausibleSender(""))
        assertNull(MmsPdu.plausibleSender("A".repeat(41)))
        assertNull(MmsPdu.plausibleSender("SEN\u202EDER"))
        assertNull(MmsPdu.plausibleSender("SEN\u200BDER"))
        assertNull(MmsPdu.plausibleSender("SEN\nDER"))
        val bad = "SEN\u202EDER/TYPE=PLMN"
        val pdu = bytes(0x8C, 0x82, 0x98, "T4", 0x8D, 0x92, 0x89, bad.toByteArray().size + 2, 0x80, bad)
        assertNull(MmsPdu.parse(pdu)!!.from)
    }

    @Test fun garbageIsNotParsed() {
        assertNull(MmsPdu.parse(byteArrayOf()))
        assertNull(MmsPdu.parse(byteArrayOf(0x01, 0x82.toByte())))
        assertNull(MmsPdu.parse(bytes(0x8C, 0x82, 0x98, "T3"))!!.from)
    }

    @Test fun fullNotification() {
        val pdu = bytes(0x8C, 0x82, 0x98, "T5", 0x8D, 0x92, 0x89, from(addr), 0x96, encoded("Фото с дачи", 106, Charsets.UTF_8),
            0x8A, 0x80, 0x8E, 3, 0x01, 0xE2, 0x40 /* 123456 */, 0x88, 6, 0x80, 4, 0x70, 0x00, 0x00, 0x00,
            0x83, "http://mmsc.example.invalid/mms?id=ab12")
        val n = MmsPdu.parseNotification(pdu)!!
        assertEquals("T5", n.transactionId)
        assertEquals("+70000000101", n.from)
        assertEquals("Фото с дачи", n.subject)
        assertEquals("personal", n.messageClass)
        assertEquals(123456L, n.size)
        assertEquals(0x70000000L, n.expiry)
        assertEquals("http://mmsc.example.invalid/mms?id=ab12", n.contentLocation)
        assertEquals(0x12, n.version)
    }

    @Test fun relativeExpiryAndUnknownFieldsAreSkipped() {
        // Неизвестные поля: короткое целое, текст, значение с длиной — пропускаются по общему правилу WSP.
        val pdu = bytes(0x8C, 0x82, 0x98, "T6", 0xA5, 0x81, 0xB0, "x-text", 0xB1, 3, 1, 2, 3,
            0x88, 3, 0x81, 1, 60, 0x83, "https://mmsc.example.invalid/x")
        val n = MmsPdu.parseNotification(pdu)!!
        assertEquals("https://mmsc.example.invalid/x", n.contentLocation)
        val now = System.currentTimeMillis() / 1000
        assertTrue(n.expiry in now + 50..now + 70)
    }

    @Test fun onlyHttpLocationsAreTrusted() {
        assertEquals("http://10.0.0.1:8002/abc", MmsPdu.safeLocation("http://10.0.0.1:8002/abc"))
        assertEquals("https://mmsc.example.invalid/a?b=c", MmsPdu.safeLocation("https://mmsc.example.invalid/a?b=c"))
        assertNull(MmsPdu.safeLocation(null))
        assertNull(MmsPdu.safeLocation("file:///data/data/app/secret"))
        assertNull(MmsPdu.safeLocation("content://sms/inbox"))
        assertNull(MmsPdu.safeLocation("javascript:alert(1)"))
        assertNull(MmsPdu.safeLocation("http:///nohost"))
        assertNull(MmsPdu.safeLocation("http://user:pass@host.invalid/"))
        assertNull(MmsPdu.safeLocation("http://host.invalid/a b"))
        assertNull(MmsPdu.safeLocation("http://host.invalid/\u0000"))
        assertNull(MmsPdu.safeLocation("http://host.invalid/" + "a".repeat(3000)))
    }

    @Test fun retrieveConfWithTextImageAndSmil() {
        val smil = "<smil><body><par><img src=\"a.jpg\"/><text src=\"t.txt\"/></par></body></smil>".toByteArray()
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        val pdu = retrieveConf(listOf(
            part(null, "application/smil", null, bytes(0xC0, "<smil>"), smil),
            part(0x1E, null, null, bytes(0xC0, "\"<img1>\"", 0x8E, "a.jpg"), jpeg),
            part(0x03, null, 106, bytes(0x8E, "t.txt"), "Привет, это MMS".toByteArray()),
            part(0x03, null, 2251, byteArrayOf(), "Кодировка 1251".toByteArray(charset("windows-1251"))),
        ))
        val m = MmsPdu.parseMessage(pdu)!!
        assertEquals(MmsPdu.RETRIEVE_CONF, m.type)
        assertEquals("TX1", m.transactionId)
        assertEquals("+70000000101", m.from)
        assertEquals(listOf("+70000000202"), m.to)
        assertEquals("Привет", m.subject)
        assertEquals(0x65000000L, m.date)
        assertEquals("application/vnd.wap.multipart.related", m.contentType)
        assertEquals(4, m.parts.size)
        assertFalse(m.truncated)
        assertTrue(m.parts[0].isSmil)
        assertNull(m.parts[0].text())
        assertEquals("image/jpeg", m.parts[1].type)
        assertEquals("img1", m.parts[1].contentId)
        assertEquals("a.jpg", m.parts[1].contentLocation)
        assertArrayEquals(jpeg, m.parts[1].data)
        assertEquals("Привет, это MMS", m.parts[2].text())
        assertEquals("Кодировка 1251", m.parts[3].text())
    }

    @Test fun groupRecipientsAndLimits() {
        val many = (1..30).fold(byteArrayOf()) { a, i -> a + bytes(0x82, "+7000000%04d/TYPE=PLMN".format(i)) }
        val pdu = retrieveConf(listOf(part(0x03, null, 106, byteArrayOf(), "hi".toByteArray())), extra = many)
        val m = MmsPdu.parseMessage(pdu)!!
        assertEquals(1, m.to.size)
        assertEquals(MmsPdu.MAX_ADDRESSES, m.cc.size)
        assertEquals("hi", m.parts.single().text())
    }

    @Test fun tooManyPartsAreCut() {
        val one = part(0x03, null, 106, byteArrayOf(), "x".toByteArray())
        val m = MmsPdu.parseMessage(retrieveConf(List(MmsPdu.MAX_PARTS + 5) { one }))!!
        assertEquals(MmsPdu.MAX_PARTS, m.parts.size)
        assertTrue(m.truncated)
    }

    @Test fun lyingLengthsDoNotAllocate() {
        // Число частей и длина данных «2 ГБ», а самих данных нет: не исключение и не огромный массив.
        val huge = retrieveConf(emptyList(), count = Int.MAX_VALUE)
        assertNull(MmsPdu.parseMessage(huge))
        val lie = retrieveConf(emptyList(), count = 1) + uintvar(1) + uintvar(Int.MAX_VALUE) + byteArrayOf(0x83.toByte()) + byteArrayOf(1, 2, 3)
        assertNull(MmsPdu.parseMessage(lie))
        // Uintvar длиннее 5 байт.
        val longVar = retrieveConf(emptyList(), count = 1) + ByteArray(8) { 0xFF.toByte() }
        assertNull(MmsPdu.parseMessage(longVar))
        // Вторая часть оборвана: первая остаётся, сообщение помечено обрезанным.
        val good = part(0x03, null, 106, byteArrayOf(), "ok".toByteArray())
        val cut = retrieveConf(listOf(good), count = 2) + uintvar(1) + uintvar(100) + byteArrayOf(0x83.toByte(), 1, 2)
        val m = MmsPdu.parseMessage(cut)!!
        assertEquals("ok", m.parts.single().text())
        assertTrue(m.truncated)
    }

    @Test fun brokenHeadersAreRejected() {
        assertNull(MmsPdu.parseMessage(bytes(0x8C, 0x84, 0x98, "T")))                       // нет Content-Type
        assertNull(MmsPdu.parseMessage(bytes(0x8C, 0x84, 0x89, 30, 0x80, "+7")))             // From длиннее PDU
        assertNull(MmsPdu.parseMessage(bytes(0x8C, 0x84, 0x85, 9, 1, 2, 3, 4, 5, 6, 7, 8, 9, 0x84, 0xA3, 0))) // Long-integer > 8 байт
        assertNull(MmsPdu.parseMessage(bytes(0x8C, 0x82, 0x84, 0xA3, 0)))                    // не m-retrieve-conf
        assertNull(MmsPdu.parseMessage(ByteArray(MmsPdu.MAX_PDU + 1).also { it[0] = 0x8C.toByte(); it[1] = 0x84.toByte() }))
        // Неразобранный текст без нуля в конце
        assertNull(MmsPdu.parseMessage(bytes(0x8C, 0x84, 0x96) + "abc".toByteArray()))
    }

    @Test fun retrieveErrorStatusIsKept() {
        val m = MmsPdu.parseMessage(retrieveConf(listOf(part(0x03, null, 106, byteArrayOf(), "x".toByteArray())), extra = bytes(0x99, 0xE0)))!!
        assertEquals(0xE0, m.retrieveStatus)
    }

    @Test fun unsafePartNamesAndTypesAreCleaned() {
        val pdu = retrieveConf(listOf(
            part(null, "image/../../evil", null, bytes(0x8E, "../../shared_prefs/x.xml"), byteArrayOf(1)),
            part(null, "IMAGE/PNG", null, bytes(0xC0, "<a\u202Eb>"), byteArrayOf(2)),
        ))
        val m = MmsPdu.parseMessage(pdu)!!
        assertEquals("application/octet-stream", m.parts[0].type)
        assertFalse(m.parts[0].contentLocation!!.contains('/'))
        assertEquals("image/png", m.parts[1].type)
        assertEquals("ab", m.parts[1].contentId)
    }

    @Test fun singlePartBody() {
        val pdu = bytes(0x8C, 0x84, 0x98, "T7", 0x89, from(addr), 0x84, 0x83) + "просто текст".toByteArray()
        val m = MmsPdu.parseMessage(pdu)!!
        assertEquals("text/plain", m.parts.single().type)
        assertEquals("просто текст", m.parts.single().text())
    }

    /** Случайные и испорченные байты: разбор не бросает исключений и не зависает. */
    @Test fun fuzzNeverThrows() {
        val rnd = Random(42)
        val base = retrieveConf(listOf(
            part(0x1E, null, null, bytes(0x8E, "a.jpg"), ByteArray(64) { it.toByte() }),
            part(0x03, null, 106, byteArrayOf(), "текст".toByteArray()),
        ))
        repeat(3000) { i ->
            val b = if (i % 3 == 0) ByteArray(rnd.nextInt(200)).also(rnd::nextBytes).also { if (it.size > 1) { it[0] = 0x8C.toByte(); it[1] = 0x84.toByte() } }
            else base.copyOf().also { repeat(1 + rnd.nextInt(6)) { _ -> it[rnd.nextInt(it.size)] = rnd.nextInt(256).toByte() } }
                .let { if (i % 3 == 1) it.copyOf(rnd.nextInt(it.size)) else it }
            MmsPdu.parseMessage(b)
            MmsPdu.parseNotification(b)
            MmsPdu.parse(b)
        }
        assertNotNull(MmsPdu.parseMessage(base))
    }
}
