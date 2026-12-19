package app.phoneapps.sms.smart

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ответ «Телефона» о скрытом контакте: только тогда номер считается контактом. */
class HiddenContactNoteTest {
    @Test fun hiddenContactNote() {
        assertTrue(NumberNote("Скрытый", NumberInfo.SOURCE_HIDDEN, NumberInfo.LEVEL_CONTACT, null).isHiddenContact)
        assertFalse(NumberNote("Организация", "Telegram", null, null).isHiddenContact)
        assertFalse(NumberNote(null, NumberInfo.SOURCE_HIDDEN, NumberInfo.LEVEL_CONTACT, null).isHiddenContact)
    }

    @Test fun hiddenContactSenderIsNotSpamNumber() {
        val s = SenderInfo("+70000000021", Senders.Kind.PHONE, "Скрытый", null, null, null, false, false, hiddenContact = true)
        assertTrue(s.display == "Скрытый")
        assertFalse(s.isSpamNumber)
    }
}
