package app.phoneapps.sms.receive

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.widget.Toast
import androidx.core.app.RemoteInput
import app.phoneapps.sms.Graph
import app.phoneapps.sms.notify.Notifier
import kotlinx.coroutines.launch

class NotificationActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_REPLY = "app.phoneapps.sms.REPLY"
        const val ACTION_READ = "app.phoneapps.sms.READ"
        const val ACTION_COPY = "app.phoneapps.sms.COPY"
        const val EXTRA_THREAD = "thread_id"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_SUB = "sub_id"
        const val EXTRA_CODE = "code"
        const val KEY_TEXT = "reply_text"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val threadId = intent.getLongExtra(EXTRA_THREAD, -1)
        when (intent.action) {
            ACTION_COPY -> {
                val code = intent.getStringExtra(EXTRA_CODE) ?: return
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                val clip = ClipData.newPlainText("Код", code)
                // Код — чувствительные данные: не показываем его в превью буфера обмена.
                clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                cm.setPrimaryClip(clip)
                Toast.makeText(ctx, "Код $code скопирован", Toast.LENGTH_SHORT).show()
                // Одно нажатие: код в буфере, сообщение прочитано, уведомление закрыто.
                val pending = goAsync()
                Graph.scope.launch {
                    try { Notifier.cancel(ctx, threadId); Graph.repo.markRead(threadId); Graph.repo.requestRefresh() } finally { pending.finish() }
                }
            }
            ACTION_READ -> {
                val pending = goAsync()
                Graph.scope.launch {
                    try { Graph.repo.markRead(threadId); Notifier.cancel(ctx, threadId); Graph.repo.requestRefresh() } finally { pending.finish() }
                }
            }
            ACTION_REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_TEXT)?.toString()?.trim()
                val address = intent.getStringExtra(EXTRA_ADDRESS)
                if (text.isNullOrEmpty() || address.isNullOrEmpty()) return
                val sub = intent.getIntExtra(EXTRA_SUB, -1)
                val pending = goAsync()
                Graph.scope.launch {
                    try {
                        runCatching { Graph.repo.send(address, text, sub) }
                        Graph.repo.markRead(threadId)
                        Notifier.cancel(ctx, threadId)
                    } finally { pending.finish() }
                }
            }
        }
    }
}
