package app.phoneapps.sms.smart

/**
 * Экстренные оповещения РСЧС и МЧС (атака БПЛА, ракетная опасность, стихия): их нельзя прятать и нельзя откладывать.
 * Имя отправителя можно подделать, поэтому предупреждения о ссылках и «перезвоните» действуют и здесь,
 * а сообщение с опасным признаком остаётся видимым, но сигналом тревоги не считается (см. Verdict.urgent).
 */
object Alerts {
    /** РСЧС — единая система предупреждения, от неё SMS рассылает МЧС. Только точное имя: «RSCHS-BONUS» — не оно. */
    private val SENDERS = setOf("rschs", "рсчс", "mchs", "мчс", "mchsrf", "mchsrossii", "мчсроссии")

    fun isOfficial(address: String): Boolean = Senders.kind(address) == Senders.Kind.ALPHA && Senders.key(address) in SENDERS

    private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)
    private const val THREAT = "(бпла|беспилотн|дрон|ракет|обстрел|авиаудар|атак)"
    /** «Опасность атаки БПЛА», «угроза удара беспилотников», «ракетная опасность», «воздушная тревога». */
    private val danger = rx("((опасност|угроз)\\S*[^.!?\\n]{0,40}$THREAT|$THREAT\\S*\\s+(опасност|угроз)|воздушн\\S*\\s+тревог|сигнал\\S*\\s+[«\"]?внимание всем)")
    /** Что делать прямо сейчас — у самой РСЧС этого достаточно. */
    private val takeCover = rx("(не подходите к окнам|укрыти|укройтесь|эвакуац|эвакуируй)")
    private val allClear = rx("(отбой|отменен|отменён|миновала|снят[аоы]?(?![\\p{L}])|завершен|завершён)")

    /** Угроза прямо сейчас; «Отбой опасности атаки БПЛА» — нет. */
    fun isThreat(text: String): Boolean = danger.containsMatchIn(text) && !allClear.containsMatchIn(text)

    fun isUrgent(text: String): Boolean = (danger.containsMatchIn(text) || takeCover.containsMatchIn(text)) && !allClear.containsMatchIn(text)

    /** «28 мин», «1 ч 5 мин»: сколько SMS шло от сети до телефона; null — без заметной задержки (или часы врут). */
    fun delay(sentAt: Long, now: Long): String? {
        val min = (now - sentAt) / 60_000
        return when {
            sentAt <= 0 || min < 2 || min > 7 * 24 * 60 -> null
            min < 60 -> "$min мин"
            min % 60 == 0L -> "${min / 60} ч"
            else -> "${min / 60} ч ${min % 60} мин"
        }
    }
}
