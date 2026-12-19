package app.phoneapps.sms.ui

import androidx.lifecycle.compose.collectAsStateWithLifecycle

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** Своё оформление контакта или отправителя: цвет и одно из — значок, эмодзи, фото. Хранится только на телефоне. */
data class Look(val color: Int? = null, val icon: String? = null, val emoji: String? = null, val image: String? = null) {
    val isEmpty get() = color == null && icon == null && emoji == null && image == null
}

val LOOK_COLORS: List<Int> = listOf(
    0xFFE53935, 0xFFD81B60, 0xFF8E24AA, 0xFF5E35B1, 0xFF3949AB, 0xFF1E88E5, 0xFF039BE5, 0xFF00ACC1,
    0xFF00897B, 0xFF43A047, 0xFF7CB342, 0xFFC0CA33, 0xFFFDD835, 0xFFFFB300, 0xFFFB8C00, 0xFFF4511E,
    0xFF6D4C41, 0xFF757575, 0xFF546E7A, 0xFF212121,
).map { it.toInt() }

val LOOK_ICONS: List<Pair<String, ImageVector>> = listOf(
    "person" to Icons.Rounded.Person, "face" to Icons.Rounded.Face, "favorite" to Icons.Rounded.Favorite, "star" to Icons.Rounded.Star,
    "home" to Icons.Rounded.Home, "work" to Icons.Rounded.Work, "school" to Icons.Rounded.School, "child" to Icons.Rounded.ChildCare,
    "elderly" to Icons.Rounded.Elderly, "pets" to Icons.Rounded.Pets, "hospital" to Icons.Rounded.LocalHospital, "medical" to Icons.Rounded.MedicalServices,
    "bank" to Icons.Rounded.AccountBalance, "card" to Icons.Rounded.CreditCard, "savings" to Icons.Rounded.Savings, "shop" to Icons.Rounded.ShoppingCart,
    "store" to Icons.Rounded.Storefront, "delivery" to Icons.Rounded.LocalShipping, "food" to Icons.Rounded.Restaurant, "cafe" to Icons.Rounded.LocalCafe,
    "car" to Icons.Rounded.DirectionsCar, "taxi" to Icons.Rounded.LocalTaxi, "train" to Icons.Rounded.Train, "flight" to Icons.Rounded.Flight,
    "build" to Icons.Rounded.Build, "bolt" to Icons.Rounded.Bolt, "wifi" to Icons.Rounded.Wifi, "phone" to Icons.Rounded.Phone,
    "mail" to Icons.Rounded.Email, "chat" to Icons.Rounded.Chat, "music" to Icons.Rounded.MusicNote, "game" to Icons.Rounded.SportsEsports,
    "sport" to Icons.Rounded.SportsSoccer, "fitness" to Icons.Rounded.FitnessCenter, "cake" to Icons.Rounded.Cake, "party" to Icons.Rounded.Celebration,
    "shield" to Icons.Rounded.Shield, "lock" to Icons.Rounded.Lock, "gov" to Icons.Rounded.Gavel, "warning" to Icons.Rounded.Warning,
    "block" to Icons.Rounded.Block, "spam" to Icons.Rounded.Report, "robot" to Icons.Rounded.SmartToy, "support" to Icons.Rounded.SupportAgent,
)
private val ICON_MAP = LOOK_ICONS.toMap()

val LOOK_EMOJI = listOf(
    "😀", "😎", "🥰", "😇", "🤓", "🤠", "👶", "👧", "👦", "👩", "👨", "👵", "👴", "❤️", "💙", "💚", "⭐", "🔥", "🌸", "🌈",
    "🐱", "🐶", "🦊", "🐻", "🐼", "🐰", "🏠", "💼", "🏦", "💳", "🛒", "🚕", "✈️", "🍕", "☕", "🎵", "⚽", "🎮", "🎂", "🎁",
    "🩺", "💊", "📦", "🔧", "📞", "📩", "🛡️", "⚠️", "🚫", "🤖",
)

