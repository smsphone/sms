package app.phoneapps.sms.demo

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Telephony.Sms
import android.widget.Toast
import app.phoneapps.sms.data.ContactHit
import app.phoneapps.sms.data.ContactName
import app.phoneapps.sms.data.Msg
import app.phoneapps.sms.smart.HiddenContactNumber
import app.phoneapps.sms.smart.NumberInfo
import app.phoneapps.sms.smart.NumberNote
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Демо-сборка (BuildConfig.DEMO): вместо SMS, контактов и сведений от «Телефона» — вымышленные DemoData (без имён).
 * Ничего не читается из системных хранилищ и не пишется в них; отправка показывает «Демо-режим».
 * Прочитанное и удалённое помнится только до перезапуска приложения.
 */
object Demo {
    const val TEXT = "Демо-режим"

    /** Время «сейчас» для всех демо-дат: одно на запуск, чтобы список не прыгал. */
    private val base = System.currentTimeMillis()
    private val read = ConcurrentHashMap.newKeySet<Long>()
    private val deleted = ConcurrentHashMap.newKeySet<Long>()

    fun toast(ctx: Context) {
        val app = ctx.applicationContext
        Handler(Looper.getMainLooper()).post { Toast.makeText(app, TEXT, Toast.LENGTH_SHORT).show() }
    }

    private fun id(thread: Long, i: Int) = thread * 100 + i

    /** Все сообщения, новые первыми (как запрос к провайдеру SMS с сортировкой по дате). */
    fun messages(): List<Msg> = DemoData.threads.flatMap { t ->
        t.messages.mapIndexed { i, m ->
            val id = id(t.id, i)
            Msg(
                id = id, threadId = t.id, address = t.address, body = m.text,
                date = base - m.minutesAgo * 60_000L,
                type = if (m.incoming) Sms.MESSAGE_TYPE_INBOX else Sms.MESSAGE_TYPE_SENT,
                read = !m.incoming || m.read || id in read, subId = -1,
            )
        }
    }.filter { it.id !in deleted }.sortedByDescending { it.date }

    fun markRead(threadId: Long) {
        DemoData.threads.firstOrNull { it.id == threadId }?.messages?.indices?.forEach { read += id(threadId, it) }
    }

    fun deleteMessage(id: Long) { deleted += id }

    fun deleteThread(threadId: Long) {
        DemoData.threads.firstOrNull { it.id == threadId }?.messages?.indices?.forEach { deleted += id(threadId, it) }
    }

    /** Диалог по адресу; для нового адреса — свой номер вне диапазона демо-диалогов (в провайдер не пишется). */
    fun threadIdFor(address: String): Long {
        val k = DemoData.key(address).ifEmpty { address.lowercase() }
        DemoData.threads.firstOrNull { DemoData.key(it.address).ifEmpty { it.address.lowercase() } == k }?.let { return it.id }
        return 1000L + abs(k.hashCode() % 100_000)
    }

    fun contact(address: String): ContactName? = DemoData.contact(address)?.let { ContactName(it.name, it.hidden) }

    fun search(query: String, limit: Int): List<ContactHit> {
        val q = query.trim().lowercase()
        val qd = q.filter(Char::isDigit)
        return DemoData.contacts
            .filter { c -> q.isEmpty() || c.name.lowercase().contains(q) || (qd.isNotEmpty() && c.number.filter(Char::isDigit).contains(qd)) }
            .sortedWith(compareBy(java.text.Collator.getInstance(java.util.Locale("ru"))) { it.name })
            .take(limit)
            .map { ContactHit(it.name, it.number, "Мобильный") }
    }

    /** То, что для этого номера вернул бы провайдер «Телефона»: вывод по базам и скрытый контакт (имён из Telegram в демо нет). */
    fun numberNote(address: String): NumberNote? {
        DemoData.contact(address)?.let { c ->
            return if (c.hidden) NumberNote(c.name, NumberInfo.SOURCE_HIDDEN, NumberInfo.LEVEL_CONTACT, null) else null
        }
        val f = DemoData.facts(address) ?: return null
        val level = when { f.spam -> "SPAM"; f.suspicious -> "SUSPICIOUS"; else -> null }
        val note = when {
            f.spam -> "Спам: ${f.complaints} жалоб" + (f.category?.let { ", $it" } ?: "")
            f.suspicious -> "Есть жалобы" + (f.category?.let { ": $it" } ?: "")
            else -> null
        }
        return NumberNote(null, null, level, note)
    }

    fun hiddenContacts(): List<HiddenContactNumber> =
        DemoData.contacts.filter { it.hidden }.map { HiddenContactNumber(it.name, it.number, "Мобильный") }
}
