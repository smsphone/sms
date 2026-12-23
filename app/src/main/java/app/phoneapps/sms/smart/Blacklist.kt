package app.phoneapps.sms.smart

/**
 * Чёрный список: отправители с правилом allSpam (таблица senders в LocalStore, ключ — Senders.prefKey).
 * Их SMS и MMS лежат в отдельной папке и не удаляются. Оповещения РСЧС и МЧС список не прячет (см. SmsRepository.verdict).
 */
object Blacklist {
    /** Ключ для введённого номера, короткого номера или буквенного имени; null — такого отправителя добавить нельзя. */
    fun key(input: String): String? {
        val t = input.trim()
        if (Alerts.isOfficial(t)) return null
        val k = Senders.prefKey(t)
        return when (Senders.kind(t)) {
            Senders.Kind.PHONE -> k.takeIf { t.count(Char::isDigit) <= 15 }
            Senders.Kind.SHORT -> k
            Senders.Kind.ALPHA -> k.takeIf { it.length >= 2 }
            Senders.Kind.UNKNOWN -> null
        }
    }

    /** Адрес для показа, когда переписки с этим отправителем нет: в ключе от номера остались только последние 10 цифр. */
    fun address(key: String): String =
        if (key.length == 10 && key.all(Char::isDigit) && key[0] in "3489") "+7$key" else key

    /** Уведомлять ли о сообщении. Настройка «Уведомлять о спаме» на чёрный список не действует. */
    fun notifies(v: Verdict, sender: SenderInfo?, notifySpam: Boolean): Boolean =
        !v.hidden || (notifySpam && sender?.allSpam != true)
}
