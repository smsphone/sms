package app.phoneapps.sms.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp

/** Логотипы банков из assets/logos (192×192 PNG). Берутся из APK, сети не нужно. */
object BankLogos {
    private val cache = LruCache<String, ImageBitmap>(48)
    private val missing = HashSet<String>()
    fun load(ctx: Context, path: String): ImageBitmap? {
        cache.get(path)?.let { return it }
        if (path in missing) return null
        val img = runCatching { ctx.assets.open(path).use { BitmapFactory.decodeStream(it) }?.asImageBitmap() }.getOrNull()
        if (img == null) missing += path else cache.put(path, img)
        return img
    }
}

/** Логотип банка в круге; false, если логотипа нет (тогда рисуется обычный значок). */
@Composable
fun BankLogo(path: String?, size: Dp): Boolean {
    if (path == null) return false
    val ctx = LocalContext.current
    val img = remember(path) { BankLogos.load(ctx, path) } ?: return false
    Box(Modifier.size(size).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) {
        Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
    return true
}
