package app.phoneapps.sms.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Чёрный список: что можно добавить, совпадение с адресом SMS, запрет уведомлений. */
class BlacklistTest {
    private fun sender(blocked: Boolean) = SenderInfo("SHOP", Senders.Kind.ALPHA, null, null, null, null, false, blocked)
    private fun verdict(hidden: Boolean) = Verdict(MsgClass.PERSONAL, hidden, emptyList(), null, emptyList())

    @Test fun keyMatchesSmsAddress() {
        for (t in listOf("+7 900 000-00-01", "8 (900) 000-00-01", "89000000001")) assertEquals(t, Senders.prefKey("+79000000001"), Blacklist.key(t))
        assertEquals(Senders.prefKey("SHOP-24"), Blacklist.key(" shop 24 "))
        assertEquals("900", Blacklist.key("900"))
    }

    @Test fun rejectsWhatCannotBeBlocked() {
        for (t in listOf("", "   ", "+", "!", "a", "1234567890123456", "RSCHS", "МЧС")) assertNull(t, Blacklist.key(t))
    }

    @Test fun keyIsStable() {
        // Экран убирает из списка по ключу: повторный prefKey не должен его менять.
        for (t in listOf("+79000000001", "900", "SHOP-24", "Магазин")) { val k = Senders.prefKey(t); assertEquals(k, Senders.prefKey(k)) }
        assertEquals("+79000000001", Blacklist.address("9000000001"))
        assertEquals("shop24", Blacklist.address("shop24"))
    }

    @Test fun neverNotifiesAboutBlocked() {
        assertFalse(Blacklist.notifies(verdict(true), sender(true), notifySpam = true))
        assertTrue(Blacklist.notifies(verdict(true), sender(false), notifySpam = true))
        assertFalse(Blacklist.notifies(verdict(true), sender(false), notifySpam = false))
        // Оповещение РСЧС или сообщение, которое человек сам вернул в чат, не скрыто — уведомляем.
        assertTrue(Blacklist.notifies(verdict(false), sender(true), notifySpam = false))
    }
}
