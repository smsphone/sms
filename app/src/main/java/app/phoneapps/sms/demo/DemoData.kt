package app.phoneapps.sms.demo

/**
 * Вымышленные данные демо-сборки (buildType demo, BuildConfig.DEMO): только для снимков экрана в README.
 * Никаких имён: ни людей, ни организаций, ни городов. Контакт показывается своим номером.
 * Номера только из вымышленного диапазона +7 000 000-xx-xx (план нумерации не знает ни оператора, ни региона),
 * короткие номера 0000–0003 не входят в реестры банков и организаций, ссылки ведут на зарезервированный домен .invalid.
 * Тексты — заглушки; содержательны только код подтверждения, мошенническая SMS и реклама: на них видны функции.
 * Файл одинаковый в «Телефоне» и «Сообщениях» (отличается только package). В release не используется.
 */
object DemoData {
    data class Contact(
        val id: Long,
        val number: String,
        val favorite: Boolean = false,
        /** Скрытый контакт «Телефона»: хранится только в звонилке (id отрицательный). */
        val hidden: Boolean = false,
    ) {
        /** Имени нет: в списках и карточке виден номер. */
        val name get() = pretty(number)
    }

    enum class CallType { INCOMING, OUTGOING, MISSED }

    data class Call(
        val number: String,
        val type: CallType,
        val minutesAgo: Int,
        val durationSec: Int = 0,
        /** Пропущенный, который ещё не смотрели. */
        val new: Boolean = false,
        /** Прозвонил без звука (правило «Тихих»); reason — почему. */
        val silenced: String? = null,
    )

    data class Sms(val text: String, val minutesAgo: Int, val incoming: Boolean, val read: Boolean = true)

    data class Thread(val id: Long, val address: String, val messages: List<Sms>)

    /** Сведения о незнакомом номере, которые в жизни дают офлайн-базы (жалобы и оценки). */
    data class NumberFacts(
        val number: String,
        val complaints: Int = 0,
        val praises: Int = 0,
        val category: String? = null,
        val source: String = "F02",
    ) {
        val spam get() = complaints >= 5 && complaints >= 3 * praises
        val suspicious get() = !spam && complaints > praises && complaints >= 2
    }

    const val C1 = "+70000000101"
    const val C2 = "+70000000102"
    const val C3 = "+70000000103"
    const val C4 = "+70000000104"
    const val C5 = "+70000000105"
    /** Незнакомый номер без сведений. */
    const val STRANGER = "+70000000505"
    /** Мошенник: много жалоб в базе, SMS «карта заблокирована». */
    const val FRAUD = "+70000001313"
    /** Есть жалобы (навязчивые опросы). */
    const val SURVEY = "+70000002424"
    /** Короткие номера вне реестров: код подтверждения, код получения, реклама. */
    const val CODE_SHORT = "0000"
    const val DELIVERY_SHORT = "0001"
    const val ADS_SHORT = "0003"

    val contacts = listOf(
        Contact(1001, C1, favorite = true),
        Contact(1002, C2, favorite = true),
        Contact(1003, C3),
        Contact(-1004, C4, hidden = true),
        Contact(1005, C5),
    )

    val numbers = listOf(
        NumberFacts(FRAUD, complaints = 37, praises = 1, category = "Мошенники"),
        NumberFacts(SURVEY, complaints = 4, praises = 1, category = "Опросы", source = "F04"),
    )

    /** Журнал звонков за последние двое суток, от новых к старым. Пустой номер — номер скрыт. */
    val calls = listOf(
        Call(C1, CallType.INCOMING, 25, 192),
        Call(FRAUD, CallType.MISSED, 70, silenced = "Незнакомый номер"),
        Call(C2, CallType.OUTGOING, 125, 48),
        Call(C3, CallType.MISSED, 250, new = true),
        Call(STRANGER, CallType.INCOMING, 320, 35),
        Call(C5, CallType.OUTGOING, 1180, 312),
        Call(C5, CallType.OUTGOING, 1260, 0),
        Call(C4, CallType.INCOMING, 1430, 95),
        Call(SURVEY, CallType.MISSED, 1590),
        Call(C1, CallType.OUTGOING, 1710, 421),
        Call("", CallType.MISSED, 2050, silenced = "Номер скрыт"),
    )

    val threads = listOf(
        Thread(1, CODE_SHORT, listOf(
            Sms("Код подтверждения: 000000", 12, true, read = false),
        )),
        Thread(2, C1, listOf(
            Sms("Текст сообщения", 1450, true),
            Sms("Ответ", 1440, false),
            Sms("Ещё одно сообщение", 1435, true),
            Sms("Ответ", 1430, false),
            Sms("Новое сообщение", 30, true, read = false),
        )),
        Thread(3, FRAUD, listOf(
            Sms("Ваша карта заблокирована, перейдите по ссылке https://example.invalid/x", 75, true, read = false),
        )),
        Thread(4, DELIVERY_SHORT, listOf(
            Sms("Текст уведомления", 1900, true),
            Sms("Код получения: 0000", 140, true),
        )),
        Thread(5, C2, listOf(
            Sms("Текст сообщения", 200, false),
            Sms("Ответ", 185, true),
            Sms("Ещё одно сообщение", 180, false),
        )),
        Thread(6, C3, listOf(
            Sms("Текст сообщения", 2400, true),
            Sms("Ответ", 2390, false),
            Sms("Ещё одно сообщение", 245, false),
        )),
        Thread(7, C4, listOf(
            Sms("Текст сообщения", 1500, true),
            Sms("Ответ", 1495, false),
        )),
        // Реклама: фильтр уберёт её в «Спам и реклама».
        Thread(8, ADS_SHORT, listOf(
            Sms("Скидки только сегодня! Реклама", 900, true),
        )),
    )

    /** Последние 10 цифр: так номера сравниваются во всех экранах. */
    fun key(number: String) = number.filter(Char::isDigit).takeLast(10)

    /** «+70000000101» → «+7 000 000-01-01». */
    fun pretty(number: String): String {
        val d = number.filter(Char::isDigit)
        if (d.length != 11) return number
        return "+${d[0]} ${d.substring(1, 4)} ${d.substring(4, 7)}-${d.substring(7, 9)}-${d.substring(9, 11)}"
    }

    fun contact(number: String): Contact? {
        val k = key(number)
        if (k.length < 10) return null
        return contacts.firstOrNull { key(it.number) == k }
    }

    fun facts(number: String): NumberFacts? {
        val k = key(number)
        if (k.length < 10) return null
        return numbers.firstOrNull { key(it.number) == k }
    }
}
