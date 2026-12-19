package app.phoneapps.sms.data

import android.content.Context
import android.net.Uri
import app.phoneapps.sms.Graph
import app.phoneapps.sms.notify.SenderSounds
import app.phoneapps.sms.ui.Look
import app.phoneapps.sms.ui.Looks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

/**
 * «Резервная копия настроек»: файл .json, который пользователь сам выбирает в системном окне.
 * Без сети и без новых разрешений. Формат и разбор — SmsBackupFormat.
 */
object SettingsBackup {
    private const val MAX_BYTES = 8 * 1024 * 1024
    private val lock = Mutex()
    private val _imported = MutableStateFlow(0)
    /** Растёт после каждого импорта: экраны перечитывают списки. */
    val imported: StateFlow<Int> get() = _imported

    fun fileName(): String = SmsBackupFormat.fileName(LocalDate.now())

    class Saved(val senders: Int, val sounds: Int, val looks: Int)

    suspend fun export(ctx: Context, out: Uri): Saved = withContext(Dispatchers.IO) {
        val s = Graph.settings.current()
        val senders = Graph.store.senderPrefs()
        val sounds = Graph.store.sounds()
        val looks = Looks.all.value
        val text = SmsBackupFormat.encode(s, senders, sounds, looks, OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString())
        val os = ctx.contentResolver.openOutputStream(out) ?: error("нет доступа к файлу")
        os.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        Saved(senders.size, sounds.size, looks.values.count { it.color != null || it.icon != null || it.emoji != null })
    }

    /** Прочитать и проверить файл; ничего не меняет. Ошибка — BackupException с текстом для пользователя. */
    suspend fun read(ctx: Context, uri: Uri): SmsBackup = withContext(Dispatchers.IO) {
        val bytes = try {
            ctx.contentResolver.openInputStream(uri)?.use { readLimited(it) }
        } catch (e: BackupException) { throw e } catch (e: Exception) { null }
        SmsBackupFormat.decode((bytes ?: throw BackupException("Не получилось прочитать файл")).toString(Charsets.UTF_8))
    }

    /** Применить файл. Если запись сорвётся посередине — вернуть всё как было до импорта. */
    suspend fun apply(ctx: Context, b: SmsBackup) = withContext(Dispatchers.IO) {
        lock.withLock {
            val store = Graph.store
            val before = Snapshot(Graph.settings.current(), store.senderPrefs(), store.sounds(), Looks.all.value)
            val channels = HashSet<String>()
            try {
                val unused = try {
                    b.settings?.let { p -> Graph.settings.update { p.applyTo(it) } }
                    channels += store.replaceRules(b.senders, b.sounds)
                    b.looks?.let { Looks.replaceAll(SmsBackupFormat.mergeLooks(Looks.all.value, it)) } ?: emptyList()
                } catch (t: Throwable) {
                    runCatching {
                        Graph.settings.update { before.settings }
                        channels += store.replaceRules(before.senders, before.sounds)
                        Looks.replaceAll(before.looks)
                    }
                    throw t
                }
                // Фото, заменённые значком или эмодзи из файла, удаляются только после удачного импорта.
                unused.forEach { runCatching { File(it).delete() } }
            } finally {
                // Звук канала Android не меняется: старые каналы убираем, новые создадутся с нужным звуком.
                runCatching { SenderSounds.forgetChannels(ctx, channels) }
                Graph.repo.requestRefresh()
                _imported.update { it + 1 }
            }
        }
    }

    private class Snapshot(val settings: AppSettings, val senders: Map<String, SenderPref>, val sounds: List<SenderSound>, val looks: Map<String, Look>)

    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_BYTES) throw BackupException("Файл слишком большой для файла настроек")
        }
        return out.toByteArray()
    }
}
