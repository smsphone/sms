package app.phoneapps.sms.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Сводная таблица примеров из всех разборов — договор классификатора: правка, которая меняет хоть одну строку,
 * должна менять и таблицу (осознанно). Тексты, номера и домены вымышлены (+7 000 000-xx-xx, *.example,
 * короткие ссылки — как у настоящих рассылок).
 *
 * Правило для незнакомого живого номера: прятать — крайняя мера, только при ссылке И приманке: займ или кредит
 * «одобрен», «без отказа», «без проверок»; казино, фриспины; «вы выиграли» (а «ты выиграл», «выигрыш», «лотерея» —
 * только с короткой ссылкой); «оплатите пошлину» (не «госпошлину»); таможенный сбор или доставка посылки с суммой и
 * «оплатите»; сумма или процент с узким рекламным призывом (переходите, оформите, успейте, только сегодня, забирайте бонус).
 * Вопрос «кредит одобрен?» — не предложение.
 * Буквенное имя (не банк): займ со ссылкой прячется, даже если похож на операцию; платёж по взятому займу — нет.
 * Статус заказа («не принял заказ», «задерживается») показывается даже с припиской о скидке, но не с пометкой «Реклама».
 * Без ссылки незнакомый номер не прячется никогда; со ссылкой он не бывает «Операцией» (у него карточка риска).
 */
class ClassifierCorpusTest {
    private enum class Who { UNKNOWN, CONTACT, ALPHA, BANK }
    private enum class Want { HIDDEN, SHOWN }

    private val unknown = SenderInfo("+70000000101", Senders.Kind.PHONE, null, null, null, null, false, false)
    private val contact = unknown.copy(contactName = "Контакт")
    private val alpha = SenderInfo("SHOP", Senders.Kind.ALPHA, null, null, null, null, false, false)
    private val bank = SenderInfo(
        "BANK", Senders.Kind.ALPHA, null, BankMatch(listOf("Банк")), Official("Банк", listOf("0000"), emptyList(), emptyList(), ""), null, false, false,
    )

    /** risk — должна быть карточка WARN или DANGER; danger — именно DANGER; notCls — такого класса быть не должно. */
    private class Row(
        val who: Who, val text: String, val want: Want, val cls: MsgClass? = null,
        val risk: Boolean = false, val notCls: MsgClass? = null, val danger: Boolean = false,
    )

