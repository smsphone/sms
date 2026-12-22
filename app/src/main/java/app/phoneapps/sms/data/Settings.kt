package app.phoneapps.sms.data

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class BubbleStyle { TONAL, FILLED }

/** Акцентные цвета для режима без Material You. */
val SEED_COLORS = listOf(
    0xFF4A6FE3.toInt(), // синий
    0xFF00897B.toInt(), // бирюзовый
    0xFF43A047.toInt(), // зелёный
    0xFF7E57C2.toInt(), // фиолетовый
    0xFFD81B60.toInt(), // розовый
    0xFFF4511E.toInt(), // оранжевый
    0xFFFFB300.toInt(), // янтарный
    0xFF607D8B.toInt(), // графит
)

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val seedColor: Int = SEED_COLORS[0],
    val amoled: Boolean = false,
    val fontScale: Float = 1f,
    val bubbleRadius: Int = 20,
    val bubbleStyle: BubbleStyle = BubbleStyle.TONAL,
    val compactList: Boolean = false,
    val showAvatars: Boolean = true,
    val filterEnabled: Boolean = true,
    val notifySpam: Boolean = false,
    val bankBadges: Boolean = true,
    val riskWarnings: Boolean = true,
    val otpCopyAction: Boolean = true,
    val lockScreenPreview: Boolean = false,
    /** Закреплённые чаты: ключи отправителей (Senders.prefKey), вверху списка в порядке закрепления. */
    val pinned: List<String> = emptyList(),
)

private val Context.ds by preferencesDataStore("settings")

class SettingsRepo(private val ctx: Context) {
    private object K {
        val theme = stringPreferencesKey("theme")
        val dyn = booleanPreferencesKey("dynamic")
        val seed = intPreferencesKey("seed")
        val amoled = booleanPreferencesKey("amoled")
        val font = floatPreferencesKey("font")
        val radius = intPreferencesKey("radius")
        val bubble = stringPreferencesKey("bubble")
        val compact = booleanPreferencesKey("compact")
        val avatars = booleanPreferencesKey("avatars")
        val filter = booleanPreferencesKey("filter")
        val notifySpam = booleanPreferencesKey("notify_spam")
        val bank = booleanPreferencesKey("bank_badges")
        val risk = booleanPreferencesKey("risk")
        val otp = booleanPreferencesKey("otp_copy")
        val lock = booleanPreferencesKey("lock_preview")
        val pinned = stringPreferencesKey("pinned")
    }

    val flow: Flow<AppSettings> = ctx.ds.data.catch { emit(emptyPreferences()) }.map { read(it) }

    suspend fun current(): AppSettings = flow.first()

    suspend fun update(f: (AppSettings) -> AppSettings) {
        ctx.ds.edit { p -> write(p, f(read(p))) }
    }

    private fun read(p: Preferences): AppSettings {
        val d = AppSettings()
        return AppSettings(
            themeMode = p[K.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: d.themeMode,
            dynamicColor = p[K.dyn] ?: d.dynamicColor,
            seedColor = p[K.seed] ?: d.seedColor,
            amoled = p[K.amoled] ?: d.amoled,
            fontScale = p[K.font] ?: d.fontScale,
            bubbleRadius = p[K.radius] ?: d.bubbleRadius,
            bubbleStyle = p[K.bubble]?.let { runCatching { BubbleStyle.valueOf(it) }.getOrNull() } ?: d.bubbleStyle,
            compactList = p[K.compact] ?: d.compactList,
            showAvatars = p[K.avatars] ?: d.showAvatars,
            filterEnabled = p[K.filter] ?: d.filterEnabled,
            notifySpam = p[K.notifySpam] ?: d.notifySpam,
            bankBadges = p[K.bank] ?: d.bankBadges,
            riskWarnings = p[K.risk] ?: d.riskWarnings,
            otpCopyAction = p[K.otp] ?: d.otpCopyAction,
            lockScreenPreview = p[K.lock] ?: d.lockScreenPreview,
            pinned = p[K.pinned]?.split('\n')?.filter { it.isNotBlank() } ?: d.pinned,
        )
    }

    private fun write(p: MutablePreferences, s: AppSettings) {
        p[K.theme] = s.themeMode.name
        p[K.dyn] = s.dynamicColor
        p[K.seed] = s.seedColor
        p[K.amoled] = s.amoled
        p[K.font] = s.fontScale
        p[K.radius] = s.bubbleRadius
        p[K.bubble] = s.bubbleStyle.name
        p[K.compact] = s.compactList
        p[K.avatars] = s.showAvatars
        p[K.filter] = s.filterEnabled
        p[K.notifySpam] = s.notifySpam
        p[K.bank] = s.bankBadges
        p[K.risk] = s.riskWarnings
        p[K.otp] = s.otpCopyAction
        p[K.lock] = s.lockScreenPreview
        p[K.pinned] = s.pinned.joinToString("\n")
    }
}
