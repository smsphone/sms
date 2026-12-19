package app.phoneapps.sms.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object Fmt {
    private val ru = Locale.forLanguageTag("ru")
    private val time = DateTimeFormatter.ofPattern("HH:mm", ru)
    private val dayMonth = DateTimeFormatter.ofPattern("d MMM", ru)
    private val full = DateTimeFormatter.ofPattern("dd.MM.yy", ru)
    private val dayHeader = DateTimeFormatter.ofPattern("d MMMM, EEEE", ru)
    private val dayHeaderYear = DateTimeFormatter.ofPattern("d MMMM yyyy", ru)

    private fun zdt(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())

    fun time(ms: Long): String = time.format(zdt(ms))

    fun short(ms: Long): String {
        val z = zdt(ms); val today = LocalDate.now()
        return when {
            z.toLocalDate() == today -> time.format(z)
            z.toLocalDate() == today.minusDays(1) -> "вчера"
            z.year == today.year -> dayMonth.format(z).trimEnd('.')
            else -> full.format(z)
        }
    }

    fun day(ms: Long): String {
        val d = zdt(ms).toLocalDate(); val today = LocalDate.now()
        return when (d) {
            today -> "Сегодня"
            today.minusDays(1) -> "Вчера"
            else -> if (d.year == today.year) dayHeader.format(d) else dayHeaderYear.format(d)
        }
    }

    fun sameDay(a: Long, b: Long) = zdt(a).toLocalDate() == zdt(b).toLocalDate()
}
