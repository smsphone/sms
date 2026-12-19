package app.phoneapps.sms.ui

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.LruCache
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Audiotrack
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.phoneapps.sms.BuildConfig
import app.phoneapps.sms.data.MmsInfo
import app.phoneapps.sms.data.MmsPart
import app.phoneapps.sms.receive.MmsDownloader
import app.phoneapps.sms.receive.MmsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Картинки и вложения MMS. Читаются только части из системной базы (content://mms/part/ID) — чужие файлы и пути
 * не открываются. Картинки декодируются с уменьшением (inSampleSize) и проверкой размеров, поэтому огромная
 * или испорченная картинка не съест память.
 */
object MmsMedia {
    /** Картинка больше этого по любой стороне не декодируется вовсе. */
    private const val MAX_SIDE = 16_384
    private val PART_URI: Uri = Uri.parse("content://mms/part")
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun partUri(id: Long): Uri = ContentUris.withAppendedId(PART_URI, id)

    /**
     * Картинка части MMS, большая сторона не больше maxPx (с поворотом по EXIF). null — не картинка, испорчена
     * или слишком большая. cache — держать в памяти (миниатюры); полноэкранные не кешируются.
     */
    fun bitmap(ctx: Context, partId: Long, maxPx: Int, cache: Boolean = true): Bitmap? {
        if (BuildConfig.DEMO || partId < 0) return null
        val key = "$partId/$maxPx"
        if (cache) this.cache.get(key)?.let { return it }
        val b = runCatching { decode(ctx, partUri(partId), maxPx.coerceIn(64, 4096)) }.getOrNull() ?: return null
        if (cache) this.cache.put(key, b)
        return b
    }

    private fun decode(ctx: Context, uri: Uri, maxPx: Int): Bitmap? {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0 || w > MAX_SIDE || h > MAX_SIDE) return null
        var sample = 1
        while (maxOf(w, h) / sample > maxPx) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val rotation = runCatching {
            cr.openInputStream(uri)?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            }
        }.getOrNull() ?: 0
        if (rotation == 0) return bmp
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    /**
     * Открыть картинку, видео или аудио в другом приложении (по выбору пользователя). Право чтения выдаётся
     * только на эту часть; прочие вложения (программы, документы) не открываются вовсе.
     */
    fun open(ctx: Context, part: MmsPart) {
        if (BuildConfig.DEMO || !(part.isImage || part.isVideo || part.isAudio)) return
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(partUri(part.id), part.type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { ctx.startActivity(Intent.createChooser(view, null)) }
            .onFailure { Toast.makeText(ctx, "Не удалось открыть вложение", Toast.LENGTH_SHORT).show() }
    }

    fun size(bytes: Long): String = when {
        bytes <= 0 -> ""
        bytes < 1024 -> "$bytes Б"
        bytes < 1024 * 1024 -> ((bytes + 512) / 1024).toString() + " КБ"
        else -> String.format(java.util.Locale.forLanguageTag("ru"), "%.1f МБ", bytes / 1048576.0)
    }
}

/** Вложения MMS в пузыре (картинки миниатюрами, видео и аудио строкой) или «не загружено» с кнопкой. */
@Composable
fun MmsAttachments(info: MmsInfo, onLong: () -> Unit) {
    val ctx = LocalContext.current
    var full by remember { mutableStateOf<MmsPart?>(null) }
    if (info.pending) { MmsPending(info, onLong); return }
    if (info.parts.isEmpty()) return
    Column(Modifier.padding(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (p in info.parts) when {
            p.isImage -> MmsThumb(p, onClick = { full = p }, onLong = onLong)
            p.isVideo -> AttachmentRow(Icons.Outlined.PlayCircle, "Видео", p.name, onClick = { MmsMedia.open(ctx, p) }, onLong = onLong)
            p.isAudio -> AttachmentRow(Icons.Outlined.Audiotrack, "Аудио", p.name, onClick = { MmsMedia.open(ctx, p) }, onLong = onLong)
            else -> AttachmentRow(Icons.Outlined.AttachFile, "Вложение " + p.type, (p.name?.let { "«$it» · " } ?: "") + "не открывается", onClick = null, onLong = onLong)
        }
    }
    full?.let { p -> ImageViewer(p, onDismiss = { full = null }) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MmsThumb(part: MmsPart, onClick: () -> Unit, onLong: () -> Unit) {
    val ctx = LocalContext.current
    val px = with(LocalDensity.current) { 260.dp.roundToPx() }
    var bmp by remember(part.id) { mutableStateOf<ImageBitmap?>(null) }
    var loaded by remember(part.id) { mutableStateOf(false) }
    LaunchedEffect(part.id) {
        bmp = withContext(Dispatchers.IO) { MmsMedia.bitmap(ctx, part.id, px)?.asImageBitmap() }
        loaded = true
    }
    val mod = Modifier.clip(RoundedCornerShape(14.dp)).combinedClickable(onClick = onClick, onLongClick = onLong)
    val b = bmp
    if (b != null) {
        Image(b, contentDescription = "Фото", contentScale = ContentScale.Fit, modifier = mod.widthIn(max = 260.dp).heightIn(max = 340.dp))
    } else {
        Box(mod.size(160.dp, 120.dp).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(if (loaded) Icons.Outlined.BrokenImage else Icons.Outlined.Image, if (loaded) "Не удалось показать фото" else "Фото",
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AttachmentRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String?, onClick: (() -> Unit)?, onLong: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(12.dp)).combinedClickable(onClick = { onClick?.invoke() }, onLongClick = onLong)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, modifier = Modifier.size(28.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.widthIn(max = 220.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!sub.isNullOrBlank()) Text(sub, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = LocalContentColor.current.copy(alpha = 0.75f))
        }
    }
}

/** MMS ещё не загружено: размер, состояние и кнопка «Загрузить» (если загрузка не идёт прямо сейчас). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MmsPending(info: MmsInfo, onLong: () -> Unit) {
    val ctx = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val downloading = info.state == MmsStore.ST_DOWNLOADING && info.started > 0 && now - info.started < MmsDownloader.STALE_MS
    // Пока идёт загрузка, раз в полминуты проверяем, не зависла ли она (тогда снова нужна кнопка).
    LaunchedEffect(downloading) { while (downloading) { delay(30_000); now = System.currentTimeMillis() } }
    val expired = info.expiry in 1 until now
    val state = when {
        downloading -> "Загрузка…"
        info.state == MmsStore.ST_PERMANENT_FAILURE -> "Не удалось загрузить: сервер оператора отказал"
        expired -> "Не загружено. Срок хранения у оператора, похоже, истёк"
        info.state == MmsStore.ST_TRANSIENT_FAILURE -> "Не загружено: нет связи с сервером MMS. Нужна мобильная сеть"
        else -> "Ещё не загружено"
    }
    Column(Modifier.combinedClickable(onClick = {}, onLongClick = onLong).padding(horizontal = 14.dp, vertical = 10.dp).widthIn(max = 280.dp)) {
        Text(listOf("MMS", MmsMedia.size(info.size)).filter { it.isNotEmpty() }.joinToString(" · "), style = MaterialTheme.typography.titleSmall)
        Text(state, style = MaterialTheme.typography.bodySmall, color = LocalContentColor.current.copy(alpha = 0.8f))
        if (downloading) LinearProgressIndicator(Modifier.padding(top = 8.dp).width(160.dp))
        else TextButton(onClick = { MmsDownloader.manual(ctx, info.rowId) }, modifier = Modifier.padding(top = 2.dp)) {
            Icon(Icons.Outlined.Download, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Загрузить")
        }
    }
}

/** Картинка на весь экран: касание закрывает, двумя пальцами или двойным касанием — увеличение. */
@Composable
private fun ImageViewer(part: MmsPart, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val ctx = LocalContext.current
        val max = ctx.resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }.coerceAtMost(2048)
        var bmp by remember(part.id) { mutableStateOf<ImageBitmap?>(null) }
        var loaded by remember(part.id) { mutableStateOf(false) }
        LaunchedEffect(part.id) {
            bmp = withContext(Dispatchers.IO) { MmsMedia.bitmap(ctx, part.id, max, cache = false)?.asImageBitmap() }
            loaded = true
        }
        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        Box(
            Modifier.fillMaxSize().background(Color.Black)
                .pointerInput(Unit) { detectTapGestures(onTap = { onDismiss() }, onDoubleTap = { scale = if (scale > 1f) 1f else 2.5f; offset = Offset.Zero }) }
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        offset = if (scale == 1f) Offset.Zero else offset + pan
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val b = bmp
            if (b != null) Image(b, contentDescription = "Фото", contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y })
            else if (loaded) Text("Не удалось показать фото", color = Color.White)
            Row(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp)) {
                IconButton(onClick = { MmsMedia.open(ctx, part) }) { Icon(Icons.Outlined.OpenInNew, "Открыть в другом приложении", tint = Color.White) }
                IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, "Закрыть", tint = Color.White) }
            }
        }
    }
}
