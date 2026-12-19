package app.phoneapps.sms.receive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import app.phoneapps.sms.Graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Извещение оператора о новом MMS (WAP_PUSH_DELIVER приходит только SMS-приложению по умолчанию).
 * Само сообщение загружает MmsDownloader; отчёты о доставке и прочтении пропускаются.
 * Отправитель проверяется так же, как у SMS: реестр банков, похожие на банк имена, «всё от отправителя — в спам».
 */
class MmsWapPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        val pdu = intent.getByteArrayExtra("data")
        // SIM, на которую пришло извещение: с неё же и загружаем.
        val subId = intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", intent.getIntExtra("subscription", -1))
        val ctx = context.applicationContext
        val pending = goAsync()
        Graph.scope.launch(Dispatchers.IO) {
            try { runCatching { MmsDownloader.onPush(ctx, pdu, subId) }.onFailure { Log.w("mms", "push failed: " + it.javaClass.simpleName) } }
            finally { pending.finish() }
        }
    }
}
