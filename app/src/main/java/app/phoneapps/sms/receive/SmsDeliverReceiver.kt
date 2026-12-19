package app.phoneapps.sms.receive

import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony.Sms
import app.phoneapps.sms.Graph
import app.phoneapps.sms.notify.Notifier
import kotlinx.coroutines.launch

/** SMS_DELIVER приходит только приложению по умолчанию: мы обязаны сами сохранить сообщение. */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Sms.Intents.SMS_DELIVER_ACTION) return
        val pending = goAsync()
        Graph.scope.launch {
            // Сбой разбора не должен ронять процесс: сообщение уже в базе или придёт повторно.
            try { runCatching { handle(context.applicationContext, intent) }.onFailure { android.util.Log.w("sms", "deliver failed: " + it.javaClass.simpleName) } }
            finally { pending.finish() }
        }
    }

    private suspend fun handle(ctx: Context, intent: Intent) {
        val parts = Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (parts.isEmpty()) return
        val first = parts[0]
        val address = first.displayOriginatingAddress ?: first.originatingAddress ?: ""
        val body = parts.joinToString("") { it.displayMessageBody ?: "" }
        val sentAt = first.timestampMillis
        val subId = intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", intent.getIntExtra("subscription", -1))
        val cr = ctx.contentResolver

        // Повторная доставка той же SMS после сбоя не должна дать вторую запись и второй звук.
        val dup = cr.query(
            Sms.Inbox.CONTENT_URI, arrayOf(Sms._ID),
            "${Sms.ADDRESS}=? AND ${Sms.DATE_SENT}=? AND ${Sms.BODY}=?",
            arrayOf(address, sentAt.toString(), body), null,
        )?.use { it.count > 0 } ?: false
        if (dup) return

        val values = ContentValues().apply {
            put(Sms.ADDRESS, address); put(Sms.BODY, body)
            put(Sms.DATE, System.currentTimeMillis()); put(Sms.DATE_SENT, sentAt)
            put(Sms.READ, 0); put(Sms.SEEN, 0); put(Sms.TYPE, Sms.MESSAGE_TYPE_INBOX)
            if (subId >= 0) put(Sms.SUBSCRIPTION_ID, subId)
            put(Sms.PROTOCOL, first.protocolIdentifier)
            first.serviceCenterAddress?.let { put(Sms.SERVICE_CENTER, it) }
        }
        val uri = cr.insert(Sms.Inbox.CONTENT_URI, values) ?: return
        val id = ContentUris.parseId(uri)
        val threadId = cr.query(uri, arrayOf(Sms.THREAD_ID), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else -1L } ?: -1L

        // У нового сообщения своих отметок нет: отметка с тем же id осталась от удалённого.
        Graph.store.setOverride(id, null)
        val repo = Graph.repo
        val s = Graph.settings.current()
        val sender = repo.identify(address)
        val verdict = repo.verdict(id, body, sender, s, Graph.store.overrides())
        if (threadId != Graph.openThread && (!verdict.hidden || s.notifySpam)) {
            Notifier.notifyThread(ctx, threadId, sender, s)
        }
        repo.requestRefresh()
        // На компьютер, если он подключён (Настройки → Компьютер) и такие SMS выбраны.
        app.phoneapps.sms.pc.PcEvents.sms(address, body, sentAt.takeIf { it > 0 } ?: System.currentTimeMillis(), sender, verdict)
    }
}
