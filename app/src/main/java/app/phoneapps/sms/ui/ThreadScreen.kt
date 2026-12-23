package app.phoneapps.sms.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.outlined.AccountBalance
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.SimCard
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.phoneapps.sms.Graph
import app.phoneapps.sms.data.AppSettings
import app.phoneapps.sms.data.BubbleStyle
import app.phoneapps.sms.data.Item
import app.phoneapps.sms.data.Sims
import app.phoneapps.sms.notify.Notifier
import app.phoneapps.sms.smart.MsgClass
import app.phoneapps.sms.smart.Senders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface ChatRow {
    val key: String
    data class Day(val label: String, override val key: String) : ChatRow
    data class Msg(val item: Item) : ChatRow { override val key get() = "m" + item.msg.id }
    data class Hidden(val item: Item) : ChatRow { override val key get() = "h" + item.msg.id }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThreadScreen(threadId: Long, addressArg: String, initialText: String, autoRead: Boolean = true, pastedWarning: Boolean = false, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // -1 — диалога ещё нет (открыт ссылкой sms:): системная база создаст его при первой отправке, тогда переключаемся на него.
    var tid by rememberSaveable(threadId) { mutableLongStateOf(threadId) }
    // Диалог открыт чужим приложением (не своим уведомлением) — не отмечаем прочитанным, пока пользователь сам не ответит.
    var readOnOpen by rememberSaveable(threadId) { mutableStateOf(autoRead) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val vm: ThreadViewModel = viewModel(key = "thread/$tid", factory = ThreadViewModel.factory(tid))
    val items by vm.items.collectAsStateWithLifecycle()
    val s by vm.settings.collectAsStateWithLifecycle()
    val address = items.lastOrNull { it.msg.address.isNotBlank() }?.msg?.address ?: addressArg
    val fallbackSender by produceState(initialValue = null as app.phoneapps.sms.smart.SenderInfo?, address) {
        value = withContext(Dispatchers.IO) { Graph.repo.identify(address) }
    }
    val sender = items.lastOrNull()?.sender ?: fallbackSender
    val unread = items.count { it.msg.incoming && !it.msg.read }
    // Ответ — с той SIM, которой шла последняя переписка в любую сторону (сами написали с другой — с неё и отвечаем).
    // SIM вынули или выключили — её subId больше не действует: тогда SIM по умолчанию (-1).
    // Действует ли SIM, проверяем в момент отправки: её могли вынуть, пока экран открыт.
    val lastSub = items.lastOrNull { it.msg.subId >= 0 }?.msg?.subId ?: -1
    // SIM, выбранная вручную над полем ввода (-1 — сама: последняя переписка, потом SIM для SMS из настроек телефона).
    var chosenSub by rememberSaveable(threadId) { mutableStateOf(-1) }
    val sims by app.phoneapps.sms.data.Sims.state.collectAsStateWithLifecycle()
    // Групповой MMS-чат: участники из последнего группового MMS. Ответить в него нельзя (MMS приложение не отправляет).
    val members = items.lastOrNull { it.msg.mms?.members != null }?.msg?.mms?.members
    val groupTitle by produceState(initialValue = null as String?, members) {
        value = members?.let { m -> withContext(Dispatchers.IO) { Graph.repo.groupTitle(m) } }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { Graph.openThread = tid }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { if (Graph.openThread == tid) Graph.openThread = -1 }
    DisposableEffect(tid) {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) Graph.openThread = tid
        onDispose { if (Graph.openThread == tid) Graph.openThread = -1 }
    }
    LaunchedEffect(tid, unread, readOnOpen) {
        if (!readOnOpen || tid < 0) return@LaunchedEffect
        if (unread > 0) vm.markRead()
        Notifier.cancel(ctx, tid)
    }

    var text by rememberSaveable { mutableStateOf(initialText) }
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var soundDialog by remember { mutableStateOf(false) }
    var lookEditor by remember { mutableStateOf(false) }
    var revealed by remember { mutableStateOf(setOf<Long>()) }

    val rows = remember(items, revealed) {
        val out = ArrayList<ChatRow>()
        var prev: Long? = null
        for (it in items) {
            if (prev == null || !Fmt.sameDay(prev, it.msg.date)) out += ChatRow.Day(Fmt.day(it.msg.date), "d" + it.msg.id)
            prev = it.msg.date
            out += if (it.verdict.hidden && it.msg.id !in revealed) ChatRow.Hidden(it) else ChatRow.Msg(it)
        }
        out.asReversed()
    }

    fun call(number: String) {
        // Демо-сборка: настоящая звонилка не открывается (там были бы настоящие данные).
        if (app.phoneapps.sms.BuildConfig.DEMO) app.phoneapps.sms.demo.Demo.toast(ctx)
        else ctx.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + number)))
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } },
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        sender?.let { Avatar(it, 40.dp) }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(groupTitle ?: sender?.display ?: address, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                                if (members == null) sender?.let { if (s.bankBadges) SenderMark(it) }
                            }
                            // Всегда полный технический адрес: название и метка не заменяют номер.
                            val sub = when {
                                members != null -> members.joinToString(", ") { Senders.technical(it) }
                                sender == null -> Senders.technical(address)
                                sender.lookalikeOf != null -> "Возможная подделка · " + Senders.technical(address)
                                sender.bank != null -> "Банк · " + Senders.technical(address)
                                sender.userTrusted -> "Мой банк · " + Senders.technical(address)
                                sender.number != null -> listOfNotNull(sender.number.nameSource?.let { "имя: $it" }, sender.number.note, Senders.technical(address)).joinToString(" · ")
                                sender.display != Senders.technical(address) -> Senders.technical(address)
                                else -> Senders.kindLabel(sender.kind)
                            }
                            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                },
                actions = {
                    if (sender?.canReply == true && members == null) IconButton(onClick = { call(address) }) { Icon(Icons.Outlined.Call, "Позвонить") }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "Меню") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        val trusted = sender?.userTrusted == true
                        val allSpam = sender?.allSpam == true
                        DropdownMenuItem(
                            text = { Text(if (trusted) "Снять метку «мой банк»" else "Это мой банк") },
                            leadingIcon = { Icon(Icons.Outlined.AccountBalance, null) },
                            onClick = { menu = false; Graph.scope.launch { Graph.repo.setSender(address, !trusted, false) } },
                        )
                        // Оповещения РСЧС и МЧС не прячутся: чёрный список на них не действует, поэтому и не предлагаем.
                        if (!app.phoneapps.sms.smart.Alerts.isOfficial(address)) DropdownMenuItem(
                            text = { Text(if (allSpam) "Убрать из чёрного списка" else "В чёрный список") },
                            leadingIcon = { Icon(Icons.Outlined.Block, null) },
                            onClick = { menu = false; Graph.scope.launch { Graph.repo.setSender(address, false, !allSpam) } },
                        )
                        if (sender?.canReply == true || sender?.isBank == true || sender?.kind == Senders.Kind.ALPHA) DropdownMenuItem(
                            text = { Text("Звук уведомлений") },
                            leadingIcon = { Icon(Icons.Outlined.MusicNote, null) },
                            onClick = { menu = false; soundDialog = true },
                        )
                        if (members == null && address.isNotBlank()) {
                            val pinKey = Senders.prefKey(address)
                            DropdownMenuItem(
                                text = { Text(if (pinKey in s.pinned) "Открепить чат" else "Закрепить чат вверху") },
                                leadingIcon = { Icon(Icons.Outlined.PushPin, null) },
                                onClick = { menu = false; Graph.scope.launch { Graph.settings.update { it.copy(pinned = app.phoneapps.sms.data.Pins.toggle(it.pinned, pinKey)) } } },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Иконка и цвет") },
                            leadingIcon = { Icon(Icons.Outlined.Palette, null) },
                            onClick = { menu = false; lookEditor = true },
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Удалить чат") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                            onClick = { menu = false; confirmDelete = true },
                        )
                    }
                },
            )
        },
        bottomBar = {
            Column {
                // Текст пришёл чужой ссылкой sms: на банк, короткий номер или буквенное имя — пусть человек проверит, прежде чем отправить.
                if (pastedWarning && text.isNotEmpty()) Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth()) {
                    Text("Текст вставлен другим приложением или сайтом. Проверьте, кому и что отправляете",
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                }
                if (sender?.canReply != false && members == null) SimPicker(sims, app.phoneapps.sms.data.Sims.pick(chosenSub, lastSub)) { chosenSub = it }
                Composer(
                    text = text, onText = { text = it }, enabled = sender?.canReply != false && members == null,
                    disabledText = if (members != null) "Ответить в групповой чат нельзя: приложение пока не отправляет MMS"
                        else "На буквенное имя отправителя ответить нельзя",
                    onSend = {
                        val t = text.trim()
                        if (t.isNotEmpty()) {
                            text = ""
                            // Пользователь ответил — значит, прочитал.
                            readOnOpen = true
                            val newThread = tid < 0
                            // Отправка живёт в области приложения: уход с экрана её не прервёт.
                            val app = ctx.applicationContext
                            // Список SIM известен — отправляем ровно с той, что показана над полем ввода.
                            val sub = if (sims.isEmpty()) activeSub(lastSub) else Sims.pick(chosenSub, lastSub)
                            Graph.scope.launch {
                                runCatching { Graph.repo.send(address, t, sub) }
                                    .onFailure { e -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { Toast.makeText(app, "Не отправлено: " + (e.message ?: "ошибка"), Toast.LENGTH_LONG).show() } }
                                // Диалога не было: запись SMS его создала (даже неудачная) — показываем его.
                                if (newThread) {
                                    val n = runCatching { Graph.repo.threadIdFor(address) }.getOrDefault(-1L)
                                    if (n >= 0) withContext(Dispatchers.Main) { tid = n }
                                }
                            }
                        }
                    },
                )
            }
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize(), reverseLayout = true, contentPadding = pad) {
            items(rows, key = { it.key }) { r ->
                when (r) {
                    is ChatRow.Day -> Text(
                        r.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    )
                    is ChatRow.Hidden -> HiddenRow(r.item, onShow = { revealed = revealed + r.item.msg.id })
                    is ChatRow.Msg -> Bubble(r.item, s, onCall = ::call, showSender = r.item.msg.incoming && r.item.msg.mms?.group == true)
                }
            }
            item(key = "sender") { sender?.let { SenderCard(it, s.bankBadges) } }
        }
    }

    if (lookEditor) LookEditor(Senders.prefKey(address), sender?.display ?: address,
        (sender?.contactName ?: sender?.display ?: address).firstOrNull { it.isLetter() }, onDismiss = { lookEditor = false })

    if (soundDialog) SoundDialog(address, sender?.display ?: address, onDismiss = { soundDialog = false })

    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Удалить чат?") },
        text = { Text("Все сообщения этого чата будут удалены с телефона.") },
        confirmButton = { TextButton(onClick = { confirmDelete = false; Graph.scope.launch { if (tid >= 0) Graph.repo.deleteThread(tid) }; onBack() }) { Text("Удалить") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Отмена") } },
    )
}

