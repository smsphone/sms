package app.phoneapps.sms.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Оповещения РСЧС и МЧС: не прячутся, тревога отличается от отбоя, подделка со ссылкой тревогой не считается. */
class AlertsTest {
    private fun alpha(a: String) = SenderInfo(a, Senders.kind(a), null, null, null, null, false, false)
    private fun rschs(text: String) = Classifier.classify(text, alpha("RSCHS"))
    private val attack = "ОПАСНОСТЬ АТАКИ БПЛА 15:07. Оставайтесь дома, не подходите к окнам или пройдите в укрытие!"

    @Test fun attackIsUrgentAndVisible() {
        val v = rschs(attack)
        assertEquals(MsgClass.ALERT, v.cls); assertFalse(v.hidden); assertTrue(v.urgent); assertTrue(v.risks.isEmpty())
        for (s in listOf("RSChS", "МЧС", "MCHS")) assertTrue(s, Classifier.classify(attack, alpha(s)).urgent)
    }

    @Test fun otherThreats() {
        for (t in listOf("Ракетная опасность. Срочно пройдите в укрытие", "Угроза атаки беспилотников в области", "Воздушная тревога!", "Объявлена эвакуация, следуйте указаниям"))
            assertTrue(t, rschs(t).urgent)
        assertTrue("«срочно» — не мошенники", rschs("Ракетная опасность. Срочно пройдите в укрытие").risks.isEmpty())
    }

    @Test fun allClearAndWeatherAreVisibleButNotUrgent() {
        for (t in listOf("Отбой опасности атаки БПЛА 16:20", "Опасность атаки БПЛА миновала", "22 декабря ожидается сильный снег и ветер до 20 м/с! Будьте осторожны")) {
            val v = rschs(t)
            assertEquals(t, MsgClass.ALERT, v.cls); assertFalse(t, v.hidden); assertFalse(t, v.urgent)
        }
    }

    @Test fun spoofedNameWithLinkIsNotAlarm() {
        val v = rschs("$attack Карта укрытий: http://ukrytie.example/map")
        assertFalse(v.hidden); assertFalse(v.urgent)
        assertTrue(rschs("$attack Подробнее: mchs.gov.ru").urgent)
        assertFalse(rschs("Опасность атаки БПЛА. Позвоните по номеру +7 000 000-00-01").urgent)
        assertFalse(Alerts.isOfficial("RSCHS-BONUS")); assertFalse(Alerts.isOfficial("+70000000001"))
    }

    @Test fun threatFromOtherSenderIsNotAd() {
        val v = Classifier.classify(attack, alpha("OBLAST"))
        assertEquals(MsgClass.SERVICE, v.cls); assertFalse(v.hidden); assertFalse(v.urgent)
        assertTrue(Classifier.classify("Скидка 50% на дроны! Успейте купить", alpha("SHOP")).hidden)
    }

    @Test fun networkDelay() {
        val at = 1_797_940_000_000L
        assertNull(Alerts.delay(at, at + 90_000)); assertNull(Alerts.delay(0, at)); assertNull(Alerts.delay(at + 600_000, at))
        assertEquals("28 мин", Alerts.delay(at, at + 28 * 60_000L))
        assertEquals("1 ч 5 мин", Alerts.delay(at, at + 65 * 60_000L))
    }
}
