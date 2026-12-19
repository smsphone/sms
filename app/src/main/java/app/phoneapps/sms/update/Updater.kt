package app.phoneapps.sms.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.phoneapps.sms.BuildConfig
import app.phoneapps.sms.Graph
import app.phoneapps.sms.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Найденная новая версия. */
data class AppUpdate(val versionCode: Long, val versionName: String, val url: String, val sha256: String, val size: Long)

data class UpdateState(
    val checking: Boolean = false,
    val installing: String? = null,
    val lastCheck: Long = 0,
    val error: String? = null,
    val release: String? = null,
    val notes: String? = null,
    val available: AppUpdate? = null,
    val auto: Boolean = true,
    val wifiOnly: Boolean = true,
)

/**
 * Самообновление из GitHub Releases своего открытого репозитория (BuildConfig.UPDATE_REPO).
 * В релизе один APK и manifest.json: {"apps": {pkg: {versionCode, versionName, file, sha256, size}}}.
 *
 * Перед установкой проверяется: размер и SHA-256 файла из manifest.json, имя пакета, номер версии и то, что
 * APK подписан тем же ключом (SHA-256 сертификатов совпадают; нет сведений о подписи — отказ).
 * Android сам тоже не даст поставить обновление с другой подписью. После первого обновления приложение
 * становится своим установщиком, и на Android 12+ следующие ставятся без вопросов (USER_ACTION_NOT_REQUIRED).
 */
