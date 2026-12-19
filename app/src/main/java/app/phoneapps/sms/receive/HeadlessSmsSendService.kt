package app.phoneapps.sms.receive

import android.app.Service
import android.content.Intent
import android.os.IBinder
import app.phoneapps.sms.Graph
import kotlinx.coroutines.launch

/** «Ответить сообщением» на входящий звонок: система просит отправить SMS без интерфейса. */
class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
        val recipients = intent?.data?.schemeSpecificPart?.substringBefore('?')
            ?.split(';', ',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (text.isNullOrBlank() || recipients.isEmpty()) { stopSelf(startId); return START_NOT_STICKY }
        Graph.scope.launch {
            for (r in recipients) runCatching { Graph.repo.send(r, text) }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }
}
