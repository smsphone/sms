package app.phoneapps.sms.smart

import android.telephony.PhoneNumberUtils

data class BankMatch(val names: List<String>) {
    val shared get() = names.size > 1
    val title get() = if (shared) "Банковский шлюз" else names.first()
}

data class Official(val bank: String, val short: List<String>, val phones: List<String>, val callsFrom: List<String>, val src: String, val domains: List<String> = emptyList(), val logo: String? = null) {
    /** Домен ссылки принадлежит банку: точное совпадение или поддомен (s.sber.ru → sber.ru). */
    fun ownsDomain(host: String) = domains.any { host == it || host.endsWith(".$it") }
}

data class SenderInfo(
    val address: String,
    val kind: Senders.Kind,
    val contactName: String?,
    val bank: BankMatch?,
    val official: Official?,
    val lookalikeOf: String?,
    val userTrusted: Boolean,
    val allSpam: Boolean,
    /** Известная организация по буквенному имени (логотип и название), не банк. */
    val org: Org? = null,
    /** Для номеров не из контактов: название / имя из Telegram, вывод по базам, оператор (от «Телефона»). */
    val number: NumberNote? = null,
    /** Имя взято из скрытого контакта «Телефона» (его нет в книге телефона). Ведёт себя как контакт. */
    val hiddenContact: Boolean = false,
) {
    val isSpamNumber get() = number?.level == "SPAM"
    val isBank get() = bank != null || userTrusted
    val canReply get() = kind == Senders.Kind.PHONE || kind == Senders.Kind.SHORT
    val display: String
        get() = contactName ?: bank?.title ?: org?.name ?: number?.name ?: when (kind) {
            Senders.Kind.PHONE -> Senders.pretty(address)
            Senders.Kind.UNKNOWN -> "Неизвестный отправитель"
            else -> address
        }
}

object Senders {
    enum class Kind { PHONE, SHORT, ALPHA, UNKNOWN }

    fun kind(a: String): Kind {
        val t = a.trim()
        if (t.isEmpty()) return Kind.UNKNOWN
        val digits = t.count { it.isDigit() }
        val phoneChars = t.all { it.isDigit() || it in "+-() ." }
        return when {
            phoneChars && digits in 1..6 -> Kind.SHORT
            phoneChars && digits > 6 -> Kind.PHONE
            else -> Kind.ALPHA
        }
    }

    /** Ключ сравнения имён: регистр и разделители не важны («Alfa-Bank» == «alfabank»). */
    fun key(a: String) = a.trim().lowercase().filter { it.isLetterOrDigit() }

    /** Ключ для правил пользователя: у телефонов последние 10 цифр. */
    fun prefKey(a: String) = if (kind(a) == Kind.PHONE) a.filter { it.isDigit() }.takeLast(10) else key(a)

    /** «Скелет» имени: похожие символы сводятся к одному (0/о/О, кириллица/латиница). */
    fun skeleton(a: String): String {
        val sb = StringBuilder()
        for (ch in key(a)) sb.append(
            when (ch) {
                '0', 'о', 'o' -> 'o'
                '1', 'l', 'i', 'і', 'ӏ' -> 'l'
                'а' -> 'a'; 'в' -> 'b'; 'е', 'ё' -> 'e'; 'к' -> 'k'; 'м' -> 'm'; 'н' -> 'h'
                'р' -> 'p'; 'с' -> 'c'; 'т' -> 't'; 'у' -> 'y'; 'х' -> 'x'; 'з' -> '3'
                '5' -> 's'; '8' -> 'b'
                else -> ch
            },
        )
        return sb.toString()
    }

    fun pretty(a: String): String = runCatching { PhoneNumberUtils.formatNumber(a, "RU") }.getOrNull() ?: a

    /** Номер в международном виде (+79991234567) или null, если это не телефон. */
    fun e164(a: String): String? = if (kind(a) != Kind.PHONE) null else runCatching { PhoneNumberUtils.formatNumberToE164(a, "RU") }.getOrNull()

    fun kindLabel(k: Kind) = when (k) {
        Kind.PHONE -> "телефонный номер"
        Kind.SHORT -> "короткий номер"
        Kind.ALPHA -> "буквенное имя"
        Kind.UNKNOWN -> "номер скрыт"
    }

    /** Технический адрес рядом с названием: «900», «SBERBANK», «+7 999 123-45-67». */
    fun technical(a: String): String = when (kind(a)) {
        Kind.PHONE -> pretty(a)
        Kind.UNKNOWN -> "номер скрыт"
        else -> a.trim()
    }
}
