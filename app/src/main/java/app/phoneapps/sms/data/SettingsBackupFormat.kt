package app.phoneapps.sms.data

import app.phoneapps.sms.ui.Look
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.LocalDate

/** Файл настроек не подходит: текст для пользователя. */
class BackupException(message: String) : Exception(message)

/** Поля настроек из файла: применяются только они, остальные остаются как есть. */
class SettingsPatch(val fields: List<String>, private val f: (AppSettings) -> AppSettings) {
    fun applyTo(s: AppSettings): AppSettings = f(s)
}

/**
 * Разобранный файл настроек. null — раздела в файле нет: при импорте он не трогается.
 * sounds — ver всегда 0 (версию канала уведомлений назначает телефон); looks — без фото.
 */
class SmsBackup(
    val exportedAt: String? = null,
    val settings: SettingsPatch? = null,
    val senders: Map<String, SenderPref>? = null,
    val sounds: List<SenderSound>? = null,
    val looks: Map<String, Look>? = null,
)

/**
 * Формат файла «Экспорт настроек» сообщений, без Android:
 * {app, schema_version, exported_at, settings:{…}, local:{senders, sounds, looks}}.
 * Не входят: сами SMS и пометки отдельных сообщений (привязаны к id сообщения в системной базе), фото.
 */
object SmsBackupFormat {
    const val APP = "app.phoneapps.sms"
    const val SCHEMA = 1

    fun fileName(date: LocalDate): String = "Сообщения-настройки-$date.json"

    private class Field(val name: String, val write: (AppSettings, JSONObject) -> Unit, val read: (Any, AppSettings) -> AppSettings?)

    private fun bool(name: String, get: (AppSettings) -> Boolean, set: (AppSettings, Boolean) -> AppSettings) =
        Field(name, { s, o -> o.put(name, get(s)) }, { v, s -> (v as? Boolean)?.let { set(s, it) } })

    private val FIELDS: List<Field> = listOf(
        Field("themeMode", { s, o -> o.put("themeMode", s.themeMode.name) },
            { v, s -> ThemeMode.entries.firstOrNull { it.name == v }?.let { s.copy(themeMode = it) } }),
        bool("dynamicColor", { it.dynamicColor }) { s, v -> s.copy(dynamicColor = v) },
        Field("seedColor", { s, o -> o.put("seedColor", colorHex(s.seedColor)) }, { v, s -> asColor(v)?.let { s.copy(seedColor = it) } }),
        bool("amoled", { it.amoled }) { s, v -> s.copy(amoled = v) },
        Field("fontScale", { s, o -> o.put("fontScale", s.fontScale.toString().toDouble()) },
            { v, s -> (v as? Number)?.toFloat()?.takeIf { it in 0.5f..2f }?.let { s.copy(fontScale = it) } }),
        Field("bubbleRadius", { s, o -> o.put("bubbleRadius", s.bubbleRadius) },
            { v, s -> asInt(v)?.takeIf { it in 0..48 }?.let { s.copy(bubbleRadius = it) } }),
        Field("bubbleStyle", { s, o -> o.put("bubbleStyle", s.bubbleStyle.name) },
            { v, s -> BubbleStyle.entries.firstOrNull { it.name == v }?.let { s.copy(bubbleStyle = it) } }),
        bool("compactList", { it.compactList }) { s, v -> s.copy(compactList = v) },
        bool("showAvatars", { it.showAvatars }) { s, v -> s.copy(showAvatars = v) },
        bool("filterEnabled", { it.filterEnabled }) { s, v -> s.copy(filterEnabled = v) },
        bool("notifySpam", { it.notifySpam }) { s, v -> s.copy(notifySpam = v) },
        bool("bankBadges", { it.bankBadges }) { s, v -> s.copy(bankBadges = v) },
        bool("riskWarnings", { it.riskWarnings }) { s, v -> s.copy(riskWarnings = v) },
        bool("otpCopyAction", { it.otpCopyAction }) { s, v -> s.copy(otpCopyAction = v) },
        bool("lockScreenPreview", { it.lockScreenPreview }) { s, v -> s.copy(lockScreenPreview = v) },
        Field("pinned", { s, o -> o.put("pinned", JSONArray(s.pinned)) }, { v, s ->
            (v as? JSONArray)?.let { a -> (0 until a.length()).mapNotNull { (a.opt(it) as? String)?.replace("\n", "")?.takeIf { k -> k.isNotBlank() } }.distinct() }
                ?.let { s.copy(pinned = it) }
        }),
    )

    /** Имена полей настроек в файле (для теста: ни одно поле AppSettings не забыто). */
    val settingsFields: List<String> get() = FIELDS.map { it.name }

    fun encode(
        settings: AppSettings,
        senders: Map<String, SenderPref>,
        sounds: List<SenderSound>,
        looks: Map<String, Look>,
        exportedAt: String,
    ): String {
        val s = JSONObject().also { o -> FIELDS.forEach { it.write(settings, o) } }
        val sd = JSONObject()
        for ((k, p) in senders.toSortedMap()) if (p.trusted || p.allSpam) sd.put(k, JSONObject().put("trusted", p.trusted).put("all_spam", p.allSpam))
        val snd = JSONArray()
        sounds.forEach { snd.put(JSONObject().put("key", it.key).put("uri", it.uri).put("label", it.label)) }
        val lk = JSONObject()
        for ((k, l) in looks.toSortedMap()) {
            val o = JSONObject()
            l.color?.let { o.put("color", colorHex(it)) }
            l.icon?.let { o.put("icon", it) }
            l.emoji?.let { o.put("emoji", it) }
            if (o.length() > 0) lk.put(k, o) // только фото — в файл не попадает
        }
        val local = JSONObject().put("senders", sd).put("sounds", snd).put("looks", lk)
        return JSONObject().put("app", APP).put("schema_version", SCHEMA).put("exported_at", exportedAt)
            .put("settings", s).put("local", local).toString(2)
    }

