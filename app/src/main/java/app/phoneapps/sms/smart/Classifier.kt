package app.phoneapps.sms.smart

enum class MsgClass(val label: String) {
    OTP("Код"), OPERATION("Операция"), SECURITY("Безопасность"), AD("Реклама"),
    PERSONAL("Личное"), SERVICE("Уведомление"), NONE(""),
    /** РСЧС и МЧС: не прячется никогда, даже по чёрному списку (см. Alerts). */
    ALERT("Оповещение")
}

enum class RiskLevel { WARN, DANGER }
data class Risk(val level: RiskLevel, val text: String)

data class Verdict(
    val cls: MsgClass,
    val hidden: Boolean,
    val reasons: List<String>,
    val code: String?,
    val risks: List<Risk>,
    val userSet: Boolean = false,
    /** Угроза прямо сейчас (атака БПЛА, «пройдите в укрытие») от РСЧС: уведомление сразу и в своём канале. */
    val urgent: Boolean = false,
) {
    val danger get() = risks.any { it.level == RiskLevel.DANGER }
    companion object { val NONE = Verdict(MsgClass.NONE, false, emptyList(), null, emptyList()) }
}

/**
 * Разбор текста SMS на устройстве, без отправки текста наружу.
 * Порядок по ТЗ: код и операция пропускаются всегда (даже с рекламным хвостом),
 * реклама скрывается только по набору признаков, неуверенность — не спам.
 * Словари общие: типовые слова банковских уведомлений и рекламных рассылок, без названий отдельных сервисов.
 */
