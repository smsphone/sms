package app.phoneapps.sms.pc

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.phoneapps.sms.BuildConfig
import app.phoneapps.sms.Graph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.util.UUID

/** Что отправлять на компьютер; remote — управление с ПК (переписка, ответы, удаление), remoteCalls — звонки с ПК. */
data class PcPrefs(val sms: Boolean = true, val codes: Boolean = true, val spam: Boolean = false, val calls: Boolean = true, val missed: Boolean = true,
                   val remote: Boolean = false, val remoteCalls: Boolean = true)

data class PcState(
    val linked: Boolean = false,
    val urls: List<String> = emptyList(),
    val pairedAt: Long = 0,
    val lastOkAt: Long = 0,
    val lastError: String? = null,
    val queued: Int = 0,
    val prefs: PcPrefs = PcPrefs(),
)

/**
 * «Компьютер»: SMS, входящие и пропущенные звонки уходят на свой сервер pc-bridge в домашней сети или VPN
 * и видны в браузере на ПК. Протокол — pc-bridge/PROTOCOL.md. Звонки сообщает «Телефон» (PcEventsProvider).
 *
 * Ключ шифрования и адреса лежат в отдельных SharedPreferences (не в экспорте настроек, резервная
 * копия Android для приложения выключена). Неотправленное копится в очереди-файле и уходит при
 * появлении сети (JobScheduler); «звонит сейчас» старше 2 минут уже не отправляется.
 */
object PcLink {
    private const val TAG = "PcLink"
    private const val JOB_ID = 7301
    private const val MAX_QUEUE = 500
    private const val MAX_AGE_MS = 3L * 24 * 3600_000
    const val CALL_TTL_MS = 2 * 60_000L
    private val LOGO = Regex("^(logos|orglogos)/[a-z0-9_.-]+\\.png$")

    private lateinit var app: Context
    private val prefs: SharedPreferences by lazy { app.getSharedPreferences("pc_link", Context.MODE_PRIVATE) }
    private val queueFile by lazy { File(app.noBackupFilesDir, "pc_queue.json") }
    private val sendLock = Mutex()
    private val qLock = Any()

    /** true — init досчитал состояние (refresh): до этого report() не знает, подключено ли и что отправлять. */
    @Volatile private var ready = false

    /**
     * Время для X-Phonepc-Auth: растёт, даже если два запроса попали в одну миллисекунду (сервер помнит ts.mac).
     * Часы перевели назад больше чем на секунду — берём их как есть, а не уводим подпись в будущее (409 clock).
     */
    private val lastAuthTs = java.util.concurrent.atomic.AtomicLong()
    private fun authTs(): Long = lastAuthTs.updateAndGet { p -> val n = System.currentTimeMillis(); if (n > p || p - n > 1000) n else p + 1 }

    private val _state = MutableStateFlow(PcState())
    val state: StateFlow<PcState> = _state

    /**
     * Можно звать сколько угодно раз и из любого потока: провайдер событий (PcEventsProvider) создаётся раньше
     * SmsApp.onCreate, и звонок от «Телефона» может прийти до того, как приложение досчитало своё.
     */
    fun init(ctx: Context) {
        if (::app.isInitialized) return
        synchronized(this) {
            if (::app.isInitialized) return
            app = ctx.applicationContext
            refresh()
            ready = true
        }
    }

    private fun refresh() {
        _state.value = PcState(
            linked = prefs.getString("key", null) != null && prefs.getString("device", null) != null,
            urls = urls(),
            pairedAt = prefs.getLong("paired_at", 0),
            lastOkAt = prefs.getLong("last_ok", 0),
            lastError = prefs.getString("last_error", null),
            queued = synchronized(qLock) { readQueue().length() },
            prefs = PcPrefs(prefs.getBoolean("p_sms", true), prefs.getBoolean("p_codes", true), prefs.getBoolean("p_spam", false),
                prefs.getBoolean("p_calls", true), prefs.getBoolean("p_missed", true), prefs.getBoolean("p_remote", false), prefs.getBoolean("p_remote_calls", true)),
        )
    }