@Composable
private fun HiddenRow(item: Item, onShow: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Report, null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text((if (item.sender.allSpam) "Чёрный список" else "Реклама скрыта") + " · " + Fmt.time(item.msg.date), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
        TextButton(onClick = onShow) { Text("Показать") }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(item: Item, s: AppSettings, onCall: (String) -> Unit, showSender: Boolean = false) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    val m = item.msg
    val out = !m.incoming
    val r = s.bubbleRadius.dp
    val shape = if (out) RoundedCornerShape(r, r, 4.dp, r) else RoundedCornerShape(r, r, r, 4.dp)
    val (bg, fg) = when {
        out && s.bubbleStyle == BubbleStyle.FILLED -> cs.primary to cs.onPrimary
        out -> cs.primaryContainer to cs.onPrimaryContainer
        item.verdict.danger && s.riskWarnings -> cs.errorContainer to cs.onErrorContainer
        else -> cs.surfaceContainerHigh to cs.onSurface
    }
    var menu by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
        horizontalAlignment = if (out) Alignment.End else Alignment.Start,
    ) {
        // В групповом MMS-чате — кто написал (название и технический адрес, как в заголовке чата).
        if (showSender) {
            val tech = Senders.technical(item.sender.address)
            Text(
                item.sender.display + if (tech != item.sender.display) " · $tech" else "",
                style = MaterialTheme.typography.labelMedium, color = if (item.sender.lookalikeOf != null) cs.error else cs.primary,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 6.dp, bottom = 2.dp),
            )
        }
        if (!out && s.riskWarnings && item.verdict.risks.isNotEmpty()) {
            RiskCard(item.verdict.risks, Modifier.widthIn(max = 340.dp).padding(bottom = 6.dp))
        }
        Box {
            Surface(
                color = bg, contentColor = fg, shape = shape,
                modifier = Modifier.widthIn(max = 320.dp).combinedClickable(onClick = {}, onLongClick = { menu = true }),
            ) {
                Column {
                    // MMS: вложения или «не загружено» с кнопкой; текст MMS — ниже, как у SMS.
                    m.mms?.let { MmsAttachments(it, onLong = { menu = true }) }
                    if (m.mms == null || m.body.isNotBlank()) {
                        Text(m.body, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                    }
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (m.body.isNotBlank()) DropdownMenuItem(text = { Text("Копировать текст") }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, onClick = {
                    menu = false; copy(ctx, m.body, sensitive = item.verdict.code != null)
                })
                if (m.incoming && item.verdict.cls != MsgClass.ALERT) {
                    if (item.verdict.hidden) DropdownMenuItem(text = { Text(if (item.sender.allSpam) "Показывать в чате" else "Не спам") }, leadingIcon = { Icon(Icons.Outlined.Restore, null) }, onClick = {
                        menu = false; Graph.scope.launch { Graph.repo.setHidden(m.id, false) }
                    }) else DropdownMenuItem(text = { Text("Это спам") }, leadingIcon = { Icon(Icons.Outlined.Report, null) }, onClick = {
                        menu = false; Graph.scope.launch { Graph.repo.setHidden(m.id, true) }
                    })
                }
                DropdownMenuItem(text = { Text("Удалить") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) }, onClick = {
                    menu = false; Graph.scope.launch { Graph.repo.deleteMessage(m.id) }
                })
            }
        }
        Row(Modifier.padding(top = 2.dp, start = 6.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val status = when {
                m.failed -> "Не отправлено"
                m.pending -> "Отправка…"
                else -> Fmt.time(m.date)
            }
            if (!out && item.verdict.cls != MsgClass.NONE && item.verdict.cls != MsgClass.PERSONAL) {
                Text(item.verdict.cls.label, style = MaterialTheme.typography.labelSmall, color = cs.primary)
            }
            // Больше одной SIM — с какой или на какую.
            val sims by app.phoneapps.sms.data.Sims.state.collectAsStateWithLifecycle()
            val sim = remember(sims, m.subId) { app.phoneapps.sms.data.Sims.label(m.subId) }
            if (sim != null) Text(sim, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            Text(status, style = MaterialTheme.typography.labelSmall, color = if (m.failed) cs.error else cs.onSurfaceVariant)
        }
        val code = item.verdict.code
        if (code != null && !item.verdict.danger) {
            AssistChip(
                onClick = { copy(ctx, code, sensitive = true) },
                label = { Text("Копировать код $code") },
                leadingIcon = { Icon(Icons.Outlined.Password, null, modifier = Modifier.size(18.dp)) },
            )
        }
    }
}

private fun copy(ctx: android.content.Context, text: String, sensitive: Boolean) {
    val clip = ClipData.newPlainText("SMS", text)
    if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, "Скопировано", Toast.LENGTH_SHORT).show()
}

/** Больше одной SIM: с какой уйдёт сообщение, касание — выбрать другую. Без разрешения «Телефон» — кнопка, которая его просит. */
@Composable
private fun SimPicker(sims: List<app.phoneapps.sms.data.Sim>, current: Int, onPick: (Int) -> Unit) {
    val ctx = LocalContext.current
    val need by app.phoneapps.sms.data.Sims.needPermission.collectAsStateWithLifecycle()
    val ask = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) Graph.scope.launch(Dispatchers.IO) { app.phoneapps.sms.data.Sims.refresh(ctx.applicationContext) }
        else Toast.makeText(ctx, "Без разрешения «Телефон» Android не показывает список SIM. Его можно выдать в настройках приложения", Toast.LENGTH_LONG).show()
    }
    var open by remember { mutableStateOf(false) }
    val icon: @Composable () -> Unit = { Icon(Icons.Outlined.SimCard, null, Modifier.size(18.dp)) }
    if (sims.size > 1) Box(Modifier.padding(start = 12.dp)) {
        AssistChip(onClick = { open = true }, label = { Text(sims.firstOrNull { it.subId == current }?.label ?: "SIM", maxLines = 1, overflow = TextOverflow.Ellipsis) }, leadingIcon = icon)
        DropdownMenu(open, { open = false }) {
            for (s in sims) DropdownMenuItem(text = { Text(s.label) }, leadingIcon = icon, onClick = { open = false; onPick(s.subId) })
        }
    } else if (need) Box(Modifier.padding(start = 12.dp)) {
        AssistChip(onClick = { ask.launch(android.Manifest.permission.READ_PHONE_STATE) }, label = { Text("Выбрать SIM") }, leadingIcon = icon)
    }
}

@Composable
private fun Composer(text: String, onText: (String) -> Unit, enabled: Boolean, disabledText: String, onSend: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.surface, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.navigationBarsPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!enabled) {
                Text(
                    disabledText,
                    style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                )
                return@Row
            }
            TextField(
                value = text, onValueChange = onText,
                placeholder = { Text("SMS") },
                shape = RoundedCornerShape(28.dp), maxLines = 6,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = cs.surfaceContainerHigh, unfocusedContainerColor = cs.surfaceContainerHigh,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                ),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            FilledIconButton(onClick = onSend, enabled = text.isNotBlank(), modifier = Modifier.size(52.dp)) {
                Icon(Icons.AutoMirrored.Filled.Send, "Отправить")
            }
        }
    }
}

/** subId, если эта SIM сейчас в телефоне и включена; иначе -1 (SIM по умолчанию). */
private fun activeSub(subId: Int): Int =
    if (subId >= 0 && android.telephony.SubscriptionManager.getSlotIndex(subId) == android.telephony.SubscriptionManager.INVALID_SIM_SLOT_INDEX) -1 else subId
