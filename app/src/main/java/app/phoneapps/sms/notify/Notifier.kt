package app.phoneapps.sms.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Telephony.Sms
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import app.phoneapps.sms.Graph
import app.phoneapps.sms.MainActivity
import app.phoneapps.sms.R
import app.phoneapps.sms.data.AppSettings
import app.phoneapps.sms.data.MmsReader
import app.phoneapps.sms.smart.Senders
import app.phoneapps.sms.ui.MmsMedia
import app.phoneapps.sms.receive.NotificationActionReceiver
import app.phoneapps.sms.smart.MsgClass
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Verdict
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

object Notifier {
    const val CH_MSG = "messages"
    const val CH_SPAM = "spam"
    const val CH_MMS = "mms"
    /** Угроза прямо сейчас от РСЧС и МЧС. */
    const val CH_ALERT = "alert"
    /** Подтверждение отправки SMS, звонка и удаления с ПК; заметные предупреждения о действиях с ПК. */
    const val CH_PC_ASK = "pc_ask"
    /** Что сделано с ПК: отправлено, удалено. */
    const val CH_PC_INFO = "pc_info"
    /** Секрет установки в уведомлениях приложения: только с ним открытие диалога отмечает его прочитанным. */
    const val EXTRA_OPEN_TOKEN = "open_token"
    private const val SPAM_OFFSET = 1_000_000

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(listOf(
            NotificationChannel(CH_MSG, "Сообщения", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Входящие SMS, коды и операции"
            },
            NotificationChannel(CH_ALERT, "Экстренные оповещения", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Атака БПЛА, ракетная опасность, «пройдите в укрытие» от РСЧС и МЧС. Чтобы звучали и в «Не беспокоить», включите это здесь"
                enableVibration(true); vibrationPattern = longArrayOf(0, 700, 250, 700, 250, 700)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            },
            NotificationChannel(CH_SPAM, "Спам и реклама", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Только если включено в настройках приложения"
                setSound(null, null); enableVibration(false)
            },
            NotificationChannel(CH_MMS, "Ошибки загрузки MMS", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Если MMS не удалось загрузить. Сами загруженные MMS приходят в канале «Сообщения»"
            },
            NotificationChannel(CH_PC_ASK, "Подтверждение действий с ПК", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Опасные SMS, звонки и удаление с ПК — только после подтверждения"
            },
            NotificationChannel(CH_PC_INFO, "Действия с ПК", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Что отправлено или удалено с компьютера"
            },
        ))
    }

    /** До Android 13 разрешения POST_NOTIFICATIONS нет, и checkSelfPermission на него всегда отвечает «нет»: спрашиваем сами уведомления. */
    private fun allowed(ctx: Context) = NotificationManagerCompat.from(ctx).areNotificationsEnabled()

    fun cancel(ctx: Context, threadId: Long) {
        NotificationManagerCompat.from(ctx).cancel(threadId.toInt())
        if (threadId >= 0) NotificationManagerCompat.from(ctx).cancel(mmsProblemId(threadId))
    }

    private fun mmsProblemId(threadId: Long) = if (threadId >= 0) SPAM_OFFSET + 1 + (threadId % 100_000).toInt() else SPAM_OFFSET - 1

    private fun openIntent(ctx: Context, threadId: Long, address: String) = PendingIntent.getActivity(
        ctx, threadId.toInt(),
        Intent(ctx, MainActivity::class.java)
            .setAction("app.phoneapps.sms.OPEN_THREAD")
            .putExtra(NotificationActionReceiver.EXTRA_THREAD, threadId)
            .putExtra(NotificationActionReceiver.EXTRA_ADDRESS, address)
            .putExtra(EXTRA_OPEN_TOKEN, openToken(ctx))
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

    /**
     * Тревога сразу из самого SMS, до базы, настроек и контактов. Зовётся в главном потоке: только быстрые вызовы.
     * Потом notifyThread(quiet = true) без звука заменит его обычным видом диалога (тот же id).
     */
    fun notifyAlert(ctx: Context, threadId: Long, address: String, body: String, sentAt: Long) {
        if (!allowed(ctx)) return
        val late = app.phoneapps.sms.smart.Alerts.delay(sentAt, System.currentTimeMillis())
        val b = NotificationCompat.Builder(ctx, CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setContentTitle(address).setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_ALARM).setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openIntent(ctx, threadId, address)).setAutoCancel(true)
        late?.let { b.setSubText("сеть доставляла $it") }
        runCatching { NotificationManagerCompat.from(ctx).notify(threadId.toInt(), b.build()) }
    }

    /**
     * Уведомление диалога: все непрочитанные несрытые сообщения (SMS и загруженные MMS) в стиле переписки.
     * У MMS вместо пустого текста — «Фото», «Видео»…, у последнего MMS с картинкой — её миниатюра.
     * На экране блокировки, как и у SMS, без содержимого (если в настройках не разрешено иное).
     * quiet — уже прозвучало (notifyAlert): только обновить вид.
     */
    fun notifyThread(ctx: Context, threadId: Long, sender: SenderInfo, s: AppSettings, quiet: Boolean = false, late: String? = null) {
        if (!allowed(ctx)) return
        val repo = Graph.repo
        // SMS разбудило процесс: список SIM мог ещё не прочитаться.
        if (app.phoneapps.sms.data.Sims.state.value.isEmpty()) app.phoneapps.sms.data.Sims.refresh(ctx)
        val overrides = Graph.store.overrides()
        data class Row(val id: Long, val address: String, val body: String, val date: Long, val sub: Int, val v: Verdict,
                       val image: Long = -1, val group: Boolean = false, val blocked: Boolean = false)
        val rows = ArrayList<Row>()
        ctx.contentResolver.query(
            Sms.Inbox.CONTENT_URI, arrayOf(Sms._ID, Sms.BODY, Sms.DATE, Sms.SUBSCRIPTION_ID),
            "${Sms.THREAD_ID}=? AND ${Sms.READ}=0", arrayOf(threadId.toString()), "${Sms.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && rows.size < 8) {
                val id = c.getLong(0); val body = c.getString(1) ?: ""
                rows += Row(id, sender.address, body, c.getLong(2), if (c.isNull(3)) -1 else c.getInt(3), repo.verdict(id, body, sender, s, overrides), blocked = sender.allSpam)
            }
        }
        if (!app.phoneapps.sms.BuildConfig.DEMO) runCatching {
            val people = HashMap<String, SenderInfo>()
            for (m in MmsReader.unread(ctx, threadId, 8)) {
                val who = if (Senders.prefKey(m.address) == Senders.prefKey(sender.address)) sender else people.getOrPut(m.address) { repo.identify(m.address) }
                rows += Row(m.id, m.address, m.preview, m.date, m.subId, repo.verdict(m.id, m.body, who, s, overrides),
                    m.mms?.parts?.firstOrNull { it.isImage }?.id ?: -1, m.mms?.group == true, who.allSpam)
            }
            rows.sortByDescending { it.date }
            while (rows.size > 8) rows.removeAt(rows.size - 1)
        }
        // Чёрный список: и попутно, в уведомлении о другом сообщении (групповой MMS-чат), такие SMS не показываем.
        rows.removeAll { it.v.hidden && it.blocked }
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
        // В групповом MMS-чате у каждого сообщения свой отправитель.
        val others = HashMap<String, Person>()
        for (r in shown) {
            val p = if (Senders.prefKey(r.address) == Senders.prefKey(sender.address)) who
                else others.getOrPut(r.address) { Person.Builder().setName(repo.identify(r.address).display).setKey(r.address).build() }
            style.addMessage(r.body, r.date, p)
        }
        if (shown.any { it.group }) style.setGroupConversation(true).setConversationTitle("Групповой чат")

        val urgent = latest.v.urgent
        val channel = if (allHidden) CH_SPAM else if (urgent) CH_ALERT else SenderSounds.channelFor(ctx, sender.address) ?: CH_MSG
        val b = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setStyle(style)
            .setContentIntent(openIntent(ctx, threadId, sender.address))
            .setAutoCancel(true)
            .setCategory(if (urgent) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(quiet)
            .setWhen(latest.date)
            .setShortcutId(null)
            // Текст тревоги не личный: виден и на заблокированном экране.
            .setVisibility(if (s.lockScreenPreview || shown.all { it.v.urgent }) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(ctx, channel).setSmallIcon(R.drawable.ic_stat_msg)
                    .setContentTitle("Новое сообщение").build(),
            )
        val hint = when {
            latest.v.danger -> latest.v.risks.first().text
            latest.v.cls == MsgClass.OTP && sender.isBank -> "Никому не сообщайте код. Сотрудники банка его не спрашивают."
            late != null -> "сеть доставляла $late"
            // Больше одной SIM — на какую пришло.
            app.phoneapps.sms.data.Sims.label(latest.sub) != null -> app.phoneapps.sms.data.Sims.label(latest.sub)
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

        // Ответ из уведомления — SMS одному отправителю, поэтому в групповом MMS-чате его нет.
        if (sender.canReply && !allHidden && !latest.group) {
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
        // Миниатюра последней картинки MMS (уменьшенная копия в памяти, без доступа системы к самому файлу).
        if (latest.image >= 0) MmsMedia.bitmap(ctx, latest.image, 256)?.let { b.setLargeIcon(it) }
        runCatching { NotificationManagerCompat.from(ctx).notify(threadId.toInt(), b.build()) }
    }

    /**
     * MMS пришло, но загрузить или разобрать его не удалось. threadId < 0 или sender == null — отправитель неизвестен:
     * касание открывает список диалогов. sender проверен так же, как у SMS (контакт, реестр банков, похожее на банк имя).
     * На экране блокировки — без отправителя, как у SMS.
     */
    fun notifyMmsProblem(ctx: Context, threadId: Long, sender: SenderInfo?, s: AppSettings, problem: String) {
        if (!allowed(ctx)) return
        val address = sender?.address.orEmpty()
        val open = if (threadId >= 0 && sender != null) openIntent(ctx, threadId, address) else PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = sender?.lookalikeOf?.let { "Похоже на подделку «$it»: имя отправителя можно подделать. $problem" } ?: problem
        val b = NotificationCompat.Builder(ctx, CH_MMS)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setContentIntent(open)
            .setContentTitle(mmsTitle(sender, s.bankBadges))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setVisibility(if (s.lockScreenPreview) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(ctx, CH_MMS).setSmallIcon(R.drawable.ic_stat_msg)
                    .setContentTitle("MMS не загружено").build(),
            )
        // У каждого диалога своё уведомление об ошибке (не путается с уведомлением переписки того же диалога).
        runCatching { NotificationManagerCompat.from(ctx).notify(mmsProblemId(threadId), b.build()) }
    }

    /** Заголовок как у SMS: название и полный технический адрес, «⚠» у похожего на банк имени. */
    private fun mmsTitle(sender: SenderInfo?, bankBadges: Boolean): String {
        if (sender == null) return "Пришло MMS"
        val tech = app.phoneapps.sms.smart.Senders.technical(sender.address)
        if (sender.lookalikeOf != null) return "⚠ Пришло MMS: $tech"
        return buildString {
            append("Пришло MMS: ").append(sender.display)
            if (sender.isBank && sender.contactName == null && bankBadges) append(" · банк")
            if (tech != sender.display) append(" · ").append(tech)
        }
    }

    // ---------- Секрет своих уведомлений ----------

    @Volatile private var token: String? = null

    /** Случайный секрет этой установки (свои SharedPreferences). Чужие приложения его не знают. */
    fun openToken(ctx: Context): String = token ?: synchronized(this) {
        token ?: run {
            val p = ctx.applicationContext.getSharedPreferences("notify", Context.MODE_PRIVATE)
            p.getString("open_token", null) ?: ByteArray(24).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }.also { p.edit().putString("open_token", it).apply() }
        }.also { token = it }
    }

    /** Интент открыт из уведомления приложения (есть верный секрет), а не чужим приложением. */
    fun isOwnOpen(ctx: Context, intent: Intent): Boolean {
        val got = intent.getStringExtra(EXTRA_OPEN_TOKEN) ?: return false
        return MessageDigest.isEqual(got.toByteArray(), openToken(ctx).toByteArray())
    }

    // ---------- Действия с ПК ----------

    private val infoSeq = AtomicInteger()

    /** Можно ли показать запрос подтверждения: уведомления разрешены и канал не выключен. */
    fun canAsk(ctx: Context): Boolean {
        if (!allowed(ctx) || !NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return false
        val ch = ctx.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CH_PC_ASK)
        return ch == null || ch.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Номер уведомления запроса: отрицательный, чтобы не совпасть с номерами диалогов. */
    fun remoteAskId(id: String) = -100_000 - (id.hashCode() and 0xffff)

    /** Запрос «С ПК: отправить SMS на …?» / «позвонить …?» / «удалить …?» с кнопками «да» и «Отклонить». Смахнуть — то же, что «Отклонить». */
    fun notifyRemoteAsk(ctx: Context, id: String, title: String, text: String, okLabel: String, ok: PendingIntent, no: PendingIntent, timeoutMs: Long) {
        if (!allowed(ctx)) return
        val b = NotificationCompat.Builder(ctx, CH_PC_ASK)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(false)
            .setTimeoutAfter(timeoutMs)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(ctx, CH_PC_ASK).setSmallIcon(R.drawable.ic_stat_msg)
                    .setContentTitle("Подтвердите действие с ПК").build(),
            )
            // Подтвердить можно только на разблокированном телефоне.
            .addAction(NotificationCompat.Action.Builder(0, okLabel, ok).setAuthenticationRequired(true).build())
            .addAction(NotificationCompat.Action.Builder(0, "Отклонить", no).build())
            .setDeleteIntent(no)
        runCatching { NotificationManagerCompat.from(ctx).notify(remoteAskId(id), b.build()) }
    }

    /**
     * Заметное уведомление в канале подтверждений (без кнопок): «С ПК отмечено прочитанным: …», «Разблокируйте телефон…».
     * secret = false — текст можно показать и на заблокированном экране. id — одно и то же заменяет прежнее.
     */
    fun notifyRemoteAlert(ctx: Context, title: String, text: String? = null, secret: Boolean = true, id: Int = -10 - Math.floorMod(infoSeq.getAndIncrement(), 50)) {
        if (!allowed(ctx)) return
        val b = NotificationCompat.Builder(ctx, CH_PC_ASK)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setContentTitle(title)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setVisibility(if (secret) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_PUBLIC)
        if (secret) b.setPublicVersion(
            NotificationCompat.Builder(ctx, CH_PC_ASK).setSmallIcon(R.drawable.ic_stat_msg).setContentTitle("Действие с ПК").build(),
        )
        if (text != null) b.setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
        runCatching { NotificationManagerCompat.from(ctx).notify(id, b.build()) }
    }

    fun cancelRemoteAsk(ctx: Context, id: String) {
        NotificationManagerCompat.from(ctx).cancel(remoteAskId(id))
    }

    /** Тихое уведомление о том, что сделано с ПК: «Отправлено с ПК: …», «Удалено с ПК: …». */
    fun notifyRemoteInfo(ctx: Context, title: String, text: String? = null) {
        if (!allowed(ctx)) return
        val b = NotificationCompat.Builder(ctx, CH_PC_INFO)
            .setSmallIcon(R.drawable.ic_stat_msg)
            .setContentTitle(title)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(ctx, CH_PC_INFO).setSmallIcon(R.drawable.ic_stat_msg)
                    .setContentTitle("Действие с ПК").build(),
            )
        if (text != null) b.setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
        // Последние 50 действий видны по отдельности, дальше старые заменяются.
        val n = -10 - Math.floorMod(infoSeq.getAndIncrement(), 50)
        runCatching { NotificationManagerCompat.from(ctx).notify(n, b.build()) }
    }
}
