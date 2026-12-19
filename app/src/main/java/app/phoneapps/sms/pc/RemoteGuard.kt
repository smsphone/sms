package app.phoneapps.sms.pc

import org.json.JSONObject

/**
 * Проверки команд с ПК (send, call, delete) до выполнения. Без Android: проверяется юнит-тестом.
 * Адрес с ПК — только номер телефона (цифры Unicode сначала переводятся в ASCII). Что «опасно» (нужно подтверждение
 * на телефоне): короткие номера, номера банков, экстренные и не российские номера, SMS длиннее 3 частей, а также
 * части SMS сверх 20 за час или 60 за сутки без подтверждения. Удаление с ПК: весь чат, больше 20 сообщений за раз,
 * свежие коды и SMS банков — тоже только с подтверждением.
 */
object RemoteGuard {
    const val MAX_ADDRESS = 40
    const val MAX_TEXT = 2000
    /** Сколько частей SMS с ПК уходит без подтверждения: в одной SMS, за час и за сутки. */
    const val MAX_PARTS = 3
    const val HOURLY = 20
    const val DAILY = 60
    const val HOUR = 3600_000L
    const val DAY = 24 * HOUR
    /** Удаление с ПК больше стольких сообщений за раз — только с подтверждением. */
    const val MAX_DELETE = 20
    /** Код или SMS банка моложе этого с ПК удаляется только с подтверждением, «прочитано» — с заметным уведомлением. */
    const val FRESH = 15 * 60_000L
    /** Сколько запросов подтверждения может ждать ответа одновременно. */
    const val MAX_PENDING = 3
    const val NOT_PHONE = "Адрес должен быть номером телефона"
    /** Команда send/call старше этого не выполняется; столько же живёт запрос подтверждения. */
    const val MAX_AGE = 10 * 60_000L

    private val PLAIN = Regex("^\\+?[0-9]{7,15}$")
    /** Адрес с ПК: только цифры, «+» в начале, пробелы, скобки и дефисы. */
    private val PHONE = Regex("^\\+?[0-9 ()\\-]{3,20}$")
    private val SEPARATORS = Regex("[\\s()\\-]")

    /** Любые цифры Unicode (арабские, полноширинные и т. п.) — в ASCII 0–9; остальное как есть. */
    fun ascii(address: String): String = buildString {
        address.codePoints().forEach { cp -> Character.digit(cp, 10).let { d -> if (d >= 0) append('0' + d) else appendCodePoint(cp) } }
    }

    /** Адрес с ПК похож на номер телефона (после ascii): `^\+?[0-9 ()\-]{3,20}$`. Буквенные имена с ПК не принимаются. */
    fun phoneAddress(address: String): Boolean = PHONE.matches(address)

    /** Российский номер: +7, 7 или 8 и ещё 10 цифр. */
    fun russian(address: String): Boolean {
        val d = digits(address)
        return d.length == 11 && (d[0] == '7' || (d[0] == '8' && !clean(address).startsWith("+")))
    }

    private fun digits(address: String) = address.filter { it in '0'..'9' }

    /** Номер без пробелов, скобок и дефисов. */
    fun clean(address: String): String = address.replace(SEPARATORS, "")

    /** Обычный телефонный номер (7–15 цифр, можно с «+»), а не короткий номер и не буквенное имя. */
    fun plainNumber(address: String): Boolean = PLAIN.matches(clean(address))

    /** null — можно отправлять, иначе текст отказа для страницы. */
    fun checkSend(address: String, text: String): String? = when {
        address.isBlank() || text.isBlank() -> "Пустой номер или текст"
        address.length > MAX_ADDRESS -> "Слишком длинный номер"
        text.length > MAX_TEXT -> "Слишком длинный текст"
        else -> null
    }

    /** Команда создана на сервере больше 10 минут назад (created — мс с эпохи; 0 — время неизвестно). */
    fun stale(created: Long, now: Long): Boolean = created > 0 && now - created > MAX_AGE

