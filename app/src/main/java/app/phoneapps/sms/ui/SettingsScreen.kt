package app.phoneapps.sms.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.phoneapps.sms.Graph
import app.phoneapps.sms.Roles
import app.phoneapps.sms.data.AppSettings
import app.phoneapps.sms.data.BubbleStyle
import app.phoneapps.sms.data.SEED_COLORS
import app.phoneapps.sms.data.SettingsBackup
import app.phoneapps.sms.data.SmsBackup
import app.phoneapps.sms.data.SmsBackupFormat
import app.phoneapps.sms.data.ThemeMode
import app.phoneapps.sms.notify.Notifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, onBlocked: () -> Unit, onPc: () -> Unit, onUpdates: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val s = Graph.settingsState.collectAsStateWithLifecycle().value ?: AppSettings()
    fun set(f: (AppSettings) -> AppSettings) { scope.launch { Graph.settings.update(f) } }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var isDefault by remember { mutableStateOf(Roles.isDefaultSms(ctx)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { isDefault = Roles.isDefaultSms(ctx) }
    val role = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { isDefault = Roles.isDefaultSms(ctx) }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("Настройки") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } },
                scrollBehavior = scroll,
            )
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 24.dp)) {
            item { Header("Оформление") }
            item { Preview(s) }
            item {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text("Тема", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                    val modes = listOf(ThemeMode.SYSTEM to "Системная", ThemeMode.LIGHT to "Светлая", ThemeMode.DARK to "Тёмная")
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        modes.forEachIndexed { i, (m, label) ->
                            SegmentedButton(
                                selected = s.themeMode == m, onClick = { set { it.copy(themeMode = m) } },
                                shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                            ) { Text(label) }
                        }
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 31) item {
                SwitchRow("Material You", "Цвета из обоев телефона", s.dynamicColor) { v -> set { it.copy(dynamicColor = v) } }
            }
            item {
                val enabled = !s.dynamicColor || Build.VERSION.SDK_INT < 31
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text("Акцентный цвет", style = MaterialTheme.typography.titleSmall,
                        color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline)
                    if (!enabled) Text("Выключите Material You, чтобы выбрать свой", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    Spacer(Modifier.height(10.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(SEED_COLORS) { c ->
                            val selected = s.seedColor == c
                            Box(
                                Modifier.size(44.dp).clip(CircleShape).background(Color(c))
                                    .then(if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                                    .clickable(enabled = enabled) { set { it.copy(seedColor = c) } },
                                contentAlignment = Alignment.Center,
                            ) { if (selected) Icon(Icons.Outlined.Check, null, tint = Color.White) }
                        }
                    }
                }
            }
            item { SwitchRow("Чёрный фон", "Для AMOLED-экранов в тёмной теме", s.amoled) { v -> set { it.copy(amoled = v) } } }
            item {
                SliderRow("Размер текста", "${(s.fontScale * 100).toInt()}%", s.fontScale, 0.85f..1.3f, 8) { v -> set { it.copy(fontScale = v) } }
            }
            item {
                SliderRow("Скругление пузырей", "${s.bubbleRadius} dp", s.bubbleRadius.toFloat(), 4f..28f, 23) { v -> set { it.copy(bubbleRadius = v.toInt()) } }
            }
            item {
                SwitchRow("Насыщенные исходящие", "Ваши сообщения основным цветом", s.bubbleStyle == BubbleStyle.FILLED) { v ->
                    set { it.copy(bubbleStyle = if (v) BubbleStyle.FILLED else BubbleStyle.TONAL) }
                }
            }
            item { SwitchRow("Компактный список", "Одна строка текста, маленькие аватары", s.compactList) { v -> set { it.copy(compactList = v) } } }
            item { SwitchRow("Аватары", null, s.showAvatars) { v -> set { it.copy(showAvatars = v) } } }

            item { Header("Умная защита") }
            item { SwitchRow("Фильтр рекламы", "Реклама уходит в «Спам». Коды, операции и сообщения безопасности не скрываются никогда", s.filterEnabled) { v -> set { it.copy(filterEnabled = v) } } }
            item { SwitchRow("Уведомлять о спаме", "Тихие уведомления для скрытых сообщений, кроме чёрного списка", s.notifySpam) { v -> set { it.copy(notifySpam = v) } } }
            item {
                val snap by Graph.repo.state.collectAsStateWithLifecycle()
                ListItem(
                    modifier = Modifier.clickable(onClick = onBlocked),
                    headlineContent = { Text("Чёрный список") },
                    supportingContent = { Text(if (snap.blockedKeys.isEmpty()) "Отправители, чьи SMS приходят без уведомлений в отдельную папку" else "Отправителей: ${snap.blockedKeys.size}") },
                )
            }
            item { SwitchRow("Метки банков", "Значок у известных отправителей банков и предупреждение о похожих именах", s.bankBadges) { v -> set { it.copy(bankBadges = v) } } }
            item { SwitchRow("Предупреждения", "Ссылки, просьбы назвать код, «перезвоните по номеру», «безопасный счёт»", s.riskWarnings) { v -> set { it.copy(riskWarnings = v) } } }
            item { SwitchRow("Кнопка «Копировать код»", "В уведомлении и в чате", s.otpCopyAction) { v -> set { it.copy(otpCopyAction = v) } } }

            item { Header("Уведомления") }
            item { SwitchRow("Текст на экране блокировки", "Иначе только «Новое сообщение»", s.lockScreenPreview) { v -> set { it.copy(lockScreenPreview = v) } } }
            item {
                ListItem(
                    modifier = Modifier.clickable {
                        ctx.startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, Notifier.CH_MSG))
                    },
                    headlineContent = { Text("Звук и вибрация") },
                    supportingContent = { Text("Системные настройки канала «Сообщения»") },
                )
            }

            item { Header("Свои звуки отправителей") }
            item { CustomSounds() }

            item { Header("Резервная копия настроек") }
            item { SettingsBackupRows() }

            item { Header("Приложение") }
            item {
                val pc by app.phoneapps.sms.pc.PcLink.state.collectAsStateWithLifecycle()
                ListItem(
                    modifier = Modifier.clickable(onClick = onPc),
                    leadingContent = { Icon(Icons.Outlined.Computer, null) },
                    headlineContent = { Text("Компьютер") },
                    supportingContent = { Text(when {
                        // Не подключено, но есть ошибка — это «ключ потерян, подключите заново».
                        !pc.linked -> pc.lastError ?: "SMS и звонки на экране ПК через свой сервер"
                        pc.lastError != null -> "Нет связи: " + pc.lastError
                        else -> "Подключено" + (if (pc.queued > 0) " · ждут отправки: ${pc.queued}" else "")
                    }) },
                )
            }
            item {
                val up by app.phoneapps.sms.update.Updater.state.collectAsStateWithLifecycle()
                ListItem(
                    modifier = Modifier.clickable(onClick = onUpdates),
                    leadingContent = { BadgedBox(badge = { if (up.available != null) Badge() }) { Icon(Icons.Outlined.SystemUpdate, null) } },
                    headlineContent = { Text("Обновления") },
                    supportingContent = { Text(up.available?.let { "Доступна версия " + it.versionName } ?: "Новые версии из GitHub") },
                )
            }
            item {
                ListItem(
                    headlineContent = { Text("Приложение SMS по умолчанию") },
                    supportingContent = { Text(if (isDefault) "Да — приём и отправка работают" else "Нет — SMS принимает другое приложение") },
                    trailingContent = { if (!isDefault) FilledTonalButton(onClick = { role.launch(Roles.requestIntent(ctx)) }) { Text("Включить") } },
                )
            }
            item {
                val r = Graph.registry
                ListItem(
                    headlineContent = { Text("Реестр банков") },
                    supportingContent = { Text("${r.bankCount} банков, ${r.senderCount} имён отправителей · снимок ${r.snapshot}. Тексты SMS анализируются только на телефоне.") },
                )
            }
            item {
                val v = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
                ListItem(headlineContent = { Text("Версия") }, supportingContent = { Text(v ?: "—") })
            }
        }
    }
}

