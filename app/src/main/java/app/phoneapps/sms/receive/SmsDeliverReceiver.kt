package app.phoneapps.sms.receive

import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.provider.Telephony.Sms
import app.phoneapps.sms.Graph
import app.phoneapps.sms.notify.Notifier
import app.phoneapps.sms.smart.Alerts
import app.phoneapps.sms.smart.Blacklist
import app.phoneapps.sms.smart.Classifier
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Senders
import kotlinx.coroutines.launch

/** SMS_DELIVER приходит только приложению по умолчанию: мы обязаны сами сохранить сообщение. */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Sms.Intents.SMS_DELIVER_ACTION) return
        // Тревога РСЧС (атака БПЛА): уведомление — первым делом, прямо здесь, база и разбор — потом.
        val alerted = runCatching { alertNow(context.applicationContext, intent) }.getOrDefault(false)
        val pending = goAsync()
        Graph.scope.launch {
            // Сбой разбора не должен ронять процесс: сообщение уже в базе или придёт повторно.
            try { runCatching { handle(context.applicationContext, intent, alerted) }.onFailure { android.util.Log.w("sms", "deliver failed: " + it.javaClass.simpleName) } }
            finally { pending.finish() }
        }
    }

    private fun alertNow(ctx: Context, intent: Intent): Boolean {
        val parts = Sms.Intents.getMessagesFromIntent(intent) ?: return false
        val address = parts.firstOrNull()?.let { it.displayOriginatingAddress ?: it.originatingAddress } ?: return false
        if (!Alerts.isOfficial(address)) return false
        val body = parts.joinToString("") { it.displayMessageBody ?: "" }
        val bare = SenderInfo(address, Senders.kind(address), null, null, null, null, false, false)
        if (!Classifier.classify(body, bare).urgent) return false
        Notifier.notifyAlert(ctx, Telephony.Threads.getOrCreateThreadId(ctx, address), address, body, parts[0].timestampMillis)
        return true
    }

    private suspend fun handle(ctx: Context, intent: Intent, alerted: Boolean) {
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
        if ((alerted || threadId != Graph.openThread) && Blacklist.notifies(verdict, sender, s.notifySpam)) {
            Notifier.notifyThread(ctx, threadId, sender, s, quiet = alerted,
                late = if (verdict.urgent) Alerts.delay(sentAt, System.currentTimeMillis()) else null)
        }
        repo.requestRefresh()
        // На компьютер, если он подключён (Настройки → Компьютер) и такие SMS выбраны.
        // Чёрный список и там не напоминает о себе: в переписке на ПК такие SMS видны, если включён «Спам».
        if (Blacklist.notifies(verdict, sender, true)) app.phoneapps.sms.pc.PcEvents.sms(address, body, sentAt.takeIf { it > 0 } ?: System.currentTimeMillis(), sender, verdict)
    }
}
