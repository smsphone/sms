package app.phoneapps.sms.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Что классификатор не должен прятать и на чём не должен тормозить. Тексты и номера вымышлены,
 * отправитель-банк — условный («Банк»), без названий настоящих банков.
 */
class ClassifierSafetyTest {
    private val bank = SenderInfo(
        "BANK", Senders.Kind.ALPHA, null, BankMatch(listOf("Банк")), Official("Банк", listOf("0000"), emptyList(), emptyList(), ""), null, false, false,
    )
    private val stranger = SenderInfo("+70000000505", Senders.Kind.PHONE, null, null, null, null, false, false)
    private val contact = stranger.copy(contactName = "Контакт")
    private val shop = SenderInfo("SHOP", Senders.Kind.ALPHA, null, null, null, null, false, false)

    private fun shown(text: String, s: SenderInfo) = assertFalse(text, Classifier.classify(text, s).hidden)

    // --- Банк: безопасность и операции не прячутся ---

    @Test fun blockedCardFromBankIsShown() {
        val v = Classifier.classify("Ваша карта заблокирована. Узнайте подробнее в приложении", bank)
        assertEquals(MsgClass.SECURITY, v.cls); assertFalse(v.hidden)
    }

    @Test fun newDeviceLoginFromBankIsShown() {
        val v = Classifier.classify("Вход в приложение с нового устройства. Если это не вы, позвоните по номеру на карте. Подробнее в приложении!", bank)
        assertEquals(MsgClass.SECURITY, v.cls); assertFalse(v.hidden)
    }

    @Test fun suspiciousOperationFromBankIsShown() {
        shown("Ваша карта временно заблокирована из-за подозрительной операции. Подробнее в приложении", bank)
    }

    @Test fun operationWithAdMarkFromBankIsShown() {
        val v = Classifier.classify("Покупка 1 250 ₽. Баланс 10 000 ₽. Кредитная карта с лимитом до 500 000 ₽ — оформите! Реклама", bank)
        assertEquals(MsgClass.OPERATION, v.cls); assertFalse(v.hidden)
    }

    @Test fun operationWithCardMaskAndAdFromBankIsShown() {
        val v = Classifier.classify("Оплата 300 р. карта *0000. Скидки и кешбэк до 30% — подключите! Реклама", bank)
        assertEquals(MsgClass.OPERATION, v.cls); assertFalse(v.hidden)
    }

    @Test fun plainBankAdIsStillHidden() {
        assertTrue(Classifier.classify("Кешбэк до 30% у партнёров! Подробнее в приложении. Реклама", bank).hidden)
        // Похоже на «блокировку», но с пометкой «Реклама» — это реклама.
        assertTrue(Classifier.classify("Защитите карту от блокировки: подключите услугу со скидкой! Реклама", bank).hidden)
    }

    @Test fun lookalikeSenderGetsNoTrust() {
        val fake = SenderInfo("BANK0", Senders.Kind.ALPHA, null, null, null, "Банк", false, false)
        val v = Classifier.classify("Покупка 1 250 ₽. Баланс 10 000 ₽. Оформите кредит! Реклама", fake)
        assertTrue(v.hidden); assertTrue(v.danger)
    }

    // --- Живые номера и контакты: личные сообщения не прячутся ---

    @Test fun greetingFromUnknownPhoneIsShown() {
        val v = Classifier.classify("Поздравляем с днём рождения! Подарок ждёт тебя дома", stranger)
        assertEquals(MsgClass.PERSONAL, v.cls); assertFalse(v.hidden)
    }

    @Test fun chatAboutShopFromUnknownPhoneIsShown() {
        shown("Привет! Приходи сегодня, скидки в магазине до конца недели, подарок купила!", stranger)
    }

    @Test fun greetingFromContactIsShown() {
        shown("Привет! Поздравляем с днём рождения! Подарок ждёт, приходи в кино, смотрите фильм уже сейчас", contact)
    }

    @Test fun markedAdFromUnknownPhoneIsHidden() {
        assertTrue(Classifier.classify("Скидки до 50% только сегодня! Переходите в магазин. Реклама", stranger).hidden)
    }

    @Test fun heavyAdFromUnknownPhoneIsHidden() {
        assertTrue(Classifier.classify("Акция! Скидки и бонусы, кешбэк 10%, оформите карту уже сейчас, успейте!", stranger).hidden)
    }

    // --- Частая рассылка с живых номеров: займы, «одобренные кредиты», скидки ---

    @Test fun loanSpamWithShortLinkFromUnknownPhoneIsHidden() {
        val v = Classifier.classify("Займ до 30000 руб без отказа! Одобрение за 5 минут. Переходите: clck.ru/abc", stranger)
        assertEquals(MsgClass.AD, v.cls); assertTrue(v.hidden)
    }