@Composable
private fun SliderRow(title: String, value: String, current: Float, range: ClosedFloatingPointRange<Float>, steps: Int, onDone: (Float) -> Unit) {
    var v by remember(current) { mutableFloatStateOf(current) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = v, onValueChange = { v = it }, valueRange = range, steps = steps, onValueChangeFinished = { onDone(v) })
    }
}

/** Живой пример чата: сразу видно, как выглядят цвета, шрифт и пузыри. */
@Composable
private fun Preview(s: AppSettings) {
    val cs = MaterialTheme.colorScheme
    val r = s.bubbleRadius.dp
    Surface(color = cs.surfaceContainerLow, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(r, r, r, 4.dp), modifier = Modifier.widthIn(max = 260.dp)) {
                Text("Код для входа 482913. Никому его не сообщайте", modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                val filled = s.bubbleStyle == BubbleStyle.FILLED
                Surface(
                    color = if (filled) cs.primary else cs.primaryContainer,
                    contentColor = if (filled) cs.onPrimary else cs.onPrimaryContainer,
                    shape = RoundedCornerShape(r, r, 4.dp, r), modifier = Modifier.widthIn(max = 260.dp),
                ) { Text("Спасибо, вошёл 👍", modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) }
            }
        }
    }
}

@Composable
private fun CustomSounds() {
    val ctx = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    val imported by SettingsBackup.imported.collectAsStateWithLifecycle()
    val list = remember(tick, imported) { Graph.store.sounds() }
    if (list.isEmpty()) {
        ListItem(headlineContent = { Text("Пока нет") }, supportingContent = { Text("Откройте чат → меню → «Звук уведомлений»") })
        return
    }
    for (snd in list) {
        val st = remember(tick, snd) { app.phoneapps.sms.notify.SenderSounds.stateOf(ctx, snd) }
        val title = (st as? app.phoneapps.sms.notify.SenderSounds.State.Custom)?.title ?: "—"
        ListItem(
            headlineContent = { Text(snd.label) },
            supportingContent = { Text(title) },
            trailingContent = {
                androidx.compose.material3.TextButton(onClick = { app.phoneapps.sms.notify.SenderSounds.resetKey(ctx, snd.key); tick++ }) { Text("Сбросить") }
            },
        )
    }
}

