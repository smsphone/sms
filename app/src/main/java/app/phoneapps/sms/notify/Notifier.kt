package app.phoneapps.sms.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Telephony.Sms
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import app.phoneapps.sms.Graph
import app.phoneapps.sms.MainActivity
import app.phoneapps.sms.R
import app.phoneapps.sms.data.AppSettings
import app.phoneapps.sms.receive.NotificationActionReceiver
import app.phoneapps.sms.smart.MsgClass
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Verdict

object Notifier {
    const val CH_MSG = "messages"
    const val CH_SPAM = "spam"
    const val CH_MMS = "mms"
    private const val SPAM_OFFSET = 1_000_000

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(listOf(
            NotificationChannel(CH_MSG, "Сообщения", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Входящие SMS, коды и операции"
            },
            NotificationChannel(CH_SPAM, "Спам и реклама", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Только если включено в настройках приложения"
                setSound(null, null); enableVibration(false)
            },
            NotificationChannel(CH_MMS, "MMS", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "MMS пока не поддерживаются"
            },
        ))
    }

    private fun allowed(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun cancel(ctx: Context, threadId: Long) {
        NotificationManagerCompat.from(ctx).cancel(threadId.toInt())
    }

    private fun openIntent(ctx: Context, threadId: Long, address: String) = PendingIntent.getActivity(
        ctx, threadId.toInt(),
        Intent(ctx, MainActivity::class.java)
            .setAction("app.phoneapps.sms.OPEN_THREAD")
            .putExtra(NotificationActionReceiver.EXTRA_THREAD, threadId)
            .putExtra(NotificationActionReceiver.EXTRA_ADDRESS, address)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(ctx: Context, action: String, threadId: Long, req: Int, extras: Intent.() -> Unit, mutable: Boolean = false) =
        PendingIntent.getBroadcast(
            ctx, threadId.toInt() * 8 + req,
            Intent(ctx, NotificationActionReceiver::class.java).setAction(action)
                .putExtra(NotificationActionReceiver.EXTRA_THREAD, threadId).apply(extras),
            (if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE) or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Уведомление диалога: все непрочитанные несрытые сообщения в стиле переписки. */
    fun notifyThread(ctx: Context, threadId: Long, sender: SenderInfo, s: AppSettings) {
        if (!allowed(ctx)) return
        val repo = Graph.repo
        val overrides = Graph.store.overrides()
        data class Row(val id: Long, val body: String, val date: Long, val sub: Int, val v: Verdict)
        val rows = ArrayList<Row>()
        ctx.contentResolver.query(
            Sms.Inbox.CONTENT_URI, arrayOf(Sms._ID, Sms.BODY, Sms.DATE, Sms.SUBSCRIPTION_ID),
            "${Sms.THREAD_ID}=? AND ${Sms.READ}=0", arrayOf(threadId.toString()), "${Sms.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && rows.size < 8) {
                val id = c.getLong(0); val body = c.getString(1) ?: ""
                rows += Row(id, body, c.getLong(2), if (c.isNull(3)) -1 else c.getInt(3), repo.verdict(id, body, sender, s, overrides))
            }
        }
        if (rows.isEmpty()) return
        val allHidden = rows.all { it.v.hidden }
        val shown = (if (allHidden) rows else rows.filterNot { it.v.hidden }).asReversed()
        val latest = shown.last()

        val me = Person.Builder().setName("Вы").build()
        val title = buildString {
            if (shown.any { it.v.danger }) append("⚠ ")
            append(sender.display)
            if (sender.isBank && sender.contactName == null && sender.lookalikeOf == null && s.bankBadges) append(" · банк")
            // Полный технический адрес рядом с названием, если название другое.
            val tech = app.phoneapps.sms.smart.Senders.technical(sender.address)
            if (tech != sender.display) append(" · ").append(tech)
        }
        val who = Person.Builder().setName(title).setKey(sender.address).setImportant(sender.contactName != null).build()
        val style = NotificationCompat.MessagingStyle(me)
        for (r in shown) style.addMessage(r.body, r.date, who)

        val channel = if (allHidden) CH_SPAM else SenderSounds.channelFor(ctx, sender.address) ?: CH_MSG
        val b = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setStyle(style)
            .setContentIntent(openIntent(ctx, threadId, sender.address))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setWhen(latest.date)
            .setShortcutId(null)
            .setVisibility(if (s.lockScreenPreview) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(ctx, channel).setSmallIcon(R.drawable.ic_stat_msg)
                    .setContentTitle("Новое сообщение").build(),
            )
        val hint = when {
            latest.v.danger -> latest.v.risks.first().text
            latest.v.cls == MsgClass.OTP && sender.isBank -> "Никому не сообщайте код. Сотрудники банка его не спрашивают."
            else -> null
        }
        val code = latest.v.code
        val showCode = code != null && !latest.v.danger
        // Код виден сразу в заголовке уведомления, кнопка «Копировать» — первая.
        (if (showCode) "Код $code" else hint?.take(60))?.let { b.setSubText(it) }
        if (showCode && s.otpCopyAction) {
            b.addAction(0, "Копировать $code", action(ctx, NotificationActionReceiver.ACTION_COPY, threadId, 2, {
                putExtra(NotificationActionReceiver.EXTRA_CODE, code)
            }))
        }

        if (sender.canReply && !allHidden) {
            val input = RemoteInput.Builder(NotificationActionReceiver.KEY_TEXT).setLabel("Ответ").build()
            b.addAction(
                NotificationCompat.Action.Builder(0, "Ответить",
                    action(ctx, NotificationActionReceiver.ACTION_REPLY, threadId, 1, {
                        putExtra(NotificationActionReceiver.EXTRA_ADDRESS, sender.address)
                        putExtra(NotificationActionReceiver.EXTRA_SUB, latest.sub)
                    }, mutable = true))
                    .addRemoteInput(input)
                    .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                    .setShowsUserInterface(false)
                    .build(),
            )
        }
        b.addAction(
            NotificationCompat.Action.Builder(0, "Прочитано", action(ctx, NotificationActionReceiver.ACTION_READ, threadId, 3, {}))
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                .setShowsUserInterface(false).build(),
        )
        if (allHidden) b.setSilent(true)
        runCatching { NotificationManagerCompat.from(ctx).notify(threadId.toInt(), b.build()) }
    }

    /** threadId < 0 — отправитель неизвестен: касание открывает список диалогов. */
    fun notifyMms(ctx: Context, threadId: Long = -1, address: String = "") {
        if (!allowed(ctx)) return
        val open = if (threadId >= 0) openIntent(ctx, threadId, address) else PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(ctx, CH_MMS)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setContentIntent(open)
            .setContentTitle(if (address.isNotBlank()) "Пришло MMS: " + app.phoneapps.sms.smart.Senders.technical(address) else "Пришло MMS")
            .setContentText("Эта версия ещё не загружает MMS. Попросите отправителя написать SMS или временно включите другое приложение сообщений.")
            .setStyle(NotificationCompat.BigTextStyle())
            .setAutoCancel(true)
        runCatching { NotificationManagerCompat.from(ctx).notify(SPAM_OFFSET - 1, b.build()) }
    }
}
