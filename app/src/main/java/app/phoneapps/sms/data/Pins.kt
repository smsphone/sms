package app.phoneapps.sms.data

import app.phoneapps.sms.smart.Senders

/** Закреплённые чаты: ключи отправителей (Senders.prefKey) в порядке закрепления. Групповые MMS-чаты не закрепляются: у них нет своего адреса. */
object Pins {
    fun toggle(pinned: List<String>, key: String): List<String> = if (key.isBlank()) pinned else if (key in pinned) pinned - key else pinned + key

    fun canPin(c: Conversation) = c.title == null && c.address.isNotBlank()
    fun isPinned(c: Conversation, pinned: List<String>) = canPin(c) && Senders.prefKey(c.address) in pinned

    /** Закреплённые — вверху в порядке закрепления, остальные — как были (по времени). */
    fun sort(list: List<Conversation>, pinned: List<String>): List<Conversation> {
        if (pinned.isEmpty()) return list
        val place = pinned.withIndex().associate { (i, k) -> k to i }
        val (top, rest) = list.partition { isPinned(it, pinned) }
        return top.sortedBy { place[Senders.prefKey(it.address)] } + rest
    }
}
