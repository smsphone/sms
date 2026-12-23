package app.phoneapps.sms.receive

import android.app.Activity
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import android.util.Log
import androidx.core.content.FileProvider
import app.phoneapps.sms.BuildConfig
import app.phoneapps.sms.Graph
import app.phoneapps.sms.data.MmsReader
import app.phoneapps.sms.notify.Notifier
import app.phoneapps.sms.smart.Blacklist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.security.SecureRandom

/**
 * Загрузка MMS. Порядок, как у системного приложения:
 * 1. Извещение оператора (WAP push, m-notification-ind) записывается во «Входящие» content://mms со ссылкой content-location.
 * 2. SmsManager.downloadMultimediaMessage скачивает сообщение по мобильной сети в свой файл (через FileProvider,
 *    право записи система выдаёт только своей службе MMS на время загрузки).
 * 3. Результат приходит в MmsDownloadedReceiver (неэкспортированный, только свой неизменяемый PendingIntent):
 *    файл разбирается (MmsPdu), сообщение записывается в content://mms, извещение удаляется, файл удаляется.
 * Без мобильной сети загрузка не пройдёт: автоматически повторяется через 1, 10 и 60 минут, затем кнопка «Загрузить» в чате.
 * Демо-сборка ничего не загружает (компоненты убраны из её манифеста, а здесь — проверка BuildConfig.DEMO).
 */
object MmsDownloader {
    private const val TAG = "mms"
    const val ACTION_DONE = "app.phoneapps.sms.MMS_DOWNLOADED"
    const val EXTRA_ID = "mms_id"
    const val EXTRA_FILE = "file"
    const val EXTRA_AUTO = "auto"
    private const val DIR = "mms_in"
    private const val JOB_ID = 7303
    /** Повторы после первой неудачной попытки. */
    private val RETRY_DELAYS = longArrayOf(60_000L, 10 * 60_000L, 60 * 60_000L)
    /** Загрузка, которая столько молчит, считается зависшей: кнопка «Загрузить» снова доступна. */
    const val STALE_MS = 3 * 60_000L
    private val FILE_RX = Regex("\\d{1,19}-[0-9a-f]{16}\\.pdu")
    private val random = SecureRandom()

    fun authority(ctx: Context) = ctx.packageName + ".mmsfiles"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mms_download", Context.MODE_PRIVATE)

    /** Когда начиналась последняя загрузка каждого MMS (_id → мс). */
    fun startedTimes(ctx: Context): Map<Long, Long> =
        prefs(ctx).all.mapNotNull { (k, v) -> if (k.startsWith("t") && v is Long) k.drop(1).toLongOrNull()?.let { it to v } else null }.toMap()

    /** Забыть загрузку (сообщение загружено или удалено). */
    fun forget(ctx: Context, id: Long) {
        prefs(ctx).edit().remove("t$id").remove("n$id").remove("due$id").apply()
    }

    /** Извещение о новом MMS от оператора. subId — SIM, на которую оно пришло. */
    suspend fun onPush(ctx: Context, pdu: ByteArray?, subId: Int) {
        if (BuildConfig.DEMO) return
        val head = pdu?.let(MmsPdu::parse)
        // Отчёты о доставке и прочтении своих MMS не нужны: приложение MMS не отправляет.
        if (head != null && head.type != MmsPdu.NOTIFICATION_IND) return
        val n = pdu?.let(MmsPdu::parseNotification)
        val location = MmsPdu.safeLocation(n?.contentLocation)
        val s = Graph.settings.current()
        val from = n?.from ?: head?.from
        val sender = from?.let { a -> runCatching { Graph.repo.identify(a) }.getOrNull() }
        if (n == null || location == null) {
            // Извещение не разобрано или ссылка не http(s): загрузить нечего, но молча терять MMS нельзя.
            if (sender != null && sender.allSpam) return
            val thread = sender?.let { runCatching { Telephony.Threads.getOrCreateThreadId(ctx, it.address) }.getOrNull() } ?: -1L
            Notifier.notifyMmsProblem(ctx, thread, sender, s, "Пришло MMS, но извещение оператора испорчено — загрузить его нельзя.")
            return
        }
        val found = runCatching { MmsStore.existing(ctx, n.transactionId, location) }.getOrDefault(-1L)
        val id = when {
            found == -2L -> return                            // уже загружено: оператор повторил извещение
            found >= 0 -> {                                   // уже ждёт загрузки — пробуем ещё раз, если сейчас не грузится
                val t = prefs(ctx).getLong("t$found", 0L)
                if (t > 0 && System.currentTimeMillis() - t < STALE_MS) return
                found
            }
            else -> MmsStore.insertNotification(ctx, n, location, from ?: MmsReader.UNKNOWN, subId)?.first ?: run {
                Notifier.notifyMmsProblem(ctx, -1, sender, s, "Пришло MMS, но записать его в память телефона не удалось.")
                return
            }
        }
        prefs(ctx).edit().remove("n$id").remove("due$id").apply()
        start(ctx, id, auto = true)
        Graph.repo.requestRefresh()
    }

