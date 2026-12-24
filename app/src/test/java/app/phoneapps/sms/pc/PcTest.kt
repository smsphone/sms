package app.phoneapps.sms.pc

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.interfaces.ECPublicKey

class PcTest {
    @Test fun addresses() {
        assertEquals("http://192.168.0.10:8790", PcAddress.normalize("192.168.0.10:8790"))
        assertEquals("http://10.1.2.3", PcAddress.normalize(" http://10.1.2.3/ "))
        assertEquals("https://server.example.ts.net:8450", PcAddress.normalize("https://Server.example.ts.net:8450"))
        assertEquals("http://box.home.arpa", PcAddress.normalize("box.home.arpa"))
        assertEquals("http://100.100.1.1:1", PcAddress.normalize("100.100.1.1:1"))
        assertEquals("http://172.20.0.1", PcAddress.normalize("172.20.0.1"))
        for (bad in listOf("", "8.8.8.8", "example.com", "172.32.0.1", "100.128.0.1", "192.168.0.1:0", "192.168.0.1:99999",
                "http://192.168.0.1/path", "user@192.168.0.1", "evil.com#.local", "ts.net", "192.168.0", "сервер.local",
                // S7: ведущие нули (010 = 8 в восьмеричной записи у некоторых разборщиков), лишние цифры, похожее на IPv4 имя
                "010.0.0.1", "192.168.00.1", "10.0.0.01", "0010.1.1.1", "10.1.1.1.1", "192.168.0.256"))
            assertNull(bad, PcAddress.normalize(bad))
        assertEquals("http://10.0.0.1", PcAddress.normalize("10.0.0.1"))
        assertEquals("http://10.0.0.0", PcAddress.normalize("10.0.0.0"))
    }

    /** S7: перед соединением все адреса имени — из домашней сети или VPN. */
    @Test fun resolvedAddresses() {
        fun ip(vararg b: Int) = java.net.InetAddress.getByAddress(ByteArray(b.size) { b[it].toByte() })
        fun v6(first: Int, last: Int = 1) = java.net.InetAddress.getByAddress(ByteArray(16).also { it[0] = first.toByte(); it[15] = last.toByte() })
        val lan = { _: String -> arrayOf(ip(192, 168, 0, 10)) }
        PcAddress.checkResolved("http://box.local:8790", lan)
        PcAddress.checkResolved("https://server.example.ts.net", { arrayOf(ip(100, 101, 102, 103), v6(0xfd)) })
        PcAddress.checkResolved("http://box.lan", { arrayOf(ip(127, 0, 0, 1), v6(0)) })
        for (bad in listOf(arrayOf(ip(8, 8, 8, 8)), arrayOf(ip(192, 168, 0, 10), ip(93, 184, 216, 34)), arrayOf(v6(0x20)), arrayOf(ip(169, 254, 1, 1)), emptyArray()))
            assertThrows(IllegalStateException::class.java) { PcAddress.checkResolved("http://box.local", { bad }) }
        assertThrows(IllegalStateException::class.java) { PcAddress.checkResolved("http://example.com", lan) }
    }

    /** После обновления приложения переписка выгружается заново: новый фильтр мог иначе оценить старые SMS. */
    @Test fun mirrorViewDependsOnVersion() {
        val p = PcPrefs()
        assertEquals(PcMirror.view(p, 30), PcMirror.view(p, 30))
        assertNotEquals(PcMirror.view(p, 30), PcMirror.view(p, 31))
        assertNotEquals(PcMirror.view(p, 30), PcMirror.view(p.copy(spam = !p.spam), 30))
    }

    /** «Не спам», «В спам», доверие и чёрный список меняют запись индекса: старое SMS выгрузится с новой оценкой. */
    @Test fun marksChangeIndex() {
        fun pref(trusted: Boolean, allSpam: Boolean) = app.phoneapps.sms.data.SenderPref(trusted, allSpam)
        assertEquals("", PcMirror.mark(null, null))
        assertEquals("", PcMirror.mark(null, pref(false, false)))
        val all = listOf(PcMirror.mark(null, null), PcMirror.mark(true, null), PcMirror.mark(false, null),
            PcMirror.mark(null, pref(true, false)), PcMirror.mark(null, pref(false, true)), PcMirror.mark(false, pref(false, true)))
        assertEquals(all.size, all.toSet().size)
    }

