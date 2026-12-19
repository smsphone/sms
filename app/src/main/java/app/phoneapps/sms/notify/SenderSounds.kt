package app.phoneapps.sms.notify

import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
import app.phoneapps.sms.Graph
import app.phoneapps.sms.data.SenderSound
import app.phoneapps.sms.smart.Senders

/**
 * SMS04: свой звук отправителя. У Android звук канала задаётся один раз при создании,
 * поэтому у каждого отправителя свой канал «snd_<ключ>_<версия>»; при смене звука старый канал
 * удаляется и создаётся следующая версия. Пользователь может поменять звук и в системных
 * настройках канала — тогда показываем фактический звук канала, а не сохранённый у нас.
 */
object SenderSounds {
    private const val GROUP = "senders"

    sealed interface State {
        data object Default : State
        data class Custom(val title: String, val silent: Boolean, val channelId: String, val blocked: Boolean) : State
    }

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)
    private fun prefix(key: String) = "snd_" + Integer.toHexString(key.hashCode()) + "_"
    private fun channelId(s: SenderSound) = prefix(s.key) + s.ver

    private fun ensure(ctx: Context, s: SenderSound) {
        val nm = nm(ctx)
        val id = channelId(s)
        if (nm.getNotificationChannel(id) != null) return
        nm.createNotificationChannelGroup(NotificationChannelGroup(GROUP, "Отправители со своим звуком"))
        val ch = NotificationChannel(id, "SMS · " + s.label, NotificationManager.IMPORTANCE_HIGH).apply {
            group = GROUP
            description = "Свой звук для этого отправителя"
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            if (s.uri.isEmpty()) { setSound(null, null); enableVibration(false) } else setSound(Uri.parse(s.uri), attrs)
        }
        nm.createNotificationChannel(ch)
    }

    private fun dropChannels(ctx: Context, key: String) {
        val nm = nm(ctx)
        nm.notificationChannels.filter { it.id.startsWith(prefix(key)) }.forEach { nm.deleteNotificationChannel(it.id) }
    }

    /** После импорта настроек: удалить каналы этих отправителей, при следующем уведомлении создадутся новые. */
    fun forgetChannels(ctx: Context, keys: Collection<String>) = keys.forEach { dropChannels(ctx, it) }

    /** Канал для уведомления этого отправителя или null — общий канал «Сообщения». */
    fun channelFor(ctx: Context, address: String): String? {
        val s = Graph.store.sound(Senders.prefKey(address)) ?: return null
        ensure(ctx, s)
        return channelId(s)
    }

    /** uri = null — без звука. */
    fun set(ctx: Context, address: String, label: String, uri: Uri?) {
        val key = Senders.prefKey(address)
        val old = Graph.store.sound(key)
        dropChannels(ctx, key)
        val s = SenderSound(key, uri?.toString() ?: "", (old?.ver ?: 0) + 1, label)
        Graph.store.putSound(s)
        ensure(ctx, s)
    }

    fun reset(ctx: Context, address: String) = resetKey(ctx, Senders.prefKey(address))

    fun resetKey(ctx: Context, key: String) {
        dropChannels(ctx, key)
        Graph.store.deleteSound(key)
    }

    fun state(ctx: Context, address: String): State = stateOf(ctx, Graph.store.sound(Senders.prefKey(address)))

    fun stateOf(ctx: Context, s: SenderSound?): State {
        if (s == null) return State.Default
        ensure(ctx, s)
        val ch = nm(ctx).getNotificationChannel(channelId(s))
        val actual = ch?.sound
        val title = when {
            actual == null -> "Без звука"
            else -> runCatching { RingtoneManager.getRingtone(ctx, actual)?.getTitle(ctx) }.getOrNull() ?: "Мелодия"
        }
        return State.Custom(title, actual == null, channelId(s), ch?.importance == NotificationManager.IMPORTANCE_NONE)
    }

    fun current(ctx: Context, address: String): Uri? {
        val s = Graph.store.sound(Senders.prefKey(address)) ?: return null
        return nm(ctx).getNotificationChannel(channelId(s))?.sound
    }

    fun systemSettings(ctx: Context, channelId: String) = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
        .putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
}