object Looks {
    private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "looks.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) = db.execSQL("CREATE TABLE looks(k TEXT PRIMARY KEY, color INTEGER, icon TEXT, emoji TEXT, image TEXT)")
        override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}
    }
    private var db: Db? = null
    private lateinit var dir: File
    private val _all = MutableStateFlow<Map<String, Look>>(emptyMap())
    val all: StateFlow<Map<String, Look>> get() = _all
    private val images = LruCache<String, ImageBitmap>(64)
    /** Все записи в базу и файлы — в одном фоновом потоке, по порядку; экран меняется сразу через _all. */
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()

    fun init(ctx: Context) {
        if (db != null) return
        db = Db(ctx.applicationContext)
        dir = File(ctx.filesDir, "looks").apply { mkdirs() }
        val d = db!!
        io.execute {
            val loaded = d.readableDatabase.rawQuery("SELECT k,color,icon,emoji,image FROM looks", null).use { c ->
                buildMap { while (c.moveToNext()) put(c.getString(0), Look(if (c.isNull(1)) null else c.getInt(1), c.getString(2), c.getString(3), c.getString(4))) }
            }
            _all.value = loaded + _all.value
        }
    }

    fun get(key: String): Look? = _all.value[key]

    fun set(key: String, look: Look) {
        val old = _all.value[key]
        val drop = old?.image?.takeIf { it != look.image }
        drop?.let { images.remove(it) }
        _all.value = if (look.isEmpty) _all.value - key else _all.value + (key to look)
        val d = db!!
        io.execute {
            drop?.let { File(it).delete() }
            if (look.isEmpty) d.writableDatabase.delete("looks", "k=?", arrayOf(key))
            else d.writableDatabase.insertWithOnConflict("looks", null, ContentValues().apply {
                put("k", key); put("color", look.color); put("icon", look.icon); put("emoji", look.emoji); put("image", look.image)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

/**
     * Заменить всё оформление разом (импорт настроек): одна транзакция, ждёт записи.
     * Возвращает фото, которые больше не нужны: удалить их, когда импорт целиком удался.
     */
    fun replaceAll(next: Map<String, Look>): List<String> {
        val clean = next.filterValues { !it.isEmpty }
        val keep = clean.values.mapNotNull { it.image }.toSet()
        val drop = _all.value.values.mapNotNull { it.image }.filter { it !in keep }.distinct()
        drop.forEach { images.remove(it) }
        val d = db!!
        io.submit(java.util.concurrent.Callable {
            val w = d.writableDatabase
            w.beginTransaction()
            try {
                w.delete("looks", null, null)
                for ((k, l) in clean) w.insert("looks", null, ContentValues().apply {
                    put("k", k); put("color", l.color); put("icon", l.icon); put("emoji", l.emoji); put("image", l.image)
                })
                w.setTransactionSuccessful()
            } finally { w.endTransaction() }
        }).get()
        _all.value = clean
        return drop
    }

    /** Фото из галереи: квадрат 256×256 в папке приложения. */
    fun saveImage(ctx: Context, uri: Uri, key: String): String? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) sample *= 2
        val src = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return null
        val side = minOf(src.width, src.height)
        val sq = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
        val out = Bitmap.createScaledBitmap(sq, 256, 256, true)
        val name = MessageDigest.getInstance("SHA-1").digest((key + System.nanoTime()).toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        val f = File(dir, "$name.jpg")
        f.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        f.absolutePath
    }.getOrNull()

    fun cached(path: String): ImageBitmap? = images.get(path)
    fun image(path: String): ImageBitmap? = images.get(path) ?: runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()?.also { images.put(path, it) }
}

@Composable
fun rememberLook(key: String): Look? {
    val all by Looks.all.collectAsStateWithLifecycle()
    return all[key]?.takeUnless { it.isEmpty }
}

/** Кружок с оформлением пользователя. fallbackBg/Fg — цвета по умолчанию, letter — первая буква имени. */
@Composable
fun LookAvatar(look: Look, size: Dp, letter: Char?, fallbackBg: Color, fallbackFg: Color) {
    val bg = look.color?.let { Color(it) } ?: fallbackBg
    val fg = if (look.color == null) fallbackFg else if (bg.luminance() > 0.5f) Color(0xFF1B1B1B) else Color.White
    Box(Modifier.size(size).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        // Фото читается с диска в фоне; из кэша — сразу, без мигания.
        val img = androidx.compose.runtime.produceState(look.image?.let { Looks.cached(it) }, look.image) {
            val p = look.image
            if (value == null && p != null) value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Looks.image(p) }
        }.value
        when {
            img != null -> Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            look.emoji != null -> Text(look.emoji, fontSize = (size.value * 0.5f).sp)
            look.icon != null && ICON_MAP[look.icon] != null -> Icon(ICON_MAP.getValue(look.icon), null, tint = fg, modifier = Modifier.size(size * 0.55f))
            letter != null -> Text(letter.uppercaseChar().toString(), color = fg, fontSize = (size.value * 0.4f).sp, fontWeight = FontWeight.Medium)
            else -> Icon(Icons.Rounded.Person, null, tint = fg, modifier = Modifier.size(size * 0.55f))
        }
    }
}

/** Редактор оформления: цвет + значок / эмодзи / фото, предпросмотр, сброс. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LookEditor(key: String, title: String, letter: Char?, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    var look by remember(key) { mutableStateOf(Looks.get(key) ?: Look()) }
    var tab by remember { mutableIntStateOf(if (look.emoji != null) 1 else if (look.image != null) 2 else 0) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val p = withContext(Dispatchers.IO) { Looks.saveImage(ctx, uri, key) }
            if (p != null) look = look.copy(image = p, icon = null, emoji = null)
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LookAvatar(look, 72.dp, letter, cs.primaryContainer, cs.onPrimaryContainer)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text("Иконка и цвет", style = MaterialTheme.typography.titleLarge)
                    Text(title, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(16.dp))
            Text("Цвет", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
            LazyVerticalGrid(GridCells.Adaptive(40.dp), Modifier.heightIn(max = 110.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(cs.surfaceContainerHighest)
                        .border(if (look.color == null) 3.dp else 0.dp, cs.primary, CircleShape).clickable { look = look.copy(color = null) },
                        contentAlignment = Alignment.Center) { Text("авто", style = MaterialTheme.typography.labelSmall) }
                }
                items(LOOK_COLORS) { c ->
                    Box(Modifier.size(40.dp).clip(CircleShape).background(Color(c))
                        .border(if (look.color == c) 3.dp else 0.dp, cs.onSurface, CircleShape).clickable { look = look.copy(color = c) })
                }
            }
            Spacer(Modifier.height(12.dp))
            SecondaryTabRow(selectedTabIndex = tab) {
                listOf("Значок", "Эмодзи", "Фото").forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
            }
            Spacer(Modifier.height(8.dp))
            when (tab) {
                0 -> LazyVerticalGrid(GridCells.Adaptive(52.dp), Modifier.height(220.dp)) {
                    item { IconChoice(look.icon == null && look.emoji == null && look.image == null, { look = look.copy(icon = null, emoji = null, image = null) }) { Text(letter?.uppercase() ?: "А") } }
                    items(LOOK_ICONS) { (name, icon) -> IconChoice(look.icon == name, { look = look.copy(icon = name, emoji = null, image = null) }) { Icon(icon, name) } }
                }
                1 -> Column {
                    var own by remember { mutableStateOf("") }
                    OutlinedTextField(own, { v -> own = v.take(8); if (own.isNotBlank()) look = look.copy(emoji = own.trim(), icon = null, image = null) },
                        Modifier.fillMaxWidth(), label = { Text("Свой эмодзи или 1–2 буквы") }, singleLine = true)
                    LazyVerticalGrid(GridCells.Adaptive(48.dp), Modifier.height(180.dp)) {
                        items(LOOK_EMOJI) { e -> IconChoice(look.emoji == e, { look = look.copy(emoji = e, icon = null, image = null) }) { Text(e, fontSize = 24.sp) } }
                    }
                }
                else -> Column(Modifier.fillMaxWidth().height(220.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    FilledTonalButton(onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                        Icon(Icons.Rounded.Image, null); Spacer(Modifier.width(8.dp)); Text("Выбрать фото")
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Фото копируется в приложение и никуда не отправляется.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    if (look.image != null) TextButton(onClick = { look = look.copy(image = null) }) { Text("Убрать фото") }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(onClick = { Looks.set(key, Look()); onDismiss() }) { Text("Сбросить") }
                Button(onClick = { Looks.set(key, look); onDismiss() }) { Text("Сохранить") }
            }
        }
    }
}

@Composable
private fun IconChoice(selected: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(Modifier.padding(4.dp).size(44.dp).clip(CircleShape).background(if (selected) cs.primaryContainer else Color.Transparent).clickable(onClick = onClick),
        contentAlignment = Alignment.Center) { content() }
}