    /** Части SMS, ушедшие без подтверждения за последний час (старые и «из будущего» отбрасываются). Одна запись — одна часть. */
    fun recent(times: List<Long>, now: Long): List<Long> = times.filter { now - it in 0 until HOUR }

    /** То же за последние сутки. */
    fun recentDay(times: List<Long>, now: Long): List<Long> = times.filter { now - it in 0 until DAY }

    /** Ещё parts частей за час — больше HOURLY. */
    fun overLimit(times: List<Long>, now: Long, parts: Int = 1): Boolean = recent(times, now).size + parts > HOURLY

    /** Ещё parts частей за сутки — больше DAILY. */
    fun overDaily(times: List<Long>, now: Long, parts: Int = 1): Boolean = recentDay(times, now).size + parts > DAILY

    /** Последние 10 цифр номера: так «8 800…», «+7 800…» и «7800…» совпадают. Меньше 10 цифр — как есть. */
    fun digitsKey(address: String): String = digits(address).let { if (it.length > 10) it.takeLast(10) else it }

    /** Официальные номера банков из assets/bank_official.json (поля phones и callsFrom). */
    fun bankPhones(officialJson: String): Set<String> {
        val out = HashSet<String>()
        val banks = JSONObject(officialJson).optJSONArray("banks") ?: return out
        for (i in 0 until banks.length()) {
            val b = banks.optJSONObject(i) ?: continue
            for (f in listOf("phones", "callsFrom")) {
                val a = b.optJSONArray(f) ?: continue
                for (j in 0 until a.length()) digitsKey(a.optString(j)).takeIf { it.length >= 7 }?.let { out += it }
            }
        }
        return out
    }

    /**
     * Почему отправка с ПК требует подтверждения; null — подтверждение не нужно.
     * bank — адрес совпал с реестром банков, похож на банк или помечен пользователем как «мой банк».
     * parts — на сколько частей SMS делится текст; sentTimes — по записи на каждую часть, ушедшую без подтверждения.
     */
    fun sendReason(address: String, bank: Boolean, emergency: Boolean, bankPhones: Set<String>, sentTimes: List<Long>, now: Long,
                   parts: Int = 1): String? = when {
        emergency -> "экстренный номер"
        !plainNumber(address) -> "короткий номер или буквенное имя"
        bank || digitsKey(address) in bankPhones -> "номер банка"
        !russian(address) -> "номер не российский"
        parts > MAX_PARTS -> "длинное SMS, больше $MAX_PARTS частей"
        overLimit(sentTimes, now, parts) -> "больше $HOURLY частей SMS с ПК за час"
        overDaily(sentTimes, now, parts) -> "больше $DAILY частей SMS с ПК за сутки"
        else -> null
    }

    /** Почему удаление с ПК требует подтверждения; null — можно сразу. fresh — среди сообщений есть код или SMS банка моложе FRESH. */
    fun deleteReason(wholeThread: Boolean, count: Int, fresh: Boolean): String? = when {
        wholeThread -> "удаление всего чата"
        count > MAX_DELETE -> "больше $MAX_DELETE сообщений за раз"
        fresh -> "среди них код или SMS банка за последние 15 минут"
        else -> null
    }

    /** Начало текста для уведомления: одной строкой, не длиннее n символов. */
    fun preview(text: String, n: Int = 80): String {
        val t = text.replace(Regex("\\s+"), " ").trim()
        return if (t.length <= n) t else t.take(n - 1).trimEnd() + "…"
    }

    /** «1 сообщение», «3 сообщения», «5 сообщений». */
    fun messages(n: Int): String {
        val m10 = n % 10; val m100 = n % 100
        val word = when {
            m10 == 1 && m100 != 11 -> "сообщение"
            m10 in 2..4 && m100 !in 12..14 -> "сообщения"
            else -> "сообщений"
        }
        return "$n $word"
    }
}
