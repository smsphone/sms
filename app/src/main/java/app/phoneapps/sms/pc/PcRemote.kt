package app.phoneapps.sms.pc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Telephony
import android.util.Log
import androidx.core.app.NotificationCompat
import app.phoneapps.sms.BuildConfig
import app.phoneapps.sms.Graph
import app.phoneapps.sms.MainActivity
import app.phoneapps.sms.notify.Notifier
import app.phoneapps.sms.smart.Senders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Состояние управления с ПК для экрана «Компьютер». */
data class RemoteState(val running: Boolean = false, val online: Boolean = false, val lastSync: Long = 0, val synced: Int = 0, val error: String? = null)

/**
 * Управление с ПК (раздел «Команды с ПК» в pc-bridge/PROTOCOL.md): пока включено, служба держит долгий опрос команд
 * (ответить SMS, удалить, прочитать, позвонить) и выгружает переписку. SMS читаются и пишутся здесь же;
 * звонок начинает «Телефон» (Dialer). SMS на короткие номера, номера банков, экстренные и не российские номера,
 * длинные SMS и сверх пределов за час и сутки, любой звонок, удаление чата, больше 20 сообщений или свежего кода
 * (SMS банка) — только после подтверждения на телефоне (RemoteGuard, RemoteConfirm). Буквенные адреса с ПК не принимаются.
 */
object PcRemote {
    internal const val CH = "pc_remote"
    internal const val SYNC_INDEX = "pc_sync.json"
    internal val _state = MutableStateFlow(RemoteState())
    val state: StateFlow<RemoteState> = _state

    fun wanted(): Boolean = PcLink.state.value.let { it.linked && it.prefs.remote }

    /** Включить или выключить службу по настройкам. Из фона Android может не дать запустить — тогда при следующем открытии. */
    fun update(ctx: Context) {
        // Демо-сборка: связи с компьютером нет.
        if (BuildConfig.DEMO) return
        val app = ctx.applicationContext
        val i = Intent(app, PcRemoteService::class.java)
        if (wanted()) runCatching { app.startForegroundService(i) }.onFailure { Log.i("PcRemote", "start deferred: " + it.javaClass.simpleName) }
        else app.stopService(i)
    }

    /** Выгрузить переписку целиком при следующем подключении. */
    fun resync(ctx: Context) { File(ctx.noBackupFilesDir, SYNC_INDEX).delete(); PcRemoteService.kick() }

    /** Телефон отключён: индекс выгрузки и память о выполненных командах больше не нужны. */
    internal fun forget(ctx: Context) {
        for (f in listOf(SYNC_INDEX, PcRemoteService.DONE, RemoteConfirm.FILE)) File(ctx.noBackupFilesDir, f).delete()
    }
}

class PcRemoteService : Service() {
    companion object {
        private const val TAG = "PcRemote"
        private const val NOTE_ID = 7500
        internal const val DONE = "pc_done.json"
        @Volatile private var instance: PcRemoteService? = null
        fun kick() { instance?.changes?.trySend(Unit) }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    internal val changes = Channel<Unit>(Channel.CONFLATED)
    private val syncLock = Mutex()
    private val indexFile by lazy { File(noBackupFilesDir, PcRemote.SYNC_INDEX) }
    private val doneFile by lazy { File(noBackupFilesDir, DONE) }
    private val results = JSONArray()
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { changes.trySend(Unit) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(PcRemote.CH, "Связь с компьютером", NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        // Изменения SMS в системе (новые, прочитанные, удалённые) — выгрузить на сервер.
        runCatching { contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Служба запущена через startForegroundService: startForeground обязателен в любом случае, даже если
        // сразу остановимся (иначе Android завершит процесс). Сначала он, потом решаем, нужна ли служба.
        val started = runCatching {
            val n = note("Подключение…")
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(NOTE_ID, n)
        }.onFailure { Log.i("PcRemote", "startForeground: " + it.javaClass.simpleName) }.isSuccess
        if (intent?.action == "stop") {
            PcLink.setPrefs(PcLink.state.value.prefs.copy(remote = false))
            stop(); return START_NOT_STICKY
        }
        if (!started || !PcRemote.wanted()) { stop(); return START_NOT_STICKY }
        if (loop?.isActive != true) loop = scope.launch { run() }
        return START_STICKY
    }

    private fun stop() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        instance = null
        scope.cancel()
        runCatching { contentResolver.unregisterContentObserver(observer) }
        PcRemote._state.value = PcRemote._state.value.copy(running = false, online = false)
        super.onDestroy()
    }

    private fun note(text: String): Notification {
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 3, Intent(this, PcRemoteService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, PcRemote.CH).setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Связь с компьютером").setContentText(text).setOngoing(true).setSilent(true)
            .setContentIntent(open).addAction(0, "Выключить", stop).build()
    }

    private fun status(online: Boolean, error: String? = null) {
        val s = PcRemote._state.value
        if (s.online == online && s.error == error && s.running) return
        PcRemote._state.value = s.copy(running = true, online = online, error = error)
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTE_ID, note(if (online) "На связи" else (error ?: "Нет связи"))) }
    }