    /** «Не спам» снимает метку спама и на компьютере, хотя фильтр считает SMS рекламой. */
    @Test fun notSpamMarkWinsOnComputer() {
        val s = app.phoneapps.sms.smart.SenderInfo("Shop", app.phoneapps.sms.smart.Senders.Kind.ALPHA, null, null, null, null, false, false)
        val ad = app.phoneapps.sms.smart.Verdict(app.phoneapps.sms.smart.MsgClass.AD, true, emptyList(), null, emptyList())
        assertEquals("spam", PcEvents.tag(ad, s))
        assertEquals("spam", PcEvents.tag(ad.copy(hidden = false), s))
        assertNull(PcEvents.tag(ad.copy(hidden = false, userSet = true), s))
        assertEquals("spam", PcEvents.tag(ad.copy(hidden = true, userSet = true), s))
    }

    /** Свой сертификат домашнего сервера телефон не принимает: подсказываем адрес без https. */
    @Test fun certificateErrorSuggestsPlainAddress() {
        assertTrue(PcLink.netError(javax.net.ssl.SSLHandshakeException("x")).contains("без https"))
    }

    /** S4: «Позвонить с ПК» — только обычный номер, без USSD и MMI. */
    @Test fun dialable() {
        assertEquals("+70000000101", Dialer.dialable("+7 (000) 000-01-01"))
        assertEquals("112", Dialer.dialable("112"))
        for (bad in listOf("*#06#", "**21*+70000000101#", "*100#", "12", "+1234567890123456", "+7000000010a", "", null, "#31#70000000101", "+7 000;000"))
            assertNull(bad, Dialer.dialable(bad))
    }

    /** S8: подпись обновления сравнивается по SHA-256 сертификатов; нет сведений — отказ. */
    @Test fun signers() {
        val a = setOf("0be3"); val b = setOf("ffff")
        assertTrue(app.phoneapps.sms.update.Updater.sameSigners(a, setOf("0be3")))
        assertFalse(app.phoneapps.sms.update.Updater.sameSigners(a, b))
        assertFalse(app.phoneapps.sms.update.Updater.sameSigners(null, a))
        assertFalse(app.phoneapps.sms.update.Updater.sameSigners(a, null))
        assertFalse(app.phoneapps.sms.update.Updater.sameSigners(emptySet(), emptySet()))
        assertFalse(app.phoneapps.sms.update.Updater.sameSigners(a, a + b))
    }

    @Test fun agreeAndSeal() {
        val a = PcCrypto.newKeyPair(); val b = PcCrypto.newKeyPair()
        val pa = PcCrypto.encodePub(a.public as ECPublicKey); val pb = PcCrypto.encodePub(b.public as ECPublicKey)
        assertEquals(65, pa.size)
        assertEquals(a.public, PcCrypto.decodePub(pa))
        val (k1, s1) = PcCrypto.derive(PcCrypto.ecdh(a.private, PcCrypto.decodePub(pb)), pa, pb)
        val (k2, s2) = PcCrypto.derive(PcCrypto.ecdh(b.private, PcCrypto.decodePub(pa)), pa, pb)
        assertArrayEquals(k1, k2); assertEquals(s1, s2); assertEquals(6, s1.length)
        val sealed = PcCrypto.seal(k1, "phonepc1 /x", "привет".toByteArray())
        assertEquals("привет", PcCrypto.open(k2, "phonepc1 /x", sealed.n, sealed.c).decodeToString())
        assertThrows(Exception::class.java) { PcCrypto.open(k2, "phonepc1 /y", sealed.n, sealed.c) }
        assertEquals("012 345", PcCrypto.sasPretty("012345"))
    }

