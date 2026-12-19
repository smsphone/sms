package app.phoneapps.sms.pc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Проверки команд с ПК: какие адреса требуют подтверждения, пределы длины, предел SMS в час. Номера вымышлены. */
class RemoteGuardTest {
    private val now = 1_800_000_000_000L
    private val official = """{"banks":[{"bank":"Банк 1","short":["0001"],"phones":["8 800 000-00-01"],"callsFrom":["+7 495 000-00-02"]},{"bank":"Банк 2"}]}"""
    private val phones = RemoteGuard.bankPhones(official)

    private fun reason(address: String, bank: Boolean = false, emergency: Boolean = false, sent: List<Long> = emptyList()) =
        RemoteGuard.sendReason(address, bank, emergency, phones, sent, now)

    @Test fun plainNumbers() {
        assertTrue(RemoteGuard.plainNumber("+70000000101"))
        assertTrue(RemoteGuard.plainNumber("8 (000) 000-01-01"))
        assertTrue(RemoteGuard.plainNumber("0000101"))
        assertFalse(RemoteGuard.plainNumber("900"))
        assertFalse(RemoteGuard.plainNumber("000101"))
        assertFalse(RemoteGuard.plainNumber("SENDER"))
        assertFalse(RemoteGuard.plainNumber("+7000000010X"))
        assertFalse(RemoteGuard.plainNumber("*100#"))
        assertFalse(RemoteGuard.plainNumber("+7000000010100000"))
        assertFalse(RemoteGuard.plainNumber("7.000.000.01.01"))
    }

    @Test fun riskyAddresses() {
        assertNull(reason("+70000000101"))
        assertNotNull(reason("900"))
        assertNotNull(reason("SENDER"))
        assertNotNull(reason("+70000000101", bank = true))
        assertNotNull(reason("112", emergency = true))
        assertNotNull(reason("+70000000101", emergency = true))
        // Официальные номера банка из справочника — в любой записи.
        assertNotNull(reason("88000000001"))
        assertNotNull(reason("+7 800 000 00 01"))
        assertNotNull(reason("74950000002"))
        assertNull(reason("+78000000003"))
    }

    @Test fun bankPhonesFromOfficialJson() {
        assertEquals(setOf("8000000001", "4950000002"), phones)
        assertTrue(RemoteGuard.bankPhones("""{"banks":[]}""").isEmpty())
    }

    @Test fun limits() {
        assertNull(RemoteGuard.checkSend("+70000000101", "Привет"))
        assertNotNull(RemoteGuard.checkSend("", "Привет"))
        assertNotNull(RemoteGuard.checkSend("+70000000101", "   "))
        assertNull(RemoteGuard.checkSend("1".repeat(40), "a"))
        assertNotNull(RemoteGuard.checkSend("1".repeat(41), "a"))
        assertNull(RemoteGuard.checkSend("+70000000101", "a".repeat(2000)))
        assertNotNull(RemoteGuard.checkSend("+70000000101", "a".repeat(2001)))
    }

    @Test fun hourlyLimit() {
        val minute = 60_000L
        val nineteen = List(19) { now - it * minute }
        assertFalse(RemoteGuard.overLimit(nineteen, now))
        assertNull(reason("+70000000101", sent = nineteen))
        val twenty = nineteen + (now - 30 * minute)
        assertTrue(RemoteGuard.overLimit(twenty, now))
        assertNotNull(reason("+70000000101", sent = twenty))
        // Старше часа не считаются, «из будущего» тоже.
        val old = nineteen + (now - RemoteGuard.HOUR) + (now - 2 * RemoteGuard.HOUR) + (now + minute)
        assertFalse(RemoteGuard.overLimit(old, now))
        assertEquals(19, RemoteGuard.recent(old, now).size)
        // Через час окно освобождается.
        assertFalse(RemoteGuard.overLimit(twenty, now + RemoteGuard.HOUR))
    }

    @Test fun staleCommands() {
        assertFalse(RemoteGuard.stale(0, now))
        assertFalse(RemoteGuard.stale(now - RemoteGuard.MAX_AGE, now))
        assertTrue(RemoteGuard.stale(now - RemoteGuard.MAX_AGE - 1, now))
        assertFalse(RemoteGuard.stale(now + 60_000, now))
    }

    @Test fun previewAndCounts() {
        assertEquals("Привет мир", RemoteGuard.preview("  Привет\n  мир "))
        val long = RemoteGuard.preview("а".repeat(200))
        assertEquals(80, long.length)
        assertTrue(long.endsWith("…"))
        assertEquals("1 сообщение", RemoteGuard.messages(1))
        assertEquals("3 сообщения", RemoteGuard.messages(3))
        assertEquals("5 сообщений", RemoteGuard.messages(5))
        assertEquals("11 сообщений", RemoteGuard.messages(11))
        assertEquals("21 сообщение", RemoteGuard.messages(21))
        assertEquals("112 сообщений", RemoteGuard.messages(112))
    }
}