object Classifier {
    private const val NL = "(?<![\\p{L}\\p{N}])" // начало слова для кириллицы и латиницы
    private const val NR = "(?![\\p{L}])"           // конец слова
    /** Займ, но не глагол «займёт 5 минут», «займите очередь» (ё к этому времени уже е). */
    private const val LOAN = "(займ(?!ет|ут|ите|ем|ешь|ись)|заем)"
    private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)

    // --- Коды ---
    private val codeWord = rx("${NL}(?<!промо)(?<!promo)(код|code|пароль|password|kod|parol)")
    private val notOtpAfterCode = rx("^\\S*\\s*(скидк|на скидку|акци|купон|подар|промо|регион|города|страны|участник)")
    private val digitCode = Regex("(?<![\\d*•])(?<!\\d[.,])(?<!\\d-)(\\d{4,8}|\\d{3}[- ]\\d{3})(?!\\d|[.,]\\d|-\\d|\\s?(?:руб|р\\.|₽|%|rub))")
    /** «5866 — введите…», «1234 is your code»: код в самом начале сообщения. */
    private val leadingCode = rx("^\\s*(?:<#>\\s*)?(\\d{4,8})\\s*[-–—:]?\\s*(введите|это ваш|is your|ваш код|код\\s)")
    private val cardHint = rx("(карт\\S*|card|mir|visa|счет\\S*|счёт\\S*|договор\\S*|\\*|•|ecmc)\\s*[-:№]?\\s*$")

    // --- Операции ---
    private val opPrimary = rx("${NL}(покупк|оплат|списан|зачислен|перевод|поступ(ил|лен)|пополнен|снят|возврат|платеж|платёж|выдача|начислен|отмена операц|purchase|payment)")
    private val opSecondary = rx("${NL}(баланс|доступно|остаток)")
    /**
     * Сумма: «1 250 ₽», «5000р». Начало — не посреди числа (иначе на «1 1 1 1 …» поиск квадратичный),
     * длина числа ограничена: самые длинные суммы вида «1 000 000 000,00».
     */
    private val money = rx("(?<!\\d)(?<!\\d\\s)\\d[\\d\\s]{0,15}(?:[.,]\\d{1,2})?\\s?(?:₽|руб|rub|rur|[рp]\\.?(?![\\p{L}]))")
    /** Маска карты в операции: «*1234», «•1234», «MIR-1234». */
    private val cardMask = rx("([*•]\\s?\\d{4}(?!\\d)|(mir|visa|ecmc)[-\\s]?\\d{4}(?!\\d))")
    /** Перед суммой «до», «от», «получите» — это предложение, а не операция («до 500 000 ₽», «от 999р»). */
    private val offerBefore = rx("(${NL}до|${NL}от|у вас есть|получите|пришл[её]м|кредит\\S*|лимит\\S*)\\s*[-–—]?\\s*$")

    private val security = rx("(парол\\S* изменен|изменен\\S* парол|вход в |вход с |новое устройств|заблокирован|блокировк|подозрительн|если (это )?(были |входили )?не вы|смена номера|изменен\\S* номер|выпущена карта|доступ к (личному )?кабинет|добавлена в)")

    // --- Реклама ---
    private val adStrong = listOf("реклама", "erid", "промокод", "предодобр", "отписат", "отказаться от рассылки", "стоп на ")
    private val adStrongAnywhere = listOf("розыгрыш") // «мегарозыгрыш»
    private val adNormal = listOf(
        "кредит", "ипотек", "ставк", "кэшбэк", "кешбэк", "cashback", "акци", "скидк",
        "распродаж", "выгодн", "предложени", "подарок", "подарк", "бонус", "оформите", "оформить", "успейте",
        "только сегодня", "специальн", "персональн", "бесплатн", "переходите", "подробнее", "узнайте",
        "получите", "получайте", "приглаша", "выиграй", "лимит", "вклад", "доходност", "страховк", "без процентов",
        "под 0", "одобрен", "на выгодных", "до конца", "закажите", "покупайте", "дарим", "смотрите", "подключите",
        "подключайтесь", "подписк", "посоветуйте", "пришлем", "пришлём", "на любые цели", "на ваши цели", "рассрочк",
        "персональные условия", "специальной цене", "невероятн", "цены от", "новинки", "хиты", "опрос", "пройдите",
        "подайте заявку", "выберите", "выбирайте", "включите", "попробуйте", "приготовили", "специально для вас",
        "не пропустите", "ждем вас", "ждут вас", "в подарок", "поздравляем", "преимуществ", "уже сейчас", "прямо сейчас",
        "без лишних", "без справок", "развлечени", "без комиссии", "на любые покупки", "победител", "победили",
        "участвуйте", "заходите", "присоединяйтесь", "без переплат",
        "премьер", "сериал", "фильм", "кино", "трансляци", "документальн", "подборк", "коллекци", "турнир",
    )
    private val adAnywhere = listOf("скидк", "акци") // «мегаскидки», «суперакция»
    private val adRx = (adStrong + adNormal).associateWith { rx(NL + Regex.escape(it)) } +
        (adStrongAnywhere + adAnywhere).associateWith { rx(Regex.escape(it)) } +
        ("займ" to rx("${NL}(микро)?$LOAN"))
    private val strongSet = (adStrong + adStrongAnywhere).toSet()
    /** «−500 ₽», «-20%»: скидка в тексте. */
    private val discount = Regex("(?<![\\p{L}\\p{N}])[-−–]\\s?\\d+\\s?(₽|%|руб)")
    /** «по коду LETO», «по промокоду»: код скидки, а не код входа. */
    private val promoCode = rx("по (промо)?коду\\s+(?!подтвер|из\\s|в\\s|sms|смс)[a-zа-я][a-zа-я0-9]{2,}")
    /** «У вас есть 500 ₽ на …», «500 бонусов»: подаренный баланс магазина. */
    private val giftBalance = rx("у вас есть\\s+\\d[\\d\\s]*\\s?(₽|руб|бонус|балл)")
    private val percent = Regex("\\d\\s?%")
    /*
     * Незнакомый живой номер (+7 9xx…): прятать — крайняя мера. Ошибочно спрятанное личное SMS хуже показанного спама
     * (у того всё равно есть карточка риска). Прячем, только если есть ссылка И приманка (см. phoneOffer).
     * Сводный список примеров — ClassifierCorpusTest.
     */
    /** Займ или кредит «одобрен», «без отказа», «без проверок». Вопрос («Твой кредит одобрен?») — не предложение. */
    private val loanOffer = rx("(одобрен\\S*[^.!?\\n]{0,25}${NL}(микро)?(${LOAN}|кредит)(?!\\S*\\s*\\?)|${NL}(микро)?(${LOAN}|кредит)\\S*[^.!?\\n]{0,25}одобрен(?!\\S*\\s*\\?)|${NL}без (отказа|проверок)${NR})")
    /** «Заём до 25 000 ₽ готов к выплате»: то же обещание другими словами. */
    private val loanReady = rx("${NL}(микро)?${LOAN}[^.!?\\n]{0,40}${NL}готов\\S*\\s+к\\s+(выплат|выдач|перевод|получени)")
    /** Призыв взять займ: «выгодный займ», «получите займ», «забрать займ». Прячет только вместе со ссылкой (см. loanSpam). */
    private val loanPush = rx("(${NL}(микро)?${LOAN}[^.!?\\n]{0,40}${NL}(одобр(ен|им|ил|ят)|доступ|бесплатн|получите|получи${NR}|забер|забра|оформи)|${NL}(одобр(ен|им|ил|ят)|доступ|выгодн|первый|получите|получи${NR}|забер|забра|оформи)[^.!?\\n]{0,40}${NL}(микро)?${LOAN})")
    /**
     * Обещание денег без слова «займ»: «деньги уже ждут перевода 59750₽», «перевести готовы 59 900 руб на вашу карту»,
     * «перевод 24 500 ₽ ожидает подтверждения. Получить на карту», «одобрено. Укажите реквизиты перевода», «вам одобрили
     * до 30 000 руб. на карту». Только со ссылкой, от буквенного имени не из справочников (см. loanSpam).
     */
    private val moneyLure = rx(
        "(${NL}(деньги|средства)${NR}[^.!?\\n]{0,20}${NL}(ждут|ожидают|готовы)[^.!?\\n]{0,15}${NL}(перевод|выплат|выдач|получени|зачислени)" +
            "|${NL}(перевести|выдать|зачислить|перечислить)\\s+готовы|${NL}готовы\\s+(перевести|выдать|зачислить|перечислить)" +
            "|${NL}перевод\\S*\\s+(на\\s+)?\\d[^.!?\\n]{0,20}${NL}(ожидает|ждет)[^\\n]{0,40}${NL}(получить|получите|забрать|заберите)" +
            "|${NL}одобр(ено|или|им)${NR}[^\\n]{0,40}(${NL}реквизит|${NL}на (вашу )?карту))",
    )
    /** Деньги, которых человек и правда ждёт: возврат, страховая, пособие, зарплата, продажа. Это не приманка. */
    private val dueMoney = rx("${NL}(возвра|вернем|верн[ую]|компенсац|страхов|полис|пособи|субсиди|вычет|налог|больничн|зарплат|аванс|стипенди|пенси|выплат\\S* по|заявлени|обращени|покупател|заказ|сделк)")
    /** Обслуживание уже взятого займа: платёж, срок, погашение, выдача. Это не реклама, даже со ссылкой. */
    private val loanService = rx("${NL}(погаш|погас|просроч|задолж|долг|выдан|перечислен|зачислен|списан|оплат|платеж|возврат|верните|внесите)")

    /** Имена, от которых приходят только рассылки с опросами: реклама по одному отправителю, что бы ни было в тексте (ключ — Senders.key). */
    private val adSenders = setOf("opros", "опрос")

    // --- Заказы ---
    /**
     * Что случилось с заказом: «не принял заказ», «заказ задерживается», «доставка задерживается». Такое сообщение
     * показываем, даже если к нему приписали скидку в утешение. Призывы («оформите заказ», «скидка на новый заказ») — не статус.
     */
    private val orderStatus = rx(
        "(${NL}заказ(а|у|ы|ов)?${NR}[^.!?\\n]{0,30}${NL}(принят[аоы]?${NR}|не принял|подтвержден|оформлен[аоы]?${NR}|создан[аоы]?${NR}|собран[аоы]?${NR}|собирают|готов[аоы]?${NR}|отмен[её]н|отклон[её]н|доставлен[аоы]?${NR}|передан[аоы]?${NR}|отправлен[аоы]?${NR}|получен[аоы]?${NR}|в пути|у курьера|задержива|ожидает|прибыл|едет)" +
            "|${NL}(принял|подтвердил|отменил|отклонил|собрал|передал|доставил)[аи]?${NR}[^.!?\\n]{0,20}${NL}заказ" +
            "|${NL}доставка\\s+(задержива|отмен|перенес)" +
            "|(^|[.!?:\\]]|${NL}у вас|${NL}вам|${NL}поступил|${NL}пришел)\\s*новый заказ${NR}(?!\\s+(со скидк|в подарок|с выгод)))",
    )
    /** Законная пометка рекламы: с ней статус заказа не спасает. */
    private val adMark = rx("(${NL}реклама${NR}|${NL}erid)")
    /** Казино и «фриспины». */
    private val casino = rx("(${NL}казино|фриспин|free\\s?spin|без депозита)")
    /** «Вы выиграли …» (на «вы»). */
    private val wonFormal = rx("${NL}вы\\s+выиграли${NR}")
    /** «Ты выиграл», «выигрыш», «лотерея»: так пишут и знакомые, поэтому — только с короткой ссылкой. */
    private val wonInformal = rx("(${NL}ты\\s+выиграл[аи]?${NR}|${NL}выигрыш|${NL}лотере)")
    /** Требование таможенной пошлины («госпошлина» — не она): оплатить по ссылке. */
    private val dutyOffer = rx("(${NL}оплат\\S*[^.!?\\n]{0,20}${NL}пошлин|${NL}пошлин\\S*[^.!?\\n]{0,20}${NL}оплат)")
    /**
     * Таможенный сбор или доставка/хранение посылки, которые просят оплатить (с суммой — см. phoneOffer). Просто
     * «оплатите доставку» — не приманка: так пишут курьеры, магазины и свои («Оплати доставку пиццы…»).
     */
    private val feeDemand = rx("${NL}оплат")
    private val feeWord = rx("(${NL}таможенн\\S*\\s+сбор|${NL}(посылк|отправлени)[^\\n]{0,60}${NL}(доставк|хранени)|${NL}(доставк|хранени)[^\\n]{0,60}${NL}(посылк|отправлени))")
    /**
     * Узкий рекламный призыв: только вместе с суммой или процентом и ссылкой. «Забери», «получите», «оплатите», «успей»,
     * «жмите» сюда не входят: так пишут и свои («Забери ребёнка…», «Жмите на ссылку, я подключил…»).
     */
    private val cta = rx("(${NL}(переходите|перейдите|активируйте|оформите|успейте)${NR}|${NL}только сегодня${NR}|${NL}забирайте\\s+бонус)")

    // --- Риски ---
    private val linkRx = rx("(https?://[^\\s]+|www\\.[^\\s]+|(?<![@\\w.])[a-z0-9][a-z0-9.-]{0,60}\\.(ru|рф|su|com|net|org|info|online|site|xyz|top|me|io|app|pro|club|link|ly|cc|shop|store|website|space|biz|live|click|example|si(?![a-z0-9]))(/[^\\s]*)?)")
    private val shorteners = setOf("clck.ru", "bit.ly", "tinyurl.com", "vk.cc", "goo.su", "cutt.ly", "is.gd", "t.ly", "rebrand.ly", "u.to", "onpoc.ru", "mrktlg.com", "ya.cc", "lts.si")
    private val phoneRx = Regex("(\\+7|8)[\\s(-]*\\d{3}[\\s)-]*\\d{3}[\\s-]*\\d{2}[\\s-]*\\d{2}")
    private val callVerb = rx("(позвоните|перезвоните|звоните|свяжитесь|наберите|обратитесь)")
    private val codeReq = rx("(?<!не )(?<!никому не )(сообщите|назовите|продиктуйте|скажите|отправьте|перешлите|введите на сайте)[^.\\n]{0,25}(код|пароль|cvv|cvc|данные карты)")
    private val pressure = rx("(безопасн\\S* сч[её]т|резервн\\S* сч[её]т|служб\\S* безопасности|сотрудник\\S* (цб|центробанка|банка россии|полиции|фсб)|декларировани|переведите (деньги|средства)|срочно)")
    private val appInstall = rx("(установите|скачайте|обновите)[^.\\n]{0,30}(приложени|apk|программ)")
    private val bankClaim = rx("(сбер|втб|т-банк|тинькофф|альфа-банк|газпромбанк|райффайзен|почта банк|совкомбанк|россельхозбанк|мтс банк|озон банк|ozon банк|яндекс банк|${NL}банк(а|е|у|ом)?${NR}|ваша карта|по вашей карте|ваш сч[её]т)")

    /** Разбираем только начало: признаки SMS — в первых строках, а очень длинный текст не должен тормозить список. */
    const val MAX_CHARS = 2000

    fun classify(raw: String, sender: SenderInfo): Verdict {
        val t = raw.take(MAX_CHARS).lowercase().replace('ё', 'е')
        if (Alerts.isOfficial(sender.address)) {
            val risks = risks(t, sender, MsgClass.ALERT)
            return Verdict(MsgClass.ALERT, false, emptyList(), null, risks,
                urgent = risks.none { it.level == RiskLevel.DANGER } && linkRx.findAll(t).all { host(it.value).endsWith(".gov.ru") } && Alerts.isUrgent(t))
        }
        val code = findCode(t)

        val reasons = ArrayList<String>()
        var ad = 0
        var strong = false
        for ((w, r) in adRx) if (r.containsMatchIn(t)) {
            reasons += w
            if (w in strongSet) { ad += 2; strong = true } else ad += 1
        }
        if (percent.containsMatchIn(t) || t.contains("без %")) { ad += 1; reasons += "%" }
        if (discount.containsMatchIn(t)) { ad += 1; reasons += "скидка" }
        if (promoCode.containsMatchIn(t)) { ad += 2; strong = true; reasons += "код скидки" }
        if (giftBalance.containsMatchIn(t)) { ad += 1; reasons += "баланс в подарок" }
        if ('!' in t) { ad += 1; reasons += "!" }
        // Незнакомый живой номер: свой порог (см. phoneOffer ниже), очки рекламы для него не считаются.
        val stranger = sender.kind == Senders.Kind.PHONE && sender.contactName == null
        var phoneOffer = false
        var strangerLink = false
        if (stranger) {
            val hosts = linkRx.findAll(t).map { host(it.value) }.toList()
            strangerLink = hosts.isNotEmpty()
            val shortLink = hosts.any { h -> h in shorteners || h.split('.').takeLast(2).joinToString(".") in shorteners }
            val sum = money.containsMatchIn(t) || percent.containsMatchIn(t) || t.contains("без %")
            val lure = loanOffer.containsMatchIn(t) || loanReady.containsMatchIn(t) || (shortLink && loanPush.containsMatchIn(t)) || casino.containsMatchIn(t) || wonFormal.containsMatchIn(t) ||
                (shortLink && wonInformal.containsMatchIn(t)) || dutyOffer.containsMatchIn(t) ||
                (sum && feeDemand.containsMatchIn(t) && feeWord.containsMatchIn(t)) ||
                ((sum || promoCode.containsMatchIn(t)) && cta.containsMatchIn(t))
            phoneOffer = strangerLink && lure
            if (phoneOffer) { reasons += "приманка"; reasons += "ссылка" }
        }

        val amount = hasOperationAmount(t)
        val primary = opPrimary.containsMatchIn(t)
        val isOp = amount && (primary || (opSecondary.containsMatchIn(t) && ad < 2))
        val isSec = security.containsMatchIn(t)

        // Порог скрытия зависит от отправителя. Рекламу по закону помечают «Реклама»/erid (сильный признак).
        // Контакт: только с сильным признаком. Незнакомый живой номер — только ссылка вместе с приманкой.
        val adEnough = when {
            sender.contactName != null -> strong && ad >= 4
            // Незнакомый номер: ссылка и приманка (см. выше).
            stranger -> phoneOffer
            else -> ad >= 2
        }
        // Банк из реестра (или отправитель, которому доверяет пользователь): блокировку, вход с нового устройства
        // и операцию с остатком или картой не прячем, даже с рекламным хвостом («… Реклама»).
        // Без пометки «Реклама» сообщение о безопасности тоже не прячем, сколько бы в нём ни было «подробнее».
        val trusted = sender.isBank && sender.lookalikeOf == null
        // Имя вместо номера: займ навязывают вместе со ссылкой. Проверяем до «Операции»: «Одобрен перевод займа 35000р» — не перевод.
        val loanSpam = !trusted && !stranger && sender.contactName == null && linkRx.containsMatchIn(t) &&
            (loanReady.containsMatchIn(t) || loanPush.containsMatchIn(t) ||
                (sender.org == null && moneyLure.containsMatchIn(t) && !dueMoney.containsMatchIn(t))) && !loanService.containsMatchIn(t)
        // Отправитель рассылает только опросы: текст не важен. Код и предупреждение об угрозе всё равно показываем.
        val adSender = !trusted && sender.kind == Senders.Kind.ALPHA && Senders.key(sender.address) in adSenders && !Alerts.isThreat(t)
        // Статус заказа важнее приписанной скидки. Незнакомому номеру поблажки нет: у него свой порог (phoneOffer).
        val order = !stranger && sender.lookalikeOf == null && !loanSpam && orderStatus.containsMatchIn(t) && !adMark.containsMatchIn(t)
        val opEvidence = isOp && (opSecondary.containsMatchIn(t) || cardMask.containsMatchIn(t))
        val cls = when {
            code != null -> MsgClass.OTP
            trusted && opEvidence -> MsgClass.OPERATION
            trusted && isSec && !strong -> MsgClass.SECURITY
            loanSpam -> { reasons += "займ"; reasons += "ссылка"; MsgClass.AD }
            adSender -> { reasons.add(0, "отправитель опросов"); MsgClass.AD }
            // Незнакомый номер со ссылкой — не «Операция»: «оплатите доставку 150 р: …» — приманка, а не списание.
            isOp && !(stranger && strangerLink) && !(strong && ad >= 4) && !(ad >= 4 && !primary) -> MsgClass.OPERATION
            isSec && ad < 2 -> MsgClass.SECURITY
            // Об угрозе атаки предупреждают и другие (область, оператор): «пройдите в укрытие!» — не реклама. Со ссылкой — как обычно.
            Alerts.isThreat(t) && !linkRx.containsMatchIn(t) -> if (sender.kind == Senders.Kind.PHONE) MsgClass.PERSONAL else MsgClass.SERVICE
            adEnough && !order -> MsgClass.AD
            sender.kind == Senders.Kind.PHONE -> MsgClass.PERSONAL
            else -> MsgClass.SERVICE
        }
        return Verdict(
            cls = cls,
            hidden = cls == MsgClass.AD,
            reasons = if (cls == MsgClass.AD) reasons.distinct() else emptyList(),
            code = code,
            risks = risks(t, sender, cls),
        )
    }

    private fun hasOperationAmount(t: String) = money.findAll(t).any { m ->
        !offerBefore.containsMatchIn(t.substring((m.range.first - 12).coerceAtLeast(0), m.range.first))
    }

    private fun findCode(t: String): String? {
        leadingCode.find(t)?.let { return it.groupValues[1] }
        for (m in codeWord.findAll(t)) {
            val after = t.substring(m.range.last + 1, (m.range.last + 21).coerceAtMost(t.length))
            if (notOtpAfterCode.containsMatchIn(after)) continue
            val from = (m.range.first - 40).coerceAtLeast(0)
            val to = (m.range.last + 60).coerceAtMost(t.length)
            val window = t.substring(from, to)
            val best = digitCode.findAll(window)
                .filterNot { d -> cardHint.containsMatchIn(window.substring(0, d.range.first).takeLast(10)) }
                .minByOrNull { d -> kotlin.math.abs(from + d.range.first - m.range.first) }
            if (best != null) return best.value.filter { it.isDigit() }
        }
        return null
    }

    /** Домен ссылки без схемы, www и пути: «https://s.sber.ru/x» → «s.sber.ru». */
    fun host(link: String) = link.lowercase().removePrefix("https://").removePrefix("http://").removePrefix("www.")
        .substringBefore('/').substringBefore('?').trimEnd('.', ',', ')', ':', ';')

    private fun risks(t: String, s: SenderInfo, cls: MsgClass): List<Risk> {
        val out = ArrayList<Risk>()
        val knownBank = s.isBank && s.lookalikeOf == null
        val claimsBank = bankClaim.containsMatchIn(t)
        // Служба доставки карт пишет «на встречу с … банком»: это не подделка банка, но и не сам банк.
        val courier = s.org?.cardDelivery == true && s.lookalikeOf == null
        val impostor = s.lookalikeOf != null || (!knownBank && !courier && s.contactName == null && claimsBank)

        s.lookalikeOf?.let {
            out += Risk(RiskLevel.DANGER, "Имя отправителя похоже на «$it», но не совпадает с настоящим. Так выглядит подделка.")
        }
        if (codeReq.containsMatchIn(t)) out += if (knownBank)
            Risk(RiskLevel.WARN, "В сообщении сказано, что код можно назвать. Называйте его, только если сами звонили в банк.")
        else Risk(RiskLevel.DANGER, "Просят сообщить код или данные карты. Банки этого никогда не просят.")
        // «Срочно пройдите в укрытие» от РСЧС — не давление мошенников.
        if (cls != MsgClass.ALERT && pressure.containsMatchIn(t)) out += Risk(RiskLevel.DANGER, "Похоже на схему мошенников: «безопасный счёт», «служба безопасности», срочность.")
        if (appInstall.containsMatchIn(t) && !knownBank) out += Risk(RiskLevel.DANGER, "Просят установить приложение по ссылке. Банковские приложения ставят только из магазина приложений.")

        if (callVerb.containsMatchIn(t)) phoneRx.find(t)?.let { m ->
            val digits = m.value.filter(Char::isDigit).let { if (it.startsWith("8")) "7" + it.drop(1) else it }
            fun norm(p: String) = p.filter(Char::isDigit).let { if (it.startsWith("8")) "7" + it.drop(1) else it }
            val official = s.official?.let { o -> (o.phones + o.callsFrom).any { p -> norm(p) == digits } } == true ||
                (courier && s.org!!.phones.any { norm(it) == digits })
            if (!official) out += when {
                courier -> Risk(RiskLevel.WARN, "Номер представителя службы доставки карт. Встречу сверьте в приложении банка или по номеру с карты. Коды из SMS представителю не называйте.")
                else -> Risk(if (knownBank) RiskLevel.WARN else RiskLevel.DANGER, "Просят позвонить по номеру из сообщения. Не звоните по номерам из SMS.")
            }
        }

        for (m in linkRx.findAll(t)) {
            val host = host(m.value)
            val base = host.split('.').takeLast(2).joinToString(".")
            val risk = when {
                base in shorteners || host in shorteners -> Risk(if (impostor) RiskLevel.DANGER else RiskLevel.WARN, "Короткая ссылка $host скрывает настоящий адрес.")
                impostor -> Risk(RiskLevel.DANGER, "Ссылка $host в сообщении, похожем на подделку банка.")
                knownBank && s.official != null && s.official.domains.isNotEmpty() && !s.official.ownsDomain(host) ->
                    Risk(RiskLevel.WARN, "Ссылка ведёт не на сайт банка: $host.")
                s.kind == Senders.Kind.PHONE && s.contactName == null -> Risk(RiskLevel.WARN, "Ссылка от незнакомого номера: $host. Не вводите там данные карты и коды.")
                else -> null
            }
            if (risk != null) { out += risk; break }
        }
        if (impostor && s.lookalikeOf == null && (out.isNotEmpty() || cls == MsgClass.SECURITY)) {
            out.add(0, Risk(RiskLevel.DANGER, "Пишут от имени банка, но отправитель не из реестра банков."))
        }
        return out
    }
}