    /** Ключ связи хранится зашифрованным (на телефоне — ключом из Android Keystore; здесь — обычным ключом AES). */
    @Test fun wrapKey() {
        val wrapKey = javax.crypto.spec.SecretKeySpec(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }, "AES")
        val k = ByteArray(32) { it.toByte() }
        val a = PcCrypto.wrap(wrapKey, k); val b = PcCrypto.wrap(wrapKey, k)
        assertNotEquals("каждый раз новый IV", a, b)
        assertFalse("открытого ключа в записи нет", a.contains(PcCrypto.b64(k)))
        assertArrayEquals(k, PcCrypto.unwrap(wrapKey, a))
        val other = javax.crypto.spec.SecretKeySpec(ByteArray(32), "AES")
        assertThrows(Exception::class.java) { PcCrypto.unwrap(other, a) }
        val (iv, ct) = a.split('.')
        val bad = ct.toCharArray().also { it[0] = if (it[0] == 'A') 'B' else 'A' }.concatToString()
        assertThrows(Exception::class.java) { PcCrypto.unwrap(wrapKey, "$iv.$bad") }
        assertThrows(Exception::class.java) { PcCrypto.unwrap(wrapKey, "мусор") }
    }

    /** Совместимость с сервером pc-bridge: вектор, посчитанный его кодом (Node.js crypto). */
    @Test fun serverVector() {
        // Сервер лежит в этом же проекте: sms/pc-bridge (тесты Gradle запускаются из sms/app).
        val f = File("../pc-bridge/test/vector.json")
        assertTrue("нет ../pc-bridge/test/vector.json", f.exists())
        val v = JSONObject(f.readText())
        fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun hx(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        val phonePub = PcCrypto.unb64(v.getString("phonePub")); val serverPub = PcCrypto.unb64(v.getString("serverPub"))
        val z = PcCrypto.ecdh(PcCrypto.privateFromScalar(hex(v.getString("phonePriv"))), PcCrypto.decodePub(serverPub))
        assertEquals(v.getString("z"), hx(z))
        val z2 = PcCrypto.ecdh(PcCrypto.privateFromScalar(hex(v.getString("serverPriv"))), PcCrypto.decodePub(phonePub))
        assertEquals(v.getString("z"), hx(z2))
        val (k, sas) = PcCrypto.derive(z, phonePub, serverPub)
        assertEquals(v.getString("k"), hx(k))
        assertEquals(v.get("sas").toString(), sas)
        val sealed = PcCrypto.seal(k, v.getString("aad"), v.getString("plaintext").toByteArray(), hex(v.getString("nonce")))
        assertEquals(v.getString("ciphertextB64url"), sealed.c)
        assertEquals(v.getString("plaintext"), PcCrypto.open(k, v.getString("aad"), sealed.n, sealed.c).decodeToString())
        // Обязательство: SHA-256 открытого ключа телефона.
        assertEquals(v.getString("commit"), PcCrypto.b64(java.security.MessageDigest.getInstance("SHA-256").digest(phonePub)))
        // Подтверждение подключения с телефона и ответ сервера, привязанный к nonce запроса.
        val pc = v.getJSONObject("pairConfirm")
        val req = PcCrypto.seal(k, pc.getString("aad"), pc.getString("plaintext").toByteArray(), hex(pc.getString("nonce")))
        assertEquals(pc.getJSONObject("envelope").getString("c"), req.c)
        assertEquals("phonepc1 resp /api/v1/pair/confirm " + req.n, pc.getJSONObject("response").getString("aad"))
        val pr = pc.getJSONObject("response")
        assertEquals(pr.getString("plaintext"), PcCrypto.open(k, "phonepc1 resp /api/v1/pair/confirm " + req.n, pr.getString("n"), pr.getString("c")).decodeToString())
        val r = v.getJSONObject("response")
        assertEquals(r.getString("plaintext"), PcCrypto.open(k, "phonepc1 resp " + v.getString("path") + " " + sealed.n, r.getString("n"), r.getString("c")).decodeToString())
        // Подпись заголовка X-Phonepc-Auth (сервер проверяет её до чтения большого тела).
        val h = v.getJSONObject("header")
        assertEquals(h.getString("value"), PcCrypto.headerAuth(k, h.getString("method"), h.getString("path"), h.getString("ts").toLong(), h.getInt("length")))
        // Без nonce запроса старый ответ не открывается.
        assertThrows(Exception::class.java) { PcCrypto.open(k, "phonepc1 resp " + v.getString("path"), r.getString("n"), r.getString("c")) }
    }
}