object Updater {
    private const val TAG = "Updater"
    private const val JOB_ID = 7302
    private const val CH = "updates"
    private const val NOTE_ID = 7400
    const val ACTION_STATUS = BuildConfig.APPLICATION_ID + ".UPDATE_STATUS"
    const val LABEL = "Сообщения"
    const val NO_NETWORK = "Нет доступа к сети: включите для «Сообщений» разрешение «Сеть» (Настройки Android → Приложения → Сообщения → Разрешения)"

    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("updates", Context.MODE_PRIVATE) }
    private val lock = Mutex()
    /** Экран приложения на виду: окно подтверждения установки можно открыть сразу. */
    @Volatile var uiVisible = false

    private val _state = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = _state

    /** Демо-сборка обновления не проверяет и ничего не устанавливает. */
    val configured get() = !BuildConfig.DEMO && BuildConfig.UPDATE_REPO.contains('/')
    val repoUrl get() = "https://github.com/" + BuildConfig.UPDATE_REPO

    fun init(ctx: Context) {
        app = ctx.applicationContext
        _state.value = _state.value.copy(lastCheck = prefs.getLong("last_check", 0), auto = prefs.getBoolean("auto", true), wifiOnly = prefs.getBoolean("wifi_only", true))
        if (BuildConfig.DEMO) return
        app.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CH, "Обновления", NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) })
        schedule()
    }

    fun setAuto(v: Boolean) { prefs.edit().putBoolean("auto", v).apply(); _state.value = _state.value.copy(auto = v); schedule() }
    fun setWifiOnly(v: Boolean) { prefs.edit().putBoolean("wifi_only", v).apply(); _state.value = _state.value.copy(wifiOnly = v); schedule() }

    /** Проверка раз в 12 часов (только Wi‑Fi, если так выбрано). Ошибка планировщика не должна ронять приложение. */
    private fun schedule() {
        val js = app.getSystemService(JobScheduler::class.java) ?: return
        if (!configured || !prefs.getBoolean("auto", true)) { js.cancel(JOB_ID); return }
        runCatching { js.schedule(JobInfo.Builder(JOB_ID, ComponentName(app, UpdateJob::class.java))
            .setPeriodic(12 * 3600_000L)
            .setRequiredNetworkType(if (prefs.getBoolean("wifi_only", true)) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(false)
            .build()) }
    }

    fun canInstall(): Boolean = app.packageManager.canRequestPackageInstalls()

    fun installedName(): String = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "?"

    private fun get(url: String, accept: String): HttpURLConnection {
        var u = url
        repeat(5) {
            require(u.startsWith("https://")) { "небезопасный адрес" }
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 30_000; c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", accept); c.setRequestProperty("User-Agent", "phoneapps-updater")
            val code = c.responseCode
            if (code in 300..399) {
                u = c.getHeaderField("Location") ?: throw IllegalStateException("redirect")
                c.disconnect(); return@repeat
            }
            if (code != 200) { c.disconnect(); throw IllegalStateException(when (code) { 404 -> "Релизов пока нет"; 403 -> "GitHub временно ограничил запросы, попробуйте позже"; else -> "GitHub: HTTP $code" }) }
            return c
        }
        throw IllegalStateException("слишком много перенаправлений")
    }

    private fun HttpURLConnection.json(): JSONObject = try { JSONObject(inputStream.use { it.readBytes().decodeToString() }) } finally { disconnect() }

    /** Проверить, есть ли новая версия. */
    suspend fun check(): UpdateState = withContext(Dispatchers.IO) {
        if (!configured) return@withContext _state.value.copy(error = "В этой сборке не указан репозиторий обновлений").also { _state.value = it }
        if (networkBlocked()) return@withContext _state.value.copy(checking = false, error = NO_NETWORK).also { _state.value = it }
        _state.value = _state.value.copy(checking = true, error = null)
        try {
            val rel = get("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest", "application/vnd.github+json").json()
            val assets = rel.getJSONArray("assets")
            val urls = (0 until assets.length()).map { assets.getJSONObject(it) }.associate { it.getString("name") to it.getString("browser_download_url") }
            val man = get(urls["manifest.json"] ?: throw IllegalStateException("В релизе нет manifest.json"), "application/octet-stream").json()
            val a = man.getJSONObject("apps").optJSONObject(app.packageName) ?: throw IllegalStateException("В релизе нет этого приложения")
            val code = a.getLong("versionCode")
            val mine = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
            val found = if (code <= mine) null else AppUpdate(code, a.getString("versionName"),
                urls[a.getString("file")] ?: throw IllegalStateException("В релизе нет файла ${a.getString("file")}"),
                a.getString("sha256").lowercase(), a.getLong("size"))
            val now = System.currentTimeMillis()
            prefs.edit().putLong("last_check", now).apply()
            _state.value.copy(checking = false, lastCheck = now, available = found, release = rel.optString("tag_name"),
                notes = rel.optString("body").takeIf { it.isNotBlank() }).also { _state.value = it }
        } catch (e: Exception) {
            Log.i(TAG, "check failed: " + e.javaClass.simpleName)
            _state.value.copy(checking = false, error = net(e)).also { _state.value = it }
        }
    }

    /**
     * Сеть закрыта именно этой программе. На прошивках с переключателем «Сеть» система отвечает программе, что разрешение
     * INTERNET есть, прячет от неё все сети и не даёт открыть даже сокет. Поэтому, кроме самого разрешения, пробуем создать
     * локальный UDP-сокет: он ничего не отправляет, а при закрытой сети сразу падает с EPERM. Без связи вообще сокет создаётся.
     */
    fun networkBlocked(e: Exception? = null): Boolean {
        if (app.checkSelfPermission(Manifest.permission.INTERNET) != PackageManager.PERMISSION_GRANTED) return true
        if (e?.message?.contains("EPERM") == true) return true
        if (e != null && e !is java.net.UnknownHostException) return false
        val err = runCatching { java.net.DatagramSocket().close() }.exceptionOrNull() ?: return false
        return generateSequence(err) { it.cause }.any { it.message?.contains("EPERM") == true }
    }

    private fun net(e: Exception) = if (networkBlocked(e)) NO_NETWORK else when (e) {
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException -> "Нет связи с GitHub"
        else -> e.message ?: e.javaClass.simpleName
    }

    /** Фоновая проверка: при включённом «автоматически» сразу ставит, иначе показывает уведомление. */
    suspend fun background() {
        val s = check()
        val u = s.available ?: return
        if (s.auto && canInstall()) install() else notifyAvailable(u)
    }

    /** Скачать, проверить и поставить найденную версию. null — установка запущена (процесс завершится). */
    suspend fun install(): String? = lock.withLock {
        val u = _state.value.available ?: return@withLock null
        _state.value = _state.value.copy(installing = "$LABEL ${u.versionName}: загрузка", error = null)
        val err = withContext(Dispatchers.IO) { runCatching { installApk(u) }.getOrElse { net(it as Exception) } }
        _state.value = _state.value.copy(installing = null, error = err?.let { "$LABEL: $it" })
        err
    }

    private fun installApk(u: AppUpdate): String? {
        val dir = File(app.noBackupFilesDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val f = File(dir, "update.apk")
        val md = MessageDigest.getInstance("SHA-256")
        val c = get(u.url, "application/octet-stream")
        try {
            c.inputStream.use { inp -> f.outputStream().use { out ->
                val buf = ByteArray(64 * 1024); var total = 0L
                while (true) { val n = inp.read(buf); if (n < 0) break; out.write(buf, 0, n); md.update(buf, 0, n); total += n
                    if (total > u.size) throw IllegalStateException("файл больше заявленного") }
            } }
        } finally { c.disconnect() }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        if (sha != u.sha256 || f.length() != u.size) { f.delete(); return "файл повреждён (контрольная сумма не совпала)" }
        verifyArchive(f, u)?.let { f.delete(); return it }

        _state.value = _state.value.copy(installing = "$LABEL ${u.versionName}: установка")
        val pi = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName); setSize(f.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            f.inputStream().use { inp -> s.openWrite("base.apk", 0, f.length()).use { out -> inp.copyTo(out); s.fsync(out) } }
            val intent = Intent(app, UpdateReceiver::class.java).setAction(ACTION_STATUS).putExtra("label", "$LABEL ${u.versionName}")
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(app, id, intent, flags).intentSender)
        }
        // Ставится свой же пакет: процесс завершится при установке, ждать нечего.
        return null
    }

    /** APK тот, что заявлен, и подписан тем же ключом, что это приложение. */
    private fun verifyArchive(f: File, u: AppUpdate): String? {
        val pm = app.packageManager
        val info = pm.getPackageArchiveInfo(f.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: return "файл не похож на приложение"
        if (info.packageName != app.packageName) return "в файле другое приложение"
        if (info.longVersionCode != u.versionCode) return "в файле другая версия"
        val mine = signers(pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES))
        val theirs = signers(info)
        return if (sameSigners(mine, theirs)) null else "файл подписан чужим ключом — установка отменена"
    }

    /** SHA-256 сертификатов подписи (hex); null — сведений о подписи нет. */
    private fun signers(p: PackageInfo): Set<String>? = p.signingInfo?.apkContentsSigners
        ?.map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }?.toSet()

    /** Подписи совпадают. Нет сведений или пусто с любой стороны — отказ. */
    fun sameSigners(mine: Set<String>?, theirs: Set<String>?): Boolean = !mine.isNullOrEmpty() && !theirs.isNullOrEmpty() && mine == theirs

    /** Результат установки от PackageInstaller. */
    internal fun onStatus(ctx: Context, i: Intent) {
        val id = i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val label = i.getStringExtra("label").orEmpty()
        when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else i.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (uiVisible) runCatching { ctx.startActivity(confirm) }
                else notify(ctx, "Обновление готово", "$label — нажмите, чтобы установить",
                    PendingIntent.getActivity(ctx, id, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            }
            PackageInstaller.STATUS_SUCCESS -> notify(ctx, "Обновлено", label, null)
            else -> {
                val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "код $st"
                val text = if (st == PackageInstaller.STATUS_FAILURE_ABORTED) "установка отменена" else "не установлено: $msg"
                _state.value = _state.value.copy(installing = null, error = "$LABEL: $text")
                Log.i(TAG, "install status $st")
            }
        }
    }

    private fun notifyAvailable(u: AppUpdate) {
        val open = PendingIntent.getActivity(app, 1, Intent(app, MainActivity::class.java).putExtra(MainActivity.EXTRA_UPDATES, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notify(app, "Доступно обновление", "$LABEL ${u.versionName}", open)
    }

    private fun notify(ctx: Context, title: String, text: String, pi: PendingIntent?) {
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            NotificationManagerCompat.from(ctx).notify(NOTE_ID, NotificationCompat.Builder(ctx, CH)
                .setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle(title).setContentText(text)
                .setAutoCancel(true).apply { if (pi != null) setContentIntent(pi) }.build())
        }
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Updater.ACTION_STATUS) Updater.onStatus(context, intent)
    }
}

class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Graph.scope.launch { runCatching { Updater.background() }; jobFinished(params, false) }
        return true
    }
    override fun onStopJob(params: JobParameters) = false
}
