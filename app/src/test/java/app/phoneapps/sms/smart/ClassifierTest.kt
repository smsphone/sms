package app.phoneapps.sms.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Сценарии приёмки классификатора. Тексты, отправители и номера вымышлены. */
class ClassifierTest {
    private fun bank(addr: String = "SBERBANK", name: String = "СберБанк") = SenderInfo(
        addr, Senders.kind(addr), null, BankMatch(listOf(name)), Official(name, listOf("900"), emptyList(), emptyList(), ""), null, false, false,
    )
    private val stranger = SenderInfo("+79991234567", Senders.Kind.PHONE, null, null, null, null, false, false)
    private val contact = stranger.copy(contactName = "Контакт")
    private val fake = SenderInfo("9OO", Senders.Kind.ALPHA, null, null, null, "СберБанк", false, false)
    // Вымышленная служба доставки карт и вымышленные номера.
    private val courier = SenderInfo("CARDCOURIER", Senders.Kind.ALPHA, null, null, null, null, false, false,
        org = Org("Служба доставки карт", "", Org.CARD_DELIVERY, null, listOf("+78000000001")))

    @Test fun cardCourierIsNotBankImpostor() {
        val v = Classifier.classify("На встречу с представителем банка назначен курьер +79990000001. Подготовьте паспорт. Поддержка: 88000000001", courier)
        assertTrue(v.risks.none { it.level == RiskLevel.DANGER })
    }

    @Test fun cardCourierCallbackIsWarnOnly() {
        val v = Classifier.classify("Здравствуйте. Это банк. Не удалось до вас дозвониться. Перезвоните, пожалуйста, по телефону +7-999-000-00-01", courier)
        assertTrue(v.risks.isNotEmpty()); assertTrue(v.risks.all { it.level == RiskLevel.WARN })
    }

    @Test fun sameTextFromStrangerAlphaIsDanger() {
        val other = courier.copy(org = null)
        val v = Classifier.classify("Здравствуйте. Это банк. Перезвоните, пожалуйста, по телефону +7-999-000-00-01", other)
        assertTrue(v.risks.any { it.level == RiskLevel.DANGER })
    }

    @Test fun otpPasses() {
        val v = Classifier.classify("Код для входа 123456. Никому его не сообщайте", bank())
        assertEquals(MsgClass.OTP, v.cls); assertFalse(v.hidden); assertEquals("123456", v.code)
    }

    @Test fun codeBeforeWord() {
        val v = Classifier.classify("482913 — ваш код подтверждения", bank())
        assertEquals(MsgClass.OTP, v.cls); assertEquals("482913", v.code)
    }

    @Test fun operationPasses() {
        val v = Classifier.classify("Покупка по карте *1234 на 450 р. Доступно 2000 р.", bank())
        assertEquals(MsgClass.OPERATION, v.cls); assertFalse(v.hidden); assertNull(v.code)
    }

    @Test fun securityPasses() {
        val v = Classifier.classify("Изменён пароль для входа. Если это были не вы, свяжитесь с банком", bank())
        assertEquals(MsgClass.SECURITY, v.cls); assertFalse(v.hidden)
    }

    @Test fun adWithPromoCodeIsHidden() {
        val v = Classifier.classify("Для вас кредит до 500000 рублей. Оформите сегодня по промокоду 123456", bank())
        assertEquals(MsgClass.AD, v.cls); assertTrue(v.hidden); assertNull(v.code)
    }

    @Test fun sberAdFrom900IsHidden() {
        val v = Classifier.classify("Кешбэк до 30% у партнёров! Подробнее в СберБанк Онлайн. Реклама", bank("900"))
        assertTrue(v.hidden)
    }

    @Test fun operationWithAdTailPasses() {
        val v = Classifier.classify("Зачисление 15000 р. Баланс 20000 р. Оформите кредитную карту с кешбэком", bank())
        assertEquals(MsgClass.OPERATION, v.cls); assertFalse(v.hidden)
    }

    @Test fun personalFromContactNotHidden() {
        val v = Classifier.classify("Там скидки в магазине, акция до конца недели, зайдём?", contact)
        assertFalse(v.hidden)
    }

    @Test fun discountCodeIsNotOtp() {
        val v = Classifier.classify("Ваш код скидки 4455 на следующую покупку. Акция до 31.12", bank("SHOP", "Магазин"))
        assertNull(v.code)
    }

    @Test fun neverTellCodeIsNotARequest() {
        val v = Classifier.classify("Код 1234. Никому не сообщайте код", bank())
        assertFalse(v.danger)
    }

    @Test fun askingForCodeIsDanger() {
        val v = Classifier.classify("Сотрудник банка позвонит вам, назовите ему код из SMS", stranger)
        assertTrue(v.danger)
    }

    @Test fun fakeBankWithCallbackIsDanger() {
        val v = Classifier.classify("Ваша карта заблокирована. Позвоните по номеру 8 800 123-45-67", stranger)
        assertTrue(v.danger)
    }

    @Test fun lookalikeSenderIsDanger() {
        val v = Classifier.classify("Подтвердите операцию", fake)
        assertTrue(v.danger)
    }

    @Test fun skeletonCatchesLetterO() {
        assertEquals(Senders.skeleton("900"), Senders.skeleton("9OO"))
        assertEquals(Senders.skeleton("SBERBANK"), Senders.skeleton("SВERBANK")) // русская В
    }

    // --- Общие правила, тексты вымышлены ---
    private val shop = SenderInfo("SHOP", Senders.Kind.ALPHA, null, null, null, null, false, false)

    @Test fun codeAtStartWithDash() {
        val v = Classifier.classify("7310 — введите, чтобы подтвердить вход. Никому не говорите", shop)
        assertEquals(MsgClass.OTP, v.cls); assertEquals("7310", v.code)
    }

    @Test fun dashedVoucherIsNotOtp() {
        assertNull(Classifier.classify("Активируйте код 2468-1357-90 до 01.01", shop).code)
    }

    @Test fun discountByCodeIsAd() {
        val v = Classifier.classify("−300 ₽ на первый заказ по коду ЗИМА до 31.01", shop)
        assertEquals(MsgClass.AD, v.cls); assertNull(v.code)
    }

    @Test fun giftBalanceIsAd() {
        assertEquals(MsgClass.AD, Classifier.classify("У вас есть 500 ₽ на покупки в магазине!", shop).cls)
    }

    @Test fun exclamationDoesNotHideOperation() {
        assertEquals(MsgClass.OPERATION, Classifier.classify("Перевод 1000 р. выполнен!", bank()).cls)
    }

    @Test fun loginNoticeIsSecurity() {
        val v = Classifier.classify("Вход в личный кабинет в 10:00. Если не вы, позвоните в банк", bank())
        assertEquals(MsgClass.SECURITY, v.cls); assertFalse(v.hidden)
    }

    @Test fun installmentOfferIsAd() {
        assertTrue(Classifier.classify("Покупки в рассрочку без % — оформите прямо сейчас", bank()).hidden)
    }
}