/** Экспорт и импорт всех настроек приложения файлом .json (без самих SMS и фото). */
@Composable
private fun SettingsBackupRows() {
    val ctx = LocalContext.current
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<SmsBackup?>(null) }
    fun done(text: String) { busy = false; result = text }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        Graph.scope.launch {
            val r = runCatching { SettingsBackup.export(ctx, uri) }
            withContext(Dispatchers.Main) {
                done(r.fold({ "Сохранено: настройки, правила отправителей — ${it.senders}, свои звуки — ${it.sounds}, иконок и цветов — ${it.looks}" }, { "Не получилось сохранить файл" }))
            }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        Graph.scope.launch {
            val r = runCatching { SettingsBackup.read(ctx, uri) }
            withContext(Dispatchers.Main) {
                busy = false
                r.fold({ pending = it }, { result = (it as? app.phoneapps.sms.data.BackupException)?.message ?: "Не получилось прочитать файл" })
            }
        }
    }
    Column {
        ListItem(
            modifier = Modifier.clickable(enabled = !busy) { save.launch(SettingsBackup.fileName()) },
            leadingContent = { Icon(Icons.Outlined.Upload, null) },
            headlineContent = { Text(if (busy) "Подождите…" else "Экспорт настроек") },
            supportingContent = { Text(result ?: "Все настройки, доверенные отправители и правила спама, свои звуки, иконки и цвета — одним файлом .json. Сами SMS и фото в файл не входят.") },
        )
        ListItem(
            modifier = Modifier.clickable(enabled = !busy) { open.launch(arrayOf("application/json", "text/*", "application/octet-stream")) },
            leadingContent = { Icon(Icons.Outlined.Download, null) },
            headlineContent = { Text("Импорт настроек") },
            supportingContent = { Text("Из файла, сохранённого кнопкой «Экспорт настроек». Перед заменой покажем, что в файле.") },
        )
    }
    pending?.let { b ->
        val current = Graph.settingsState.collectAsStateWithLifecycle().value ?: AppSettings()
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Заменить текущие настройки?") },
            text = {
                // Список доверенных может быть длинным: окно прокручивается, кнопки остаются на месте.
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(SmsBackupFormat.summary(b).joinToString("\n") { "• $it" } + "\n\nТо, чего нет в файле, останется как есть.")
                    val trusted = SmsBackupFormat.trusted(b)
                    // Доверенный отправитель считается банком: его SMS не уйдут в спам. Человек должен видеть, кто это.
                    if (trusted.isNotEmpty()) Text("Доверенные отправители («мой банк»): " + trusted.joinToString(", "))
                    if (SmsBackupFormat.enablesLockScreenText(b, current)) Text(
                        "Внимание: включится показ текста SMS на экране блокировки. Коды и сообщения банков сможет прочитать любой, кто возьмёт телефон.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null; busy = true
                    Graph.scope.launch {
                        val r = runCatching { SettingsBackup.apply(ctx, b) }
                        withContext(Dispatchers.Main) { done(r.fold({ "Настройки из файла применены" }, { "Не получилось применить файл, настройки не изменились" })) }
                    }
                }) { Text("Заменить") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Отмена") } },
        )
    }
}