    @Test fun approvedCreditWithShortLinkFromUnknownPhoneIsHidden() {
        val v = Classifier.classify("Вам одобрен кредит 150000 р. Получите по ссылке vk.cc/xyz", stranger)
        assertEquals(MsgClass.AD, v.cls); assertTrue(v.hidden)
    }

    @Test fun discountTodayFromUnknownPhoneIsHidden() {
        assertTrue(Classifier.classify("Скидка 50% на всё в магазине, только сегодня!", stranger).hidden)
    }

    @Test fun linkFromContactIsNotCountedAsAd() {
        shown("Привет! Вот ссылка на скидки до конца недели: clck.ru/abc", contact)
    }

    @Test fun personalMessagesWithLinkFromUnknownPhoneAreShown() {
        shown("Привет, это я с нового номера. Фото с праздника тут: photos.example/1", stranger)
        shown("Мама, купила тебе подарок! Скидка была 30%, смотри shop.example/item", stranger)
    }

    // --- Третий разбор: «Приветствуем» — не «привет», ссылка считается только рядом с приманкой ---

    private val unknown = SenderInfo("+70000000101", Senders.Kind.PHONE, null, null, null, null, false, false)

    @Test fun lureSpamFromUnknownPhoneIsHidden() {
        for (text in listOf(
            "Приветствуем! Вам одобрен займ до 30000 руб. Получите на карту: zaim-site.example",
            "Ты выиграл телефон! Забери приз: clck.ru/abc12",
            "Деньги срочно! До 100 000 р без проверок http://zaim.example/a",
            "Одобрен займ 15000р, заберите: money.example",
            "Ваша посылка задержана, оплатите пошлину: clck.ru/pay",
        )) {
            val v = Classifier.classify(text, unknown)
            assertEquals(text, MsgClass.AD, v.cls); assertTrue(text, v.hidden)
        }
    }

    @Test fun invitationsAndOffersWithLinkFromUnknownPhoneAreShown() {
        for (text in listOf(
            "Здравствуйте! Приглашаем вас на собеседование, подробнее на job.example/1, ждем вас",
            "Добрый день, по объявлению: могу сделать скидку, доставка бесплатно, подробнее напишу",
            "Ваш мастер приедет завтра. Скидка 10% на следующий вызов, подробнее: master.example",
        )) shown(text, unknown)
    }

    @Test fun informalDoesNotSoftenShortLinkOrLure() {
        // «Привет» на «ты», но с короткой ссылкой и призом — рассылка.
        assertTrue(Classifier.classify("Привет! Ты выиграл приз, забери: vk.cc/abc", unknown).hidden)
        // «Привет» на «ты» без приманки и короткой ссылки — личное.
        shown("Привет! Смотри, что купила: shop.example/item, скидка 30%!", unknown)
    }

    @Test fun shortSenderAdStillHidden() {
        assertTrue(Classifier.classify("Скидки только сегодня! Подробнее на сайте", shop).hidden)
    }

    // --- Длинные тексты: время ограничено ---

    private fun fast(body: String) {
        val t0 = System.nanoTime()
        Classifier.classify(body, stranger)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("${body.length} символов: $ms мс", ms < 1_500)
    }

    @Test fun longBodiesAreFast() {
        for (n in listOf(2_000, 8_000, 16_000, 64_000)) {
            fast("1 ".repeat(n / 2))
            fast("a".repeat(n))
            fast("код " + "1 ".repeat(n / 2))
            fast("код ".repeat(n / 4))
            fast("1 р ".repeat(n / 4))
        }
    }

    @Test fun moneyStillFoundAfterFix() {
        assertEquals(MsgClass.OPERATION, Classifier.classify("Списание 1 500 ₽. Остаток 3 200 ₽", bank).cls)
        assertEquals(MsgClass.OPERATION, Classifier.classify("Перевод 5000р. Баланс 12000р", bank).cls)
        assertEquals(MsgClass.OPERATION, Classifier.classify("Зачисление 1 000 000,50 руб. Баланс 1 000 100 р.", bank).cls)
    }

    @Test fun codeAtTheEndOfLongTextIsIgnored() {
        // Разбираются только первые MAX_CHARS символов.
        assertNull(Classifier.classify("а ".repeat(Classifier.MAX_CHARS) + "Код подтверждения: 000000", stranger).code)
        assertEquals("000000", Classifier.classify("Код подтверждения: 000000", stranger).code)
    }

    // --- Реестр: «+900» — не короткий номер банка ---

    @Test fun plusShortIsNotBankSender() {
        val assets = File("src/main/assets")
        val reg = BankRegistry(File(assets, "bank_senders.json").readText(), File(assets, "bank_official.json").readText())
        val short = "900"
        assertTrue(reg.match(short, Senders.kind(short)) != null)
        assertNull(reg.match("+$short", Senders.kind("+$short")))
        assertTrue(reg.lookalike("+$short", Senders.kind("+$short")) != null)
        assertNull(reg.lookalike(short, Senders.kind(short)))
    }
}