    /** Кнопка «Загрузить» в чате: одна попытка сейчас, без автоматических повторов. */
    fun manual(ctx: Context, id: Long) {
        val app = ctx.applicationContext
        Graph.scope.launch(Dispatchers.IO) {
            prefs(app).edit().remove("due$id").apply()
            start(app, id, auto = false)
            Graph.repo.requestRefresh()
        }
    }

    /** Начать загрузку извещения id. false — не началась (тогда уже отмечена неудача). */
    fun start(ctx: Context, id: Long, auto: Boolean): Boolean {
        if (BuildConfig.DEMO) return false
        val p = runCatching { MmsStore.pending(ctx, id) }.getOrNull() ?: return false
        val location = MmsPdu.safeLocation(p.location)
        if (location == null) { MmsStore.setState(ctx, id, MmsStore.ST_PERMANENT_FAILURE); return false }
        val dir = File(ctx.filesDir, DIR).apply { mkdirs() }
        cleanup(dir)
        val f = File(dir, "$id-" + ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) } + ".pdu")
        return try {
            f.createNewFile()
            val uri = FileProvider.getUriForFile(ctx, authority(ctx), f)
            val done = Intent(ctx, MmsDownloadedReceiver::class.java)
                .setAction(ACTION_DONE)
                // Свой адрес у каждой загрузки, чтобы PendingIntent не совпадали.
                .setData(Uri.Builder().scheme("mmsdl").authority("download").appendPath(f.name).build())
                .putExtra(EXTRA_ID, id).putExtra(EXTRA_FILE, f.name).putExtra(EXTRA_AUTO, auto)
            val pi = PendingIntent.getBroadcast(ctx, (id and 0x7fffffff).toInt(), done,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_UPDATE_CURRENT)
            MmsStore.setState(ctx, id, MmsStore.ST_DOWNLOADING)
            prefs(ctx).edit().putLong("t$id", System.currentTimeMillis()).apply()
            Graph.repo.smsManager(p.subId).downloadMultimediaMessage(ctx, location, uri, null, pi)
            true
        } catch (e: Exception) {
            Log.w(TAG, "download start failed: " + e.javaClass.simpleName)
            f.delete()
            failed(ctx, p, auto, permanent = false)
            false
        }
    }

    /** Результат загрузки от системной службы MMS. */
    suspend fun onResult(ctx: Context, intent: Intent, resultCode: Int) {
        val id = intent.getLongExtra(EXTRA_ID, -1L)
        val name = intent.getStringExtra(EXTRA_FILE)?.takeIf { FILE_RX.matches(it) && it.startsWith("$id-") } ?: return
        val auto = intent.getBooleanExtra(EXTRA_AUTO, false)
        val f = File(File(ctx.filesDir, DIR), name)
        try {
            val p = MmsStore.pending(ctx, id) ?: return            // извещение удалили, пока шла загрузка
            if (resultCode != Activity.RESULT_OK) {
                // Ошибки SmsManager.MMS_ERROR_*: нет связи, HTTP, APN, нет мобильных данных и т. п. — всё может пройти позже.
                Log.w(TAG, "download failed: $resultCode")
                failed(ctx, p, auto, permanent = false); return
            }
            val len = f.length()
            if (len <= 0 || len > MmsPdu.MAX_PDU) { failed(ctx, p, auto, permanent = len > MmsPdu.MAX_PDU); return }
            val m = MmsPdu.parseMessage(f.readBytes())
            if (m == null) { Log.w(TAG, "bad retrieve-conf"); failed(ctx, p, auto, permanent = false); return }
            if (m.retrieveStatus >= 0xC0) { failed(ctx, p, auto, permanent = m.retrieveStatus >= 0xE0); return }
            val (newId, thread) = MmsStore.saveRetrieved(ctx, p, m, len) ?: run { failed(ctx, p, auto, permanent = false); return }
            forget(ctx, id)
            announce(ctx, newId, thread)
        } finally {
            f.delete()
            Graph.repo.requestRefresh()
        }
    }

    /** Уведомление о загруженном MMS — те же правила, что у SMS (спам, открытый чат, приватность). */
    private suspend fun announce(ctx: Context, mmsId: Long, thread: Long) {
        val key = -mmsId
        Graph.store.setOverride(key, null)
        val msg = MmsReader.unread(ctx, thread, 8).firstOrNull { it.id == key } ?: return
        val repo = Graph.repo
        val s = Graph.settings.current()
        val sender = repo.identify(msg.address)
        val verdict = repo.verdict(key, msg.body, sender, s, Graph.store.overrides())
        if (thread != Graph.openThread && Blacklist.notifies(verdict, sender, s.notifySpam)) Notifier.notifyThread(ctx, thread, sender, s)
    }

    /** Неудача: автоматический повтор, пока они есть, иначе отметка «не загружено» и (для автоматической) уведомление. */
    private fun failed(ctx: Context, p: MmsStore.Pending, auto: Boolean, permanent: Boolean) {
        val pr = prefs(ctx)
        val n = pr.getInt("n${p.id}", 0)
        if (auto && !permanent && n < RETRY_DELAYS.size) {
            MmsStore.setState(ctx, p.id, MmsStore.ST_TRANSIENT_FAILURE)
            pr.edit().putInt("n${p.id}", n + 1).putLong("due${p.id}", System.currentTimeMillis() + RETRY_DELAYS[n]).remove("t${p.id}").apply()
            schedule(ctx)
            return
        }
        MmsStore.setState(ctx, p.id, if (permanent) MmsStore.ST_PERMANENT_FAILURE else MmsStore.ST_TRANSIENT_FAILURE)
        pr.edit().remove("t${p.id}").remove("due${p.id}").apply()
        if (auto) Graph.scope.launch {
            val s = Graph.settings.current()
            val sender = p.from?.let { a -> runCatching { Graph.repo.identify(a) }.getOrNull() }
            if (sender != null && sender.allSpam) return@launch
            Notifier.notifyMmsProblem(ctx, p.thread, sender, s,
                "Не удалось загрузить MMS. Проверьте мобильную сеть и нажмите «Загрузить» в чате.")
        }
    }

    /** Один общий job на все повторы: срабатывает к ближайшему сроку. */
    private fun schedule(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java) ?: return
        val next = prefs(ctx).all.filterKeys { it.startsWith("due") }.values.filterIsInstance<Long>().minOrNull()
        if (next == null) { js.cancel(JOB_ID); return }
        runCatching {
            js.schedule(JobInfo.Builder(JOB_ID, ComponentName(ctx, MmsRetryJob::class.java))
                .setMinimumLatency((next - System.currentTimeMillis()).coerceAtLeast(0))
                .build())
        }
    }

    /** Повторить загрузки, срок которых пришёл. */
    fun runDue(ctx: Context) {
        val now = System.currentTimeMillis() + 5_000
        val due = prefs(ctx).all.mapNotNull { (k, v) -> if (k.startsWith("due") && v is Long && v <= now) k.drop(3).toLongOrNull() else null }
        for (id in due) {
            prefs(ctx).edit().remove("due$id").apply()
            if (!start(ctx, id, auto = true)) forgetIfGone(ctx, id)
        }
        schedule(ctx)
    }

    private fun forgetIfGone(ctx: Context, id: Long) {
        if (runCatching { MmsStore.pending(ctx, id) }.getOrNull() == null) forget(ctx, id)
    }

    /** Файлы старше суток остались от прерванных загрузок. */
    private fun cleanup(dir: File) {
        val old = System.currentTimeMillis() - 24 * 3600_000L
        dir.listFiles()?.forEach { if (it.lastModified() < old) it.delete() }
    }
}

/** Результат downloadMultimediaMessage: только свой неизменяемый PendingIntent (приёмник не экспортирован). */
class MmsDownloadedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MmsDownloader.ACTION_DONE) return
        val code = resultCode
        val pending = goAsync()
        Graph.scope.launch(Dispatchers.IO) {
            try { runCatching { MmsDownloader.onResult(context.applicationContext, intent, code) }.onFailure { Log.w("mms", "save failed: " + it.javaClass.simpleName) } }
            finally { pending.finish() }
        }
    }
}

/** Автоматический повтор загрузки MMS. */
class MmsRetryJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Graph.scope.launch(Dispatchers.IO) {
            runCatching { MmsDownloader.runDue(applicationContext) }
            jobFinished(params, false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters) = false
}
