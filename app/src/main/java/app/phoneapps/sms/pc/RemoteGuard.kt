package app.phoneapps.sms.pc

import org.json.JSONObject

/**
 * Проверки команд с ПК (send, call) до выполнения. Без Android: проверяется юнит-тестом.
 * Что «опасно» (нужно подтверждение на телефоне): короткие номера и буквенные имена, номера и имена банков,
 * экстренные номера, а также любая SMS сверх 20 за час без подтверждения.
 */
object RemoteGuard {
    const val MAX_ADDRESS = 40
    const val MAX_TEXT = 2000
    /** Сколько SMS с ПК в час уходит без подтверждения. */
    const val HOURLY = 20
    const val HOUR = 3600_000L
    /** Команда send/call старше этого не выполняется; столько же живёт запрос подтверждения. */
    const val MAX_AGE = 10 * 60_000L

    private val PLAIN = Regex("^\\+?\\d{7,15}$")
    private val SEPARATORS = Regex("[\\s()\\-]")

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

    /** Отправки без подтверждения за последний час (старые и «из будущего» отбрасываются). */
    fun recent(times: List<Long>, now: Long): List<Long> = times.filter { now - it in 0 until HOUR }

    fun overLimit(times: List<Long>, now: Long): Boolean = recent(times, now).size >= HOURLY

    /** Последние 10 цифр номера: так «8 800…», «+7 800…» и «7800…» совпадают. Меньше 10 цифр — как есть. */
    fun digitsKey(address: String): String = address.filter { it.isDigit() }.let { if (it.length > 10) it.takeLast(10) else it }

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
     */
    fun sendReason(address: String, bank: Boolean, emergency: Boolean, bankPhones: Set<String>, sentTimes: List<Long>, now: Long): String? = when {
        emergency -> "экстренный номер"
        !plainNumber(address) -> "короткий номер или буквенное имя"
        bank || digitsKey(address) in bankPhones -> "номер банка"
        overLimit(sentTimes, now) -> "больше $HOURLY SMS с ПК за час"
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