    private val rows = listOf(
        // --- Незнакомый номер: прятать ---
        Row(Who.UNKNOWN, "Займ до 30000 руб без отказа! Одобрение за 5 минут. Переходите: clck.ru/abc", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Вам одобрен кредит 150000 р. Получите по ссылке vk.cc/xyz", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Приветствуем! Вам одобрен займ до 30000 руб. Получите на карту: zaim-site.example", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Ты выиграл телефон! Забери приз: clck.ru/abc12", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Деньги срочно! До 100 000 р без проверок http://zaim.example/a", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Одобрен займ 15000р, заберите: money.example", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Ваша посылка задержана, оплатите пошлину: clck.ru/pay", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Привет! Ты выиграл приз, забери: vk.cc/abc", Want.HIDDEN),
        Row(Who.UNKNOWN, "Казино: 200 фриспинов без депозита! Забирайте бонус: clck.ru/x1", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Поздравляем, вы выиграли телефон! Подробности: vk.cc/q1", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Ваш номер выиграл в лотерее 100 000 р! Подробности: clck.ru/l1", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Микрозайм под 0% без отказа, оформите: zaim.example/a", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Таможенный сбор 350 р, оплатите: clck.ru/t1", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Скидка 50% на всё, только сегодня! Переходите: shop.example/sale", Want.HIDDEN, MsgClass.AD),
        // Требования оплаты: доставка посылки — приманка (прячем); просто доставка и долг — нет (так пишут курьеры,
        // магазины и свои). «Операцией» не бывают, карточка риска есть.
        Row(Who.UNKNOWN, "Посылка ожидает доставки, оплатите 150 р: clck.ru/d1", Want.HIDDEN, risk = true, notCls = MsgClass.OPERATION),
        Row(Who.UNKNOWN, "Оплатите доставку 150 р: delivery.example/pay", Want.SHOWN, risk = true, notCls = MsgClass.OPERATION),
        Row(Who.UNKNOWN, "У вас долг 5300 р, оплатите: debt.example/pay", Want.SHOWN, risk = true, notCls = MsgClass.OPERATION),
        Row(Who.UNKNOWN, "Оплати доставку пиццы 700 р, ссылка: pizza.example/o/7", Want.SHOWN),
        Row(Who.UNKNOWN, "Оплатите доставку заказа 300 р: ссылка на оплату shop.example/p. Курьер привезёт в 18:00", Want.SHOWN),
        Row(Who.UNKNOWN, "Сбор за хранение 200 р, оплатите на складе. Адрес: sklad.example/a", Want.SHOWN),
        Row(Who.UNKNOWN, "Твой кредит одобрен? Пришли ссылку на банк: bank.example/x. Нужно 5000 р", Want.SHOWN),
        Row(Who.UNKNOWN, "Жмите на ссылку, я подключил тебя к семейному плану, 300 р в месяц: plan.example/f", Want.SHOWN),

        Row(Who.UNKNOWN, "Ваш заём до 25 000 ₽ готов к выплате. Забрать тут: lts.si/ab1cd", Want.HIDDEN, MsgClass.AD),
        Row(Who.UNKNOWN, "Осталось пару шагов — получите займ на карту за 5 минут! lts.si/ab2cd", Want.HIDDEN, MsgClass.AD),

        // --- Решение 1 (последний разбор): без ссылки незнакомый номер не прячется. Раньше эти строки были «прятать». ---
        Row(Who.UNKNOWN, "Скидка 50% на всё, только сегодня!", Want.SHOWN),
        Row(Who.UNKNOWN, "Скидка 50% на всё в магазине, только сегодня!", Want.SHOWN),
        Row(Who.UNKNOWN, "Скидки до 50% только сегодня! Переходите в магазин. Реклама", Want.SHOWN),
        Row(Who.UNKNOWN, "Акция! Скидки и бонусы, кешбэк 10%, оформите карту уже сейчас, успейте!", Want.SHOWN),

        // --- Незнакомый номер: показывать ---
        Row(Who.UNKNOWN, "Привет! Глянь видео: vk.cc/abc1", Want.SHOWN, MsgClass.PERSONAL),
        Row(Who.UNKNOWN, "Вот фото с выпускного! vk.cc/aB1", Want.SHOWN, MsgClass.PERSONAL),
        Row(Who.UNKNOWN, "Привет! Я взяла кредит на машину, представляешь! Подробнее расскажу", Want.SHOWN),
        Row(Who.UNKNOWN, "Привет! Скинь ссылку на кредитный калькулятор, ипотеку смотрим!", Want.SHOWN),
        Row(Who.UNKNOWN, "Привет! Мы выиграли матч! Фото тут: club.example/1. Подробнее расскажу", Want.SHOWN),
        Row(Who.UNKNOWN, "Ты выиграл конкурс рисунков! Приз вручат в пятницу. Подробнее: school.example", Want.SHOWN),
        Row(Who.UNKNOWN, "Ваша посылка прошла таможню и будет доставлена завтра! Отследить: post.example/123. Подробнее в приложении", Want.SHOWN),
        Row(Who.UNKNOWN, "Ваша посылка задержана на сортировке, доставим завтра! Подробнее: post.example/1", Want.SHOWN),
        Row(Who.UNKNOWN, "Твоя посылка задержана на почте, забери до пятницы! Подробнее: post.example/2", Want.SHOWN),
        Row(Who.UNKNOWN, "У вас задолженность за обучение. Подробнее у классного руководителя. Ждем вас на собрании!", Want.SHOWN),
        Row(Who.UNKNOWN, "Задолженность по налогу. Подробнее в личном кабинете", Want.SHOWN),
        Row(Who.UNKNOWN, "Здравствуйте! Приглашаем вас на собеседование, подробнее на job.example/1, ждем вас", Want.SHOWN),
        Row(Who.UNKNOWN, "Добрый день, по объявлению: могу сделать скидку, доставка бесплатно, подробнее напишу", Want.SHOWN),
        Row(Who.UNKNOWN, "Ваш мастер приедет завтра. Скидка 10% на следующий вызов, подробнее: master.example", Want.SHOWN),
        Row(Who.UNKNOWN, "Купила тебе подарок! Скидка была 30%, смотри shop.example/item", Want.SHOWN),
        Row(Who.UNKNOWN, "Поздравляем с днём рождения! Подарок ждёт тебя дома", Want.SHOWN, MsgClass.PERSONAL),
        Row(Who.UNKNOWN, "Родительское собрание в пятницу в 18:00, подробнее у классного руководителя. Ждем вас!", Want.SHOWN),
        Row(Who.UNKNOWN, "Привет! Приходи сегодня, скидки в магазине до конца недели, подарок купила!", Want.SHOWN),
        Row(Who.UNKNOWN, "Привет, это я с нового номера. Фото с праздника тут: photos.example/1", Want.SHOWN),
        Row(Who.UNKNOWN, "Привет! Смотри, что купила: shop.example/item, скидка 30%!", Want.SHOWN),
        Row(Who.UNKNOWN, "Сотрудник банка позвонит вам, назовите ему код из SMS", Want.SHOWN),
        Row(Who.UNKNOWN, "Код подтверждения: 000000", Want.SHOWN, MsgClass.OTP),
        Row(Who.UNKNOWN, "Привет, это я с нового номера. Забери хлеб по дороге, я оставила 500р", Want.SHOWN),
        Row(Who.UNKNOWN, "Забери ребёнка из школы в 15:00, я дала 200 р на обед", Want.SHOWN),
        Row(Who.UNKNOWN, "Ваш заказ на 3500 р оформлен. Получите его в пункте выдачи завтра", Want.SHOWN),
        Row(Who.UNKNOWN, "Получите справку в регистратуре, стоимость от 300 р", Want.SHOWN),
        Row(Who.UNKNOWN, "Успей забрать вещи до вечера, отдаю за 500 р", Want.SHOWN),
        Row(Who.UNKNOWN, "Оплатите коммуналку 50% как договаривались", Want.SHOWN),
        Row(Who.UNKNOWN, "Оплатите, пожалуйста, госпошлину за паспорт до пятницы", Want.SHOWN),
        Row(Who.UNKNOWN, "Оплати госпошлину за права, ссылка: pay.example/1", Want.SHOWN, risk = true),
        Row(Who.UNKNOWN, "Забери приз за конкурс в школе, фото тут: school.example/2", Want.SHOWN),
        Row(Who.UNKNOWN, "Получите приз в библиотеке, подробности library.example", Want.SHOWN),
        Row(Who.UNKNOWN, "Ваша карта заблокирована. Позвоните по номеру 8 800 000-00-01", Want.SHOWN, danger = true),

        // --- Контакт: личное не прячется ---
        Row(Who.CONTACT, "Привет! Поздравляем с днём рождения! Подарок ждёт, приходи в кино, смотрите фильм уже сейчас", Want.SHOWN),
        Row(Who.CONTACT, "Привет! Вот ссылка на скидки до конца недели: clck.ru/abc", Want.SHOWN),
        Row(Who.CONTACT, "Там скидки в магазине, акция до конца недели, зайдём?", Want.SHOWN),
        Row(Who.CONTACT, "Ты выиграл телефон! Забери приз: clck.ru/abc12", Want.SHOWN),

        // --- Буквенное имя (не банк) ---
        Row(Who.ALPHA, "Скидки только сегодня! Подробнее на сайте", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "−300 ₽ на первый заказ по коду ЗИМА до 31.01", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "У вас есть 500 ₽ на покупки в магазине!", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "7310 — введите, чтобы подтвердить вход. Никому не говорите", Want.SHOWN, MsgClass.OTP),
        Row(Who.ALPHA, "Ваш заказ доставлен в пункт выдачи", Want.SHOWN),
        // Займы со ссылкой: прятать.
        Row(Who.ALPHA, "Заём на карту 42140р одобрен. Получите за 5 мин v.zaim.example/0aBcD", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Выгодный займ на lts.si/ab3cd ООО МКК «Пример»! Оценивайте свои финансовые возможности и риски", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Осталось пару шагов — заполните заявку до конца и получите займ на карту за 5 минут! lts.si/ab4cd", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Ваш заём до 25 000 ₽ готов к выплате. Забрать тут: lts.si/ab5cd", Want.HIDDEN, MsgClass.AD, risk = true),
        Row(Who.ALPHA, "Одобрен перевод займа 35000р 01.01.2026 07:44 z.zaim.example/05ab", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Ваш первый заём до 34,000 руб — бесплатно. o.zaim.example/0aJ", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Доступен заём - 39817р. Зачислим быстро r.zaim.example/0ap", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Гарантированно одобрим займ 5500₽! Заберите: zaim.example/r/21w", Want.HIDDEN, MsgClass.AD),
        // Обещают деньги, но слова «займ» нет.
        Row(Who.ALPHA, "Деньги уже ждут перевода 59750₽ n.dengi.example/09X", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Одобрено. Укажите реквизиты перевода средств o.dengi.example/01i", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Перевести готовы 59 900 руб на вашу карту s.dengi.example/05b", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "💳 Перевод 24 500 ₽ ожидает подтверждения. Получить на карту: dengi.example/a1", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Вы просили – вам одобрили. До 30 000 руб. на карту. Получить: i.dengi.example/d1", Want.HIDDEN, MsgClass.AD),
        // Деньги, которых ждут: показывать.
        Row(Who.ALPHA, "Возврат одобрен. Деньги поступят на карту за 3 дня: shop.example/r", Want.SHOWN),
        Row(Who.ALPHA, "Одобрено. Возврат 1500 р придёт на карту, статус: shop.example/r", Want.SHOWN),
        Row(Who.ALPHA, "Выплата по страховому случаю одобрена. Укажите реквизиты: strah.example/lk", Want.SHOWN),
        Row(Who.ALPHA, "Вам одобрили пособие. Укажите реквизиты карты в кабинете: posobie.example", Want.SHOWN),
        Row(Who.ALPHA, "Покупатель оплатил товар. Деньги ждут получения: market.example/s", Want.SHOWN),
        Row(Who.ALPHA, "Перевод 5000 р на карту *0000 выполнен. Чек: pay.example/c", Want.SHOWN, MsgClass.OPERATION),
        Row(Who.BANK, "Перевод 5000 р ожидает подтверждения. Получить: bank.example/p", Want.SHOWN),
        Row(Who.CONTACT, "Готовы перевести 5000 р, скинь карту. Чек тут: pay.example/c", Want.SHOWN),
        Row(Who.UNKNOWN, "Мы готовы перевести 5000 р за шкаф, вот объявление: board.example/1", Want.SHOWN),
        // «Займёт» — не займ.
        Row(Who.ALPHA, "Получите посылку в пункте выдачи, это займёт 5 минут: post.example/3", Want.SHOWN),
        Row(Who.ALPHA, "Оформите пропуск заранее, это займёт пару минут: office.example/p", Want.SHOWN),
        Row(Who.UNKNOWN, "Заявка одобрена, оформление займёт 5 минут: office.example/z", Want.SHOWN),
        // Уже взятый займ: показывать.
        Row(Who.ALPHA, "Платёж по займу 5000 р до 25.01. Оплатить: zaim.example/pay", Want.SHOWN),
        Row(Who.ALPHA, "Займ погашен. Справка в кабинете: zaim.example/lk", Want.SHOWN),
        Row(Who.ALPHA, "Займ 5000 р выдан, деньги зачислены на карту *0000. Договор: zaim.example/d", Want.SHOWN),
        // Статус заказа: показывать, даже со скидкой в утешение.
        Row(Who.ALPHA, "Селлер не принял заказ. Но мы дарим вам скидку 20%, промо 000abc00", Want.SHOWN, MsgClass.SERVICE),
        Row(Who.ALPHA, "Новый заказ! Подробнее: shop.example/o/1", Want.SHOWN),
        Row(Who.ALPHA, "У вас новый заказ №15! Подтвердите до 18:00, подробнее в приложении", Want.SHOWN),
        Row(Who.ALPHA, "Заказ отменён магазином. Дарим 500 бонусов на следующую покупку!", Want.SHOWN),
        Row(Who.ALPHA, "Заказ задерживается до 18:30. Дарим скидку 10%", Want.SHOWN),
        Row(Who.ALPHA, "Доставка задерживается. Сообщим, когда заказ будет у курьера", Want.SHOWN),
        // Реклама со словом «заказ»: прятать.
        Row(Who.ALPHA, "Скидка 20% на новый заказ! Успейте до воскресенья", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Оформите заказ сегодня и получите подарок!", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Заказ готовых букетов со скидкой 20%, выбирайте!", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Цветы ждут! −1000₽ по коду ЛЕТО до 14.06 shop.example/jun", Want.HIDDEN, MsgClass.AD),
        Row(Who.ALPHA, "Заказ принят! Скидка 30% на всё до конца недели. Реклама", Want.HIDDEN, MsgClass.AD),

        // --- Банк: безопасность и операции не прячутся никогда ---
        Row(Who.BANK, "Ваша карта заблокирована. Узнайте подробнее в приложении", Want.SHOWN, MsgClass.SECURITY),
        Row(Who.BANK, "Вход в приложение с нового устройства. Если это не вы, позвоните по номеру на карте. Подробнее в приложении!", Want.SHOWN, MsgClass.SECURITY),
        Row(Who.BANK, "Ваша карта временно заблокирована из-за подозрительной операции. Подробнее в приложении", Want.SHOWN),
        Row(Who.BANK, "Изменён пароль для входа. Если это были не вы, свяжитесь с банком", Want.SHOWN, MsgClass.SECURITY),
        Row(Who.BANK, "Вход в личный кабинет в 10:00. Если не вы, позвоните в банк", Want.SHOWN, MsgClass.SECURITY),
        Row(Who.BANK, "Покупка 1 250 ₽. Баланс 10 000 ₽. Кредитная карта с лимитом до 500 000 ₽ — оформите! Реклама", Want.SHOWN, MsgClass.OPERATION),
        Row(Who.BANK, "Оплата 300 р. карта *0000. Скидки и кешбэк до 30% — подключите! Реклама", Want.SHOWN, MsgClass.OPERATION),
        Row(Who.BANK, "Покупка по карте *0000 на 450 р. Доступно 2000 р.", Want.SHOWN, MsgClass.OPERATION),
        Row(Who.BANK, "Зачисление 15000 р. Баланс 20000 р. Оформите кредитную карту с кешбэком", Want.SHOWN, MsgClass.OPERATION),
        Row(Who.BANK, "Перевод 1000 р. выполнен!", Want.SHOWN, MsgClass.OPERATION),
        Row(Who.BANK, "Код для входа 000000. Никому его не сообщайте", Want.SHOWN, MsgClass.OTP),
        Row(Who.BANK, "Кешбэк до 30% у партнёров! Подробнее в приложении. Реклама", Want.HIDDEN, MsgClass.AD),
        Row(Who.BANK, "Защитите карту от блокировки: подключите услугу со скидкой! Реклама", Want.HIDDEN, MsgClass.AD),
        Row(Who.BANK, "Покупки в рассрочку без % — оформите прямо сейчас", Want.HIDDEN, MsgClass.AD),
    )

    /** Opros рассылает только опросы: реклама по имени, даже если в тексте нет рекламных слов. Код и доверие сильнее. */
    @Test fun surveySenderIsAd() {
        fun s(name: String) = alpha.copy(address = name)
        val plain = "Оцените обслуживание от 1 до 5: survey.example/a"
        assertFalse(Classifier.classify(plain, alpha).hidden)
        for (name in listOf("Opros", "OPROS", " opros ", "Опрос")) {
            val v = Classifier.classify(plain, s(name))
            assertEquals(name, MsgClass.AD, v.cls)
            assertTrue(name, v.hidden)
        }
        assertTrue(Classifier.classify("Ваш заказ доставлен? Ответьте на 3 вопроса", s("Opros")).hidden)
        assertFalse(Classifier.classify("Код для входа 000000", s("Opros")).hidden)
        assertFalse(Classifier.classify(plain, s("Opros").copy(userTrusted = true)).hidden)
        assertFalse(Classifier.classify(plain, s("OprosService")).hidden)
    }

    @Test fun corpus() {
        val failed = ArrayList<String>()
        for (r in rows) {
            val s = when (r.who) { Who.UNKNOWN -> unknown; Who.CONTACT -> contact; Who.ALPHA -> alpha; Who.BANK -> bank }
            val v = Classifier.classify(r.text, s)
            val ok = v.hidden == (r.want == Want.HIDDEN) && (r.cls == null || v.cls == r.cls) && (r.notCls == null || v.cls != r.notCls) &&
                (!r.risk || v.risks.any { it.level == RiskLevel.WARN || it.level == RiskLevel.DANGER }) &&
                (!r.danger || v.risks.any { it.level == RiskLevel.DANGER })
            if (!ok) failed += "${r.who} «${r.text}»: ждали ${r.want}${r.cls?.let { " $it" } ?: ""}, получили ${v.cls}${if (v.hidden) " (скрыто)" else ""} ${v.reasons} ${v.risks.map { it.level }}"
        }
        println("ClassifierCorpusTest: ${rows.size - failed.size}/${rows.size}")
        assertEquals(failed.joinToString("\n"), 0, failed.size)
    }
}
