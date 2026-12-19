package app.phoneapps.sms.receive

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony.Sms
import app.phoneapps.sms.Graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Результат отправки каждой части: последняя успешная часть → «Отправлено», любая ошибка → «Не отправлено». */
class SmsStatusReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_SENT = "app.phoneapps.sms.SENT"
        const val EXTRA_URI = "uri"
        const val EXTRA_PART = "part"
        const val EXTRA_PARTS = "parts"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SENT) return
        val uri = intent.getStringExtra(EXTRA_URI)?.let(Uri::parse) ?: return
        val part = intent.getIntExtra(EXTRA_PART, 0)
        val parts = intent.getIntExtra(EXTRA_PARTS, 1)
        val repo = Graph.repo
        val code = resultCode
        val app = context.applicationContext
        // Запросы к базе SMS — не в главном потоке: goAsync держит приёмник живым до конца работы.
        val pending = goAsync()
        Graph.scope.launch(Dispatchers.IO) { try { apply(app, repo, uri, part, parts, code) } finally { pending.finish() } }
    }

    private fun apply(context: Context, repo: app.phoneapps.sms.data.SmsRepository, uri: Uri, part: Int, parts: Int, resultCode: Int) {
        if (resultCode != Activity.RESULT_OK) {
            repo.setType(uri, Sms.MESSAGE_TYPE_FAILED)
        } else if (part == parts - 1) {
            val current = context.contentResolver.query(uri, arrayOf(Sms.TYPE), null, null, null)
                ?.use { if (it.moveToFirst()) it.getInt(0) else -1 } ?: -1
            if (current != Sms.MESSAGE_TYPE_FAILED) repo.setType(uri, Sms.MESSAGE_TYPE_SENT)
        }
        repo.requestRefresh()
    }
}