    private fun urls(): List<String> = listOfNotNull(prefs.getString("url_lan", null), prefs.getString("url_vpn", null)).filter { it.isNotEmpty() }

    fun setPrefs(p: PcPrefs) {
        prefs.edit().putBoolean("p_sms", p.sms).putBoolean("p_codes", p.codes).putBoolean("p_spam", p.spam)
            .putBoolean("p_calls", p.calls).putBoolean("p_missed", p.missed)
            .putBoolean("p_remote", p.remote).putBoolean("p_remote_calls", p.remoteCalls).apply()
        refresh()
        PcRemote.update(app)
    }

    /** Второй адрес (через VPN) можно поменять и после подключения. */
    fun setVpnUrl(url: String?) { prefs.edit().putString("url_vpn", url ?: "").apply(); refresh() }

    // ---------- HTTP ----------

    private class Http(val code: Int, val body: String)

    /** POST JSON. Перед соединением имя сервера проверяется: все его адреса — домашняя сеть или VPN. */
    private fun post(base: String, path: String, body: String, readTimeout: Int = 10000, device: String? = null, k: ByteArray? = null): Http {
        PcAddress.checkResolved(base)
        val bytes = body.toByteArray()
        val c = URL(base + path).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 4000; c.readTimeout = readTimeout; c.requestMethod = "POST"; c.doOutput = true
            c.instanceFollowRedirects = false; c.useCaches = false
            c.setFixedLengthStreamingMode(bytes.size)
            c.setRequestProperty("Content-Type", "application/json")
            // id телефона и подпись (ключ, путь, время, длина): сервер проверит их до чтения тела и только тогда примет больше 8 КБ.
            if (device != null && k != null) {
                c.setRequestProperty("X-Phonepc-Device", device)
                c.setRequestProperty("X-Phonepc-Auth", PcCrypto.headerAuth(k, "POST", path, authTs(), bytes.size))
            }
            c.outputStream.use { it.write(bytes) }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
            return Http(code, text)
        } finally { c.disconnect() }
    }

    private fun key(): ByteArray? = prefs.getString("key", null)?.let(PcCrypto::unb64)
    internal fun deviceId(): String? = prefs.getString("device", null)

    /** Зашифрованный запрос: пробуем адреса по очереди (сначала домашняя сеть, потом VPN). */
    internal fun call(path: String, payload: JSONObject, readTimeout: Int = 10000): JSONObject {
        val k = key() ?: throw IllegalStateException("не подключено")
        return callWith(urls(), deviceId() ?: throw IllegalStateException("не подключено"), k, path, payload, readTimeout)
    }

    /**
     * Конверт phonepc1: AES-GCM с AAD «phonepc1 <path>»; ответ сервера зашифрован с AAD
     * «phonepc1 resp <path> <nonce запроса>» — так старый ответ нельзя подставить к новому запросу.
     */
    private fun callWith(urls: List<String>, dev: String, k: ByteArray, path: String, payload: JSONObject, readTimeout: Int = 10000): JSONObject {
        var last: Exception? = null
        for (u in urls) {
            val sealed = PcCrypto.seal(k, "phonepc1 $path", payload.put("ts", System.currentTimeMillis()).toString().toByteArray())
            val r = try { post(u, path, JSONObject().put("d", dev).put("n", sealed.n).put("c", sealed.c).toString(), readTimeout, dev, k) }
                catch (e: Exception) { last = e; continue }
            // 401 auth — сервер не знает телефон или ключ. 401 replay (заголовок уже был) и 409 clock (часы сбиты) — не повод
            // подключаться заново: это обычная ошибка, очередь повторит позже.
            if (r.code == 401 && errorCode(r) != "replay") throw PcAuthError()
            if (r.code == 410) throw IllegalStateException("Заявка на подключение устарела: начните заново")
            if (r.code != 200) { last = IllegalStateException(errorText(r)); continue }
            val o = JSONObject(r.body)
            return JSONObject(PcCrypto.open(k, "phonepc1 resp $path ${sealed.n}", o.getString("n"), o.getString("c")).decodeToString())
        }
        throw last ?: IllegalStateException("нет адреса")
    }

    class PcAuthError : Exception("Сервер не знает этот телефон: подключите заново")

    /** Сервер свободен и ждёт код настройки (его печатает сам сервер). wrong — введённый код не подошёл. */
    class SetupRequired(val wrong: Boolean) : Exception(if (wrong) "Код с сервера не подошёл" else "Нужен код с сервера")

    private fun errorCode(r: Http): String? = runCatching { JSONObject(r.body).getString("error") }.getOrNull()

    private fun errorText(r: Http): String = errorCode(r)?.let { errorText(it) } ?: "Ошибка сервера: HTTP ${r.code}"

    private fun errorText(code: String): String = when (code) {
        "clock" -> "Часы телефона и сервера расходятся больше чем на 10 минут"
        "owner" -> "Это может только первый подключённый телефон (владелец) или браузер, где выполнен вход"
        "expired" -> "Заявка устарела или отклонена"
        "not_revealed" -> "Новый телефон ещё не закончил подключение"
        "not_found" -> "Такого телефона уже нет"
        "rate" -> "Слишком много попыток: подождите и повторите"
        "busy" -> "Сервер ещё принимает предыдущую выгрузку: повторим позже"
        "replay" -> "Сервер отклонил повтор запроса: повторим позже"
        "timeout" -> "Выгрузка прервалась: повторим позже"
        "update_app" -> "Обновите приложение: сервер не принимает выгрузку от этой версии"
        "setup_from" -> "Сервер принимает первый телефон только из определённых сетей (SETUP_FROM): подключитесь из домашней сети"
        "host" -> "Сервер не принимает это имя: укажите IP-адрес или впишите имя в ALLOWED_HOSTS на сервере"
        else -> "Ошибка сервера: $code"
    }

    /** На GrapheneOS сеть — отдельное разрешение «Сеть»: выключено → socket() даёт EPERM. */
    const val NO_NETWORK = "Нет доступа к сети: включите для «Сообщений» разрешение «Сеть» (Настройки Android → Приложения → Сообщения → Разрешения)"

    fun networkAllowed(ctx: Context) = ctx.checkSelfPermission(android.Manifest.permission.INTERNET) == PackageManager.PERMISSION_GRANTED

    internal fun netError(e: Exception): String = when {
        e.message?.contains("EPERM") == true || (::app.isInitialized && !networkAllowed(app)) -> NO_NETWORK
        e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is java.net.NoRouteToHostException -> "Сервер недоступен (нет связи с домашней сетью или VPN)"
        e is java.net.UnknownHostException -> "Имя сервера не найдено"
        e is javax.net.ssl.SSLException -> "Не удалось установить HTTPS-соединение: сертификат сервера не принят"
        else -> e.message ?: e.javaClass.simpleName
    }

    // ---------- Подключение ----------

    class Pairing(val url: String, val pairId: String, val sas: String, internal val k: ByteArray)

    private fun postOk(url: String, path: String, body: JSONObject): JSONObject {
        val r = try { post(url, path, body.toString()) } catch (e: Exception) { throw IllegalStateException(netError(e)) }
        if (r.code == 403) when (errorCode(r)) { "setup_required" -> throw SetupRequired(false); "setup_wrong" -> throw SetupRequired(true) }
        if (r.code != 200) throw IllegalStateException(errorText(r))
        return JSONObject(r.body)
    }

    /**
     * Шаг 1: обмен ключами с обязательством. Сначала уходит только SHA-256 своего ключа, сервер присылает свой,
     * потом раскрываем свой. Подобрать ключ под нужный код сверки посредник не может: свой выбор он сделал заранее.
     * setup — код настройки с сервера: нужен, только если к серверу ещё не подключён ни один телефон.
     */
    suspend fun startPair(url: String, setup: String?): Pairing = withContext(Dispatchers.IO) {
        val kp = PcCrypto.newKeyPair()
        val pub = PcCrypto.encodePub(kp.public as ECPublicKey)
        val commit = PcCrypto.b64(MessageDigest.getInstance("SHA-256").digest(pub))
        val body = JSONObject().put("commit", commit).put("name", deviceName())
        setup?.filter(Char::isDigit)?.takeIf { it.isNotEmpty() }?.let { body.put("setup", it) }
        val o = postOk(url, "/api/v1/pair/start", body)
        val pairId = o.getString("pairId")
        val serverPub = PcCrypto.unb64(o.getString("serverPub"))
        val z = PcCrypto.ecdh(kp.private, PcCrypto.decodePub(serverPub))
        val (k, sas) = PcCrypto.derive(z, pub, serverPub)
        postOk(url, "/api/v1/pair/reveal", JSONObject().put("pairId", pairId).put("pub", PcCrypto.b64(pub)))
        Pairing(url, pairId, sas, k)
    }

    /**
     * Шаг 2: человек сверил код со страницей на ПК и нажал «Коды совпадают» на телефоне.
     * Если к серверу уже подключены другие телефоны, новый ждёт разрешения (на странице или на телефоне-владельце):
     * сервер отвечает state=approval, повторяем каждые 2 секунды до 10 минут.
     */
    suspend fun confirmPair(p: Pairing, onWaiting: () -> Unit = {}): String? = withContext(Dispatchers.IO) {
        val until = System.currentTimeMillis() + 10 * 60_000
        try {
            while (System.currentTimeMillis() < until) {
                val r = callWith(listOf(p.url), p.pairId, p.k, "/api/v1/pair/confirm", JSONObject().put("name", deviceName()))
                if (r.optString("state") == "approval") { onWaiting(); delay(2000); continue }
                if (r.optString("deviceId") != p.pairId) return@withContext "Сервер ответил неверно"
                prefs.edit().putString("url_lan", p.url).putString("device", p.pairId).putString("key", PcCrypto.b64(p.k))
                    .putLong("paired_at", System.currentTimeMillis()).remove("last_error").apply()
                refresh(); PcRemote.update(app); return@withContext null
            }
            "Подключение не разрешили за 10 минут"
        } catch (e: PcAuthError) { "Сервер не принял подтверждение: начните заново" }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (e.message?.contains("устарела") == true) "Подключение отклонено или устарело" else netError(e) }
    }

    class Device(val id: String, val name: String, val pairedAt: Long, val lastSeen: Long, val color: Int, val owner: Boolean)
    class PendingPhone(val pairId: String, val name: String, val sas: String, val phoneConfirmed: Boolean)
    class Devices(val self: String, val devices: List<Device>, val pending: List<PendingPhone>) {
        /** Этот телефон — владелец: может разрешать, отклонять и отключать другие телефоны. */
        val selfIsOwner get() = devices.any { it.id == self && it.owner }
    }

    /** Все телефоны этого сервера и новые, ждущие разрешения. */
    suspend fun devices(): Devices = withContext(Dispatchers.IO) {
        val o = call("/api/v1/devices", JSONObject())
        val d = o.optJSONArray("devices") ?: JSONArray(); val p = o.optJSONArray("pending") ?: JSONArray()
        Devices(o.optString("self"),
            d.objects().map { Device(it.getString("id"), it.optString("name"), it.optLong("pairedAt"), it.optLong("lastSeen"), it.optInt("color"), it.optBoolean("owner")) },
            p.objects().map { PendingPhone(it.getString("pairId"), it.optString("name"), it.optString("sas"), it.optBoolean("phoneConfirmed")) })
    }

    /** approve | reject | remove; null — успех, иначе текст ошибки. */
    suspend fun deviceAction(action: String, id: String): String? = withContext(Dispatchers.IO) {
        guarded {
            val body = if (action == "remove") JSONObject().put("id", id) else JSONObject().put("pairId", id)
            val r = call("/api/v1/devices/$action", body)
            if (r.optBoolean("ok", true)) null else errorText(r.optString("error"))
        }
    }

    class Browser(val id: String, val ua: String, val ip: String, val created: Long, val lastSeen: Long)

    /** Браузеры, вошедшие по коду с телефона. */
    suspend fun sessions(): List<Browser> = withContext(Dispatchers.IO) {
        (call("/api/v1/sessions", JSONObject()).optJSONArray("sessions") ?: JSONArray()).objects()
            .map { Browser(it.getString("id"), it.optString("ua"), it.optString("ip"), it.optLong("created"), it.optLong("lastSeen")) }
    }

    suspend fun revoke(id: String?): String? = withContext(Dispatchers.IO) {
        guarded { call("/api/v1/sessions/revoke", if (id == null) JSONObject().put("all", true) else JSONObject().put("id", id)); null }
    }

    /** Подтвердить вход браузера кодом с его экрана. null — успех, иначе текст ошибки. */
    suspend fun approve(code: String): String? = withContext(Dispatchers.IO) {
        guarded { if (call("/api/v1/approve", JSONObject().put("code", code)).optBoolean("ok")) null else "Код не найден или устарел: обновите страницу" }
    }

    /** Проверка связи: null — всё хорошо. */
    suspend fun hello(): String? = withContext(Dispatchers.IO) {
        guarded {
            call("/api/v1/hello", JSONObject().put("name", deviceName()).put("app", appVersion()))
            prefs.edit().putLong("last_ok", System.currentTimeMillis()).remove("last_error").apply(); refresh(); null
        }?.also(::fail)
    }

    /** Ошибка как текст для человека; отмену корутины не глотаем. */
    private inline fun guarded(block: () -> String?): String? = try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: PcAuthError) { e.message }
        catch (e: Exception) { netError(e) }

    /** Отключить: сервер забывает телефон (если доступен), телефон — ключ. Очередь и индекс переписки очищаются. */
    suspend fun unpair() = withContext(Dispatchers.IO) {
        runCatching { call("/api/v1/unpair", JSONObject()) }
        prefs.edit().remove("key").remove("device").remove("paired_at").remove("last_ok").remove("last_error").apply()
        synchronized(qLock) { queueFile.delete() }
        PcRemote.forget(app)
        refresh()
        PcRemote.update(app)
    }

    fun deviceName(): String = (Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL).let { if (Build.MODEL.startsWith(Build.MANUFACTURER, true)) Build.MODEL else it }
    private fun appVersion() = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()

    private fun fail(t: String) { prefs.edit().putString("last_error", t).apply(); refresh() }

    // ---------- События ----------

    /**
     * Поставить событие в очередь, если подключено и такой вид включён.
     * kind: sms | call | missed; tag: bank | code | spam | personal | service.
     */
    /**
     * Поставить событие в очередь на компьютер. false — приложение ещё не готово (такого быть не должно: init зовут
     * и провайдер, и SmsApp). Не на главном потоке (провайдер, приёмник SMS) очередь пишется сразу: событие не
     * потеряется, даже если процесс завершится сразу после ответа «Телефону».
     */
    fun report(kind: String, number: String, name: String? = null, text: String? = null, tag: String? = null, code: String? = null,
               note: String? = null, at: Long = System.currentTimeMillis(), logo: String? = null): Boolean {
        if (BuildConfig.DEMO) return true
        if (!ready) return false
        val s = _state.value
        if (!s.linked || !wants(kind, tag)) return true
        if (kind == "call" && System.currentTimeMillis() - at > CALL_TTL_MS) return true
        val e = JSONObject().put("id", UUID.randomUUID().toString()).put("kind", kind).put("at", at).put("from", number)
            .put("name", name ?: JSONObject.NULL).put("text", text ?: JSONObject.NULL).put("tag", tag ?: JSONObject.NULL)
            .put("code", code ?: JSONObject.NULL).put("note", note ?: JSONObject.NULL)
            .put("logo", logo?.takeIf { LOGO.matches(it) } ?: JSONObject.NULL)
        val enqueue = {
            synchronized(qLock) {
                val q = readQueue(); q.put(e)
                writeQueue(if (q.length() > MAX_QUEUE) JSONArray().also { n -> for (i in q.length() - MAX_QUEUE until q.length()) n.put(q.get(i)) } else q)
            }
            refresh()
            // Страховка: если процесс завершится посреди отправки, очередь дошлёт задача JobScheduler.
            schedule()
        }
        val main = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        if (!main) enqueue()
        Graph.scope.launch(Dispatchers.IO) {
            if (main) enqueue()
            flush()
        }
        return true
    }

    /** Включён ли этот вид событий в «Что отправлять». */
    fun wants(kind: String, tag: String? = null): Boolean {
        val p = _state.value.prefs
        return when (kind) {
            "sms" -> when (tag) { "code" -> p.codes; "spam" -> p.spam; else -> p.sms }
            "call" -> p.calls
            "missed" -> p.missed
            else -> false
        }
    }

    private fun readQueue(): JSONArray = runCatching { JSONArray(queueFile.readText()) }.getOrElse { JSONArray() }
    private fun writeQueue(a: JSONArray) {
        if (a.length() == 0) { queueFile.delete(); return }
        val tmp = File(queueFile.path + ".tmp"); tmp.writeText(a.toString()); tmp.renameTo(queueFile)
    }

    /** Отправить очередь. true — очередь пуста (или отправлять некуда). */
    suspend fun flush(): Boolean = sendLock.withLock {
        withContext(Dispatchers.IO) {
            if (!_state.value.linked) return@withContext true
            val now = System.currentTimeMillis()
            val batch = synchronized(qLock) {
                val keep = JSONArray()
                for (e in readQueue().objects()) {
                    val age = now - e.optLong("at")
                    if (age > MAX_AGE_MS || (e.optString("kind") == "call" && age > CALL_TTL_MS)) continue
                    keep.put(e)
                }
                writeQueue(keep); keep
            }
            if (batch.length() == 0) { refresh(); return@withContext true }
            try {
                for (part in batch.objects().chunked(100)) {
                    call("/api/v1/events", JSONObject().put("events", JSONArray(part)))
                    val ids = part.map { it.getString("id") }.toHashSet()
                    synchronized(qLock) { writeQueue(JSONArray(readQueue().objects().filter { it.getString("id") !in ids })) }
                }
                prefs.edit().putLong("last_ok", System.currentTimeMillis()).remove("last_error").apply()
                refresh(); true
            } catch (e: Exception) {
                Log.i(TAG, "send failed: " + e.javaClass.simpleName)
                fail(if (e is PcAuthError) e.message!! else netError(e))
                if (e !is PcAuthError) schedule()
                false
            }
        }
    }

    /** Повторить, когда появится сеть (с нарастающей паузой). */
    private fun schedule() {
        val js = app.getSystemService(JobScheduler::class.java) ?: return
        if (js.getPendingJob(JOB_ID) != null) return
        runCatching { js.schedule(JobInfo.Builder(JOB_ID, ComponentName(app, PcSendJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(30_000)
            .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build()) }
    }
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

/** Повторная отправка очереди, когда есть сеть. */
class PcSendJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Graph.scope.launch { val done = PcLink.flush(); jobFinished(params, !done) }
        return true
    }
    override fun onStopJob(params: JobParameters) = true
}
