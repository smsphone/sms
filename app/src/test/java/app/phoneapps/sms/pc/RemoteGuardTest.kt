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

    private fun reason(address: String, bank: Boolean = false, emergency: Boolean = false, sent: List<Long> = emptyList(), parts: Int = 1) =
        RemoteGuard.sendReason(address, bank, emergency, phones, sent, now, parts)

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

    @Test fun remoteAddresses() {
        // Цифры Unicode (арабские, полноширинные, математические вне BMP) — в ASCII.
        val digits = "70000000101"
        assertEquals("+$digits", RemoteGuard.ascii("+" + digits.map { '\u0660' + (it - '0') }.joinToString("")))
        assertEquals("+$digits", RemoteGuard.ascii("+" + digits.map { '\uFF10' + (it - '0') }.joinToString("")))
        assertEquals(digits, RemoteGuard.ascii(digits.map { String(Character.toChars(0x1D7CE + (it - '0'))) }.joinToString("")))
        assertEquals("SENDER", RemoteGuard.ascii("SENDER"))
        // С ПК — только номер телефона.
        assertTrue(RemoteGuard.phoneAddress("+7 (000) 000-01-01"))
        assertTrue(RemoteGuard.phoneAddress("900"))
        assertFalse(RemoteGuard.phoneAddress("90"))
        assertFalse(RemoteGuard.phoneAddress("SENDER"))
        assertFalse(RemoteGuard.phoneAddress("*100#"))
        assertFalse(RemoteGuard.phoneAddress("+7\u0660\u0660\u0660"))
        assertFalse(RemoteGuard.phoneAddress("1".repeat(22)))
        // Российские номера — без подтверждения, остальные — с ним.
        assertTrue(RemoteGuard.russian("+70000000101"))
        assertTrue(RemoteGuard.russian("80000000101"))
        assertTrue(RemoteGuard.russian("70000000101"))
        assertFalse(RemoteGuard.russian("+80000000101"))
        assertFalse(RemoteGuard.russian("+380000000101"))
        assertFalse(RemoteGuard.russian("0000101"))
        assertNotNull(reason("+380000000101"))
        assertNotNull(reason("0000101"))
    }

    @Test fun partLimits() {
        val minute = 60_000L
        assertNull(reason("+70000000101", parts = 3))
        assertNotNull(reason("+70000000101", parts = 4))
        // За час: 18 частей уже ушло — ещё 2 можно, 3 — нет.
        val hour = List(18) { now - it * minute }
        assertNull(reason("+70000000101", sent = hour, parts = 2))
        assertNotNull(reason("+70000000101", sent = hour, parts = 3))
        // За сутки: 58 частей раньше чем час назад — ещё 2 можно, 3 — нет; старше суток не считаются.
        val day = List(58) { now - RemoteGuard.HOUR - it * 10 * minute }
        assertNull(reason("+70000000101", sent = day, parts = 2))
        assertNotNull(reason("+70000000101", sent = day, parts = 3))
        assertNull(reason("+70000000101", sent = day.map { it - RemoteGuard.DAY }, parts = 3))
        // Удаление с ПК.
        assertNotNull(RemoteGuard.deleteReason(wholeThread = true, count = 0, fresh = false))
        assertNotNull(RemoteGuard.deleteReason(false, 21, false))
        assertNotNull(RemoteGuard.deleteReason(false, 1, true))
        assertNull(RemoteGuard.deleteReason(false, 20, false))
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
