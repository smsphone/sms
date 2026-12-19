package app.phoneapps.sms.ui.theme

import android.annotation.SuppressLint
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import app.phoneapps.sms.data.AppSettings
import app.phoneapps.sms.data.ThemeMode
import com.google.android.material.color.utilities.Hct
import com.google.android.material.color.utilities.TonalPalette

@Composable
fun isDark(s: AppSettings) = when (s.themeMode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

@Composable
fun AppTheme(s: AppSettings, content: @Composable () -> Unit) {
    val dark = isDark(s)
    val ctx = LocalContext.current
    val base = if (s.dynamicColor && Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    } else remember(s.seedColor, dark) { seedScheme(s.seedColor, dark) }
    val scheme = if (dark && s.amoled) base.copy(
        background = Color.Black, surface = Color.Black, surfaceDim = Color.Black,
        surfaceContainerLowest = Color.Black, surfaceContainerLow = Color(0xFF0B0B0C),
        surfaceContainer = Color(0xFF121214), surfaceContainerHigh = Color(0xFF1A1A1D),
        surfaceContainerHighest = Color(0xFF232327),
    ) else base
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale * s.fontScale)) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}

/** Схема Material 3 из одного акцентного цвета (те же тона, что у Material You). */
@SuppressLint("RestrictedApi")
fun seedScheme(seed: Int, dark: Boolean): ColorScheme {
    val hct = Hct.fromInt(seed)
    val h = hct.hue
    val p = TonalPalette.fromHueAndChroma(h, maxOf(hct.chroma, 48.0))
    val s = TonalPalette.fromHueAndChroma(h, 16.0)
    val t = TonalPalette.fromHueAndChroma((h + 60.0) % 360.0, 24.0)
    val n = TonalPalette.fromHueAndChroma(h, 4.0)
    val nv = TonalPalette.fromHueAndChroma(h, 8.0)
    val e = TonalPalette.fromHueAndChroma(25.0, 84.0)
    fun TonalPalette.c(tone: Int) = Color(this.tone(tone))
    return if (!dark) lightColorScheme(
        primary = p.c(40), onPrimary = p.c(100), primaryContainer = p.c(90), onPrimaryContainer = p.c(10), inversePrimary = p.c(80),
        secondary = s.c(40), onSecondary = s.c(100), secondaryContainer = s.c(90), onSecondaryContainer = s.c(10),
        tertiary = t.c(40), onTertiary = t.c(100), tertiaryContainer = t.c(90), onTertiaryContainer = t.c(10),
        background = n.c(98), onBackground = n.c(10), surface = n.c(98), onSurface = n.c(10),
        surfaceVariant = nv.c(90), onSurfaceVariant = nv.c(30), surfaceTint = p.c(40),
        inverseSurface = n.c(20), inverseOnSurface = n.c(95),
        error = e.c(40), onError = e.c(100), errorContainer = e.c(90), onErrorContainer = e.c(10),
        outline = nv.c(50), outlineVariant = nv.c(80), scrim = Color.Black,
        surfaceBright = n.c(98), surfaceDim = n.c(87), surfaceContainerLowest = n.c(100), surfaceContainerLow = n.c(96),
        surfaceContainer = n.c(94), surfaceContainerHigh = n.c(92), surfaceContainerHighest = n.c(90),
    ) else darkColorScheme(
        primary = p.c(80), onPrimary = p.c(20), primaryContainer = p.c(30), onPrimaryContainer = p.c(90), inversePrimary = p.c(40),
        secondary = s.c(80), onSecondary = s.c(20), secondaryContainer = s.c(30), onSecondaryContainer = s.c(90),
        tertiary = t.c(80), onTertiary = t.c(20), tertiaryContainer = t.c(30), onTertiaryContainer = t.c(90),
        background = n.c(6), onBackground = n.c(90), surface = n.c(6), onSurface = n.c(90),
        surfaceVariant = nv.c(30), onSurfaceVariant = nv.c(80), surfaceTint = p.c(80),
        inverseSurface = n.c(90), inverseOnSurface = n.c(20),
        error = e.c(80), onError = e.c(20), errorContainer = e.c(30), onErrorContainer = e.c(90),
        outline = nv.c(60), outlineVariant = nv.c(30), scrim = Color.Black,
        surfaceBright = n.c(24), surfaceDim = n.c(6), surfaceContainerLowest = n.c(4), surfaceContainerLow = n.c(10),
        surfaceContainer = n.c(12), surfaceContainerHigh = n.c(17), surfaceContainerHighest = n.c(22),
    )
}