    /** Разбор файла. Неизвестные поля пропускаются, неверные значения — тоже (это поле останется как есть). */
    fun decode(text: String): SmsBackup {
        val root = try { JSONObject(text) } catch (e: JSONException) { throw BackupException("Файл повреждён или это не файл настроек") }
        val app = root.opt("app") as? String ?: throw BackupException("Это не файл настроек")
        if (app != APP) throw BackupException("Этот файл — настройки другого приложения ($app)")
        val ver = asInt(root.opt("schema_version")) ?: throw BackupException("В файле нет версии формата")
        if (ver > SCHEMA) throw BackupException("Файл сделан более новой версией приложения: обновите приложение")
        if (ver < 1) throw BackupException("Неизвестная версия формата: $ver")
        val so = root.opt("settings") as? JSONObject
        val local = root.opt("local") as? JSONObject
        if (so == null && local == null) throw BackupException("В файле нет настроек")

        val settings = so?.let { o ->
            val present = FIELDS.filter { f -> o.opt(f.name)?.let { f.read(it, AppSettings()) } != null }
            SettingsPatch(present.map { it.name }) { base -> present.fold(base) { s, f -> f.read(o.get(f.name), s) ?: s } }
        }
        val senders = (local?.opt("senders") as? JSONObject)?.let { o ->
            val out = LinkedHashMap<String, SenderPref>()
            for (k in o.keys()) {
                val v = o.opt(k) as? JSONObject ?: continue
                val p = SenderPref(v.opt("trusted") == true, v.opt("all_spam") == true)
                if (k.isNotBlank() && (p.trusted || p.allSpam)) out[k] = p
            }
            out
        }
        val sounds = (local?.opt("sounds") as? JSONArray)?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val o = a.opt(i) as? JSONObject ?: return@mapNotNull null
                val key = (o.opt("key") as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val uri = o.opt("uri") as? String ?: return@mapNotNull null
                SenderSound(key, uri, 0, o.opt("label") as? String ?: key)
            }.distinctBy { it.key }
        }
        val looks = (local?.opt("looks") as? JSONObject)?.let { readLooks(it) }
        return SmsBackup(root.opt("exported_at") as? String, settings, senders, sounds, looks)
    }

    /** Краткий перечень для диалога «Заменить текущие настройки?». */
    fun summary(b: SmsBackup): List<String> = buildList {
        b.exportedAt?.let { add("Файл от " + it.take(16).replace('T', ' ')) }
        b.settings?.let { add("Параметры настроек: " + it.fields.size) }
        b.senders?.let { m -> add("Правила отправителей: " + m.size + " (доверенных — " + m.values.count { it.trusted } + ", в чёрном списке — " + m.values.count { it.allSpam } + ")") }
        b.sounds?.let { add("Свои звуки отправителей: " + it.size) }
        b.looks?.let { add("Иконки и цвета отправителей: " + it.size) }
    }

    /** Доверенные отправители («Это мой банк») из файла: адреса по алфавиту. */
    fun trusted(b: SmsBackup): List<String> = b.senders.orEmpty().filterValues { it.trusted }.keys.sorted()

    /** Импорт включит показ текста SMS на экране блокировки (сейчас выключен). */
    fun enablesLockScreenText(b: SmsBackup, current: AppSettings): Boolean =
        !current.lockScreenPreview && b.settings?.applyTo(current)?.lockScreenPreview == true

    /**
     * Оформление после импорта: записи из файла заменяют текущие. Фото в файл не входят,
     * поэтому своё фото отправителя остаётся, если в файле для него нет значка или эмодзи.
     */
    fun mergeLooks(current: Map<String, Look>, imported: Map<String, Look>): Map<String, Look> {
        val out = LinkedHashMap<String, Look>()
        for ((k, l) in current) if (l.image != null && k !in imported) out[k] = l
        for ((k, l) in imported) {
            val img = current[k]?.image?.takeIf { l.icon == null && l.emoji == null }
            val next = l.copy(image = img)
            if (!next.isEmpty) out[k] = next
        }
        return out
    }

    private fun readLooks(o: JSONObject): Map<String, Look> {
        val out = LinkedHashMap<String, Look>()
        for (k in o.keys()) {
            val v = o.opt(k) as? JSONObject ?: continue
            if (k.isBlank()) continue
            val look = Look(
                color = v.opt("color")?.let { asColor(it) },
                icon = (v.opt("icon") as? String)?.takeIf { it.isNotBlank() },
                emoji = (v.opt("emoji") as? String)?.takeIf { it.isNotBlank() }?.take(8),
            )
            if (!look.isEmpty) out[k] = look
        }
        return out
    }

    private fun colorHex(c: Int) = String.format(java.util.Locale.ROOT, "#%08X", c)

    /** Цвет: «#AARRGGBB», «#RRGGBB» или число. */
    private fun asColor(v: Any): Int? = when (v) {
        is String -> {
            val hex = v.removePrefix("#")
            hex.takeIf { it.length == 6 || it.length == 8 }?.toLongOrNull(16)?.let { (if (hex.length == 6) it or 0xFF000000L else it).toInt() }
        }
        else -> asInt(v)
    }

    private fun asInt(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> v.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        is Number -> v.toDouble().takeIf { it == Math.floor(it) && it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt()
        else -> null
    }
}