    private suspend fun run() {
        PcRemote._state.value = PcRemote._state.value.copy(running = true)
        // Изменения переписки выгружаются отдельно от опроса команд (с паузой 2 с, чтобы собрать пачку).
        // Неудачная выгрузка (сервер занят — 429 busy, нет связи, сбитые часы) повторяется сама с нарастающей паузой
        // 5 с … 5 мин; новые изменения запускают её раньше.
        // Отметки «спам / не спам», доверие и чёрный список хранит само приложение: наблюдатель за SMS их не видит.
        scope.launch { Graph.repo.refreshes.collect { changes.trySend(Unit) } }
        scope.launch {
            changes.trySend(Unit)
            var retry = 0L
            while (isActive) {
                if (retry == 0L) changes.receive() else withTimeoutOrNull(retry) { changes.receive() }
                delay(2000)
                retry = try { sync(); 0L }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    Log.i(TAG, "sync: " + e.javaClass.simpleName)
                    if (retry == 0L) 5_000L else (retry * 2).coerceAtMost(5 * 60_000L)
                }
            }
        }
        var backoff = 5_000L
        while (scope.isActive && PcRemote.wanted()) {
            try {
                val sent = synchronized(results) { JSONArray(results.toString()) }
                val r = PcLink.call("/api/v1/commands/wait", JSONObject().put("results", sent), readTimeout = 40_000)
                synchronized(results) { repeat(sent.length()) { results.remove(0) } }
                status(true); backoff = 5_000
                (r.optJSONArray("commands") ?: JSONArray()).objects().forEach { execute(it) }
            } catch (e: PcLink.PcAuthError) {
                status(false, e.message); delay(5 * 60_000)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                status(false, "Нет связи, повтор через ${backoff / 1000} с"); delay(backoff); backoff = (backoff * 2).coerceAtMost(5 * 60_000)
            }
        }
        stop()
    }

    // ---------- Команды ----------

    /** id выполненных send/call/delete за последний час: повторно выданная сервером команда не выполняется второй раз. */
    private fun doneBefore(id: String): JSONObject? = runCatching { JSONObject(doneFile.readText()) }.getOrNull()?.optJSONObject(id)

    private fun remember(id: String, result: JSONObject) {
        val all = runCatching { JSONObject(doneFile.readText()) }.getOrElse { JSONObject() }
        val now = System.currentTimeMillis()
        all.keys().asSequence().toList().forEach { k -> if (now - all.getJSONObject(k).optLong("at") > 3600_000) all.remove(k) }
        all.put(id, JSONObject(result.toString()).put("at", now))
        doneFile.writeText(all.toString())
    }

    private suspend fun execute(c: JSONObject) {
        val id = c.getString("id"); val type = c.optString("type"); val a = c.optJSONObject("args") ?: JSONObject()
        doneBefore(id)?.let { prev -> synchronized(results) { results.put(prev.apply { remove("at") }) }; return }
        val res = JSONObject().put("id", id)
        val repo = Graph.repo
        try {
            // Команда пролежала в очереди дольше 10 минут (телефон был без связи) — не выполнять: время ушло.
            if ((type == "send" || type == "call") && RemoteGuard.stale(c.optLong("created"), System.currentTimeMillis()))
                error("Команда устарела: прошло больше 10 минут")
            when (type) {
                "send" -> {
                    // Цифры Unicode — в ASCII до любых проверок; с ПК принимается только номер телефона.
                    val raw = RemoteGuard.ascii(a.getString("address")).trim(); val text = a.getString("text")
                    RemoteGuard.checkSend(raw, text)?.let { error(it) }
                    val address = RemoteConfirm.normalize(raw) ?: error(RemoteGuard.NOT_PHONE)
                    val sim = a.optInt("sim", -1)
                    val parts = RemoteConfirm.parts(text, sim)
                    val why = RemoteConfirm.sendReason(this, address, parts)
                    if (why != null) {
                        // В запросе — номер ровно таким, каким он уйдёт в сеть.
                        val name = RemoteConfirm.who(address).takeIf { it != Senders.technical(address) }
                        RemoteConfirm.ask(this, id, "send", JSONObject().put("address", address).put("text", text).put("sim", sim),
                            "С ПК: отправить SMS на $address?",
                            listOfNotNull(name?.let { "Кому: $it" }, "«" + RemoteGuard.preview(text) + "»",
                                if (parts > 1) "Частей SMS: $parts" else null, "Нужно подтверждение: $why.").joinToString("\n"), "Отправить")
                            ?.let { error(it) }
                        res.put("ok", true).put("result", JSONObject().put("needsConfirm", true))
                    } else {
                        val mid = repo.send(address, text, sim)
                        RemoteConfirm.countSent(this, parts)
                        RemoteConfirm.sent(this, address, text)
                        res.put("ok", true).put("result", JSONObject().put("mid", mid.toString()))
                    }
                }
                "read" -> {
                    val t = a.getLong("thread")
                    // Свежий код или SMS банка, прочитанные с ПК, человек должен заметить на телефоне.
                    RemoteConfirm.readAlert(this, t)
                    repo.markRead(t); Notifier.cancel(this, t)
                    res.put("ok", true)
                }
                "delete" -> {
                    // Весь чат, больше 20 сообщений, свежий код или SMS банка — только с подтверждением на телефоне.
                    val why = RemoteConfirm.deleteReason(this, a)
                    if (why != null) {
                        RemoteConfirm.askDelete(this, id, a, why)?.let { error(it) }
                        res.put("ok", true).put("result", JSONObject().put("needsConfirm", true))
                    } else {
                        RemoteConfirm.delete(this, a)
                        res.put("ok", true)
                    }
                }
                "call" -> {
                    if (!PcLink.state.value.prefs.remoteCalls) error("Звонки с ПК выключены на телефоне")
                    // Любой звонок с ПК — только после подтверждения на телефоне.
                    val number = Dialer.dialable(a.getString("number")) ?: error("Это не номер телефона")
                    RemoteConfirm.ask(this, id, "call", JSONObject().put("number", number),
                        "С ПК: позвонить на " + RemoteConfirm.who(number) + "?", "Звонок начнёт «Телефон».", "Позвонить")?.let { error(it) }
                    res.put("ok", true).put("result", JSONObject().put("needsConfirm", true))
                }
                "resync" -> { indexFile.delete(); changes.trySend(Unit); res.put("ok", true) }
                else -> res.put("ok", false).put("error", "Неизвестная команда")
            }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            res.put("ok", false).put("error", RemoteConfirm.errorText(this, e))
        }
        // Повторно выданная сервером команда не выполняется и не спрашивается второй раз.
        if (type == "send" || type == "call" || type == "delete") remember(id, res)
        synchronized(results) { results.put(res) }
        changes.trySend(Unit)
        // Итог уйдёт со следующим долгим опросом: он начнётся сразу после этой пачки.
    }

    // ---------- Переписка ----------

    /** Выгрузить новые, изменённые и удалённые SMS (по сравнению с тем, что уже на сервере). Пустой индекс — полная выгрузка. */
    private suspend fun sync() = syncLock.withLock {
        val dev = PcLink.deviceId() ?: return@withLock
        // Переключатели «Коды подтверждения» и «Спам и реклама» меняют то, что видно на сервере: при смене — полная выгрузка.
        val prefs = PcLink.state.value.prefs
        val view = PcMirror.view(prefs)
        val idx = runCatching { JSONObject(indexFile.readText()) }.getOrNull()?.takeIf { it.optString("device") == dev && it.optString("view") == view }
        val known = idx?.optJSONObject("m") ?: JSONObject()
        val full = idx == null
        val now = PcMirror.brief(this)
        val changed = now.filter { (k, v) -> known.optString(k, "") != v }.keys.toList()
        val deleted = if (full) emptyList() else known.keys().asSequence().filter { it !in now }.toList()
        if (!full && changed.isEmpty() && deleted.isEmpty()) return@withLock
        val chunks = changed.chunked(500).ifEmpty { listOf(emptyList()) }
        for ((n, part) in chunks.withIndex()) {
            val body = JSONObject().put("reset", full && n == 0).put("messages", PcMirror.messages(this, part, prefs)).put("done", n == chunks.size - 1)
            if (n == 0) body.put("deleted", JSONArray(deleted))
            PcLink.call("/api/v1/sync/messages", body, readTimeout = 30_000)
            // Индекс обновляем после каждой принятой пачки: обрыв посередине не приведёт к повторной полной выгрузке.
            part.forEach { known.put(it, now[it]) }
            if (n == 0) deleted.forEach { known.remove(it) }
            indexFile.writeText(JSONObject().put("device", dev).put("view", view).put("m", known).toString())
        }
        PcRemote._state.value = PcRemote._state.value.copy(lastSync = System.currentTimeMillis(), synced = now.size)
    }
}

/** После перезагрузки телефона или обновления приложения снова включить связь с ПК (если включена в настройках). */
class PcBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) PcRemote.update(context)
    }
}
