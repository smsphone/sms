package app.phoneapps.sms.ui

import app.phoneapps.sms.smart.Alerts
import app.phoneapps.sms.smart.Senders

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material3.Badge
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.phoneapps.sms.Graph
import app.phoneapps.sms.data.AppSettings
import app.phoneapps.sms.data.Conversation
import app.phoneapps.sms.data.Pins
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationsScreen(onOpen: (Long, String) -> Unit, onNew: () -> Unit, onSpam: () -> Unit, onBlocked: () -> Unit, onSettings: () -> Unit) {
    val vm: ConversationsViewModel = viewModel()
    val snap by vm.snapshot.collectAsStateWithLifecycle()
    val s by vm.settings.collectAsStateWithLifecycle()
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    // Компактная строка: заголовок и кнопки в одной линии, при прокрутке списка уезжает вверх.
    val scroll = TopAppBarDefaults.enterAlwaysScrollBehavior()
    val listState = rememberLazyListState()
    val fabExpanded by remember { derivedStateOf { listState.firstVisibleItemIndex == 0 } }

    val list = remember(snap, query, s.pinned) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) Pins.sort(snap.conversations, s.pinned)
        else snap.conversations.filter { c ->
            c.sender.display.lowercase().contains(q) || c.address.lowercase().contains(q) || c.title?.lowercase()?.contains(q) == true ||
                snap.threads[c.threadId].orEmpty().any { !it.verdict.hidden && it.msg.body.lowercase().contains(q) }
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            if (searching) {
                val focus = remember { FocusRequester() }
                TopAppBar(
                    navigationIcon = { IconButton(onClick = { searching = false; query = "" }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } },
                    title = {
                        TextField(
                            value = query, onValueChange = { query = it },
                            placeholder = { Text("Поиск по чатам и тексту") }, singleLine = true,
                            keyboardOptions = KeyboardOptions.Default,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                            ),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                        )
                        androidx.compose.runtime.LaunchedEffect(Unit) { focus.requestFocus() }
                    },
                    actions = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, "Очистить") } },
                )
            } else {
                TopAppBar(
                    title = { Text("Сообщения", style = MaterialTheme.typography.titleLarge) },
                    actions = {
                        IconButton(onClick = { searching = true }) { Icon(Icons.Outlined.Search, "Поиск") }
                        IconButton(onClick = onSettings) { Icon(Icons.Outlined.Settings, "Настройки") }
                    },
                    scrollBehavior = scroll,
                )
            }
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onNew, expanded = fabExpanded,
                icon = { Icon(Icons.AutoMirrored.Outlined.Chat, null) }, text = { Text("Начать чат") },
            )
        },
    ) { pad ->
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 96.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (!searching && snap.spam.isNotEmpty()) item(key = "spam") {
                ListItem(
                    modifier = Modifier.clickable(onClick = onSpam),
                    leadingContent = { Icon(Icons.Outlined.Report, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 12.dp)) },
                    headlineContent = { Text("Спам и реклама") },
                    supportingContent = { Text("Без уведомлений · можно открыть и прочитать") },
                    trailingContent = { Text(snap.spam.size.toString(), style = MaterialTheme.typography.labelLarge) },
                )
            }
            if (!searching && snap.blocked.isNotEmpty()) item(key = "blocked") {
                ListItem(
                    modifier = Modifier.clickable(onClick = onBlocked),
                    leadingContent = { Icon(Icons.Outlined.Block, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 12.dp)) },
                    headlineContent = { Text("Чёрный список") },
                    supportingContent = { Text("Без уведомлений") },
                    trailingContent = { Text(snap.blocked.size.toString(), style = MaterialTheme.typography.labelLarge) },
                )
            }
            items(list, key = { it.threadId }) { c -> ConversationRow(c, s, Modifier.animateItem()) { onOpen(c.threadId, c.address) } }
            if (snap.loaded && list.isEmpty()) item(key = "empty") {
                Column(Modifier.fillMaxWidth().padding(top = 96.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Outlined.Sms, null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(56.dp))
                    Spacer(Modifier.height(12.dp))
                    Text(if (query.isBlank()) "Пока нет сообщений" else "Ничего не найдено", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(c: Conversation, s: AppSettings, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val pinned = Pins.isPinned(c, s.pinned)
    var menu by remember { mutableStateOf(false) }
    val unread = c.unread > 0
    val cs = MaterialTheme.colorScheme
    val m = c.last.msg
    val prefix = when {
        m.failed -> "Не отправлено: "
        !m.incoming -> "Вы: "
        c.title != null -> c.last.sender.display + ": "
        else -> ""
    }
    // Долгое нажатие — закрепить чат вверху списка или отправить в чёрный список.
    Box(modifier) {
    DropdownMenu(menu, { menu = false }) {
        DropdownMenuItem(text = { Text(if (pinned) "Открепить" else "Закрепить вверху") }, leadingIcon = { Icon(Icons.Outlined.PushPin, null) }, onClick = {
            menu = false; Graph.scope.launch { Graph.settings.update { it.copy(pinned = Pins.toggle(it.pinned, Senders.prefKey(c.address))) } }
        })
        if (!Alerts.isOfficial(c.address)) DropdownMenuItem(
            text = { Text(if (c.sender.allSpam) "Убрать из чёрного списка" else "В чёрный список") },
            leadingIcon = { Icon(Icons.Outlined.Block, null) },
            onClick = { menu = false; Graph.scope.launch { Graph.repo.setSender(c.address, false, !c.sender.allSpam) } },
        )
    }
    ListItem(
        modifier = Modifier.combinedClickable(onClick = onClick, onLongClickLabel = if (Pins.canPin(c)) "Меню чата" else null,
            onLongClick = if (Pins.canPin(c)) { { menu = true } } else null).padding(vertical = if (s.compactList) 0.dp else 2.dp),
        leadingContent = if (s.showAvatars) { { Avatar(c.sender, if (s.compactList) 40.dp else 52.dp) } } else null,
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    c.title ?: c.sender.display, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (unread) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (pinned) Icon(Icons.Outlined.PushPin, "Закреплён", Modifier.padding(start = 4.dp).size(16.dp), tint = cs.primary)
                if (s.bankBadges && c.title == null) SenderMark(c.sender)
                val tech = Senders.technical(c.sender.address)
                val extra = if (c.title != null) "" else listOfNotNull(tech.takeIf { it != c.sender.display }, c.sender.number?.note).joinToString(" · ")
                if (extra.isNotEmpty()) Text(
                    "  $extra", maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant,
                )
            }
        },
        supportingContent = {
            Text(
                prefix + m.preview.replace('\n', ' '),
                maxLines = if (s.compactList) 1 else 2, overflow = TextOverflow.Ellipsis,
                color = when { m.failed -> cs.error; unread -> cs.onSurface; else -> cs.onSurfaceVariant },
                fontWeight = if (unread) FontWeight.Medium else FontWeight.Normal,
            )
        },
        trailingContent = {
            Column(horizontalAlignment = Alignment.End) {
                Text(Fmt.short(m.date), style = MaterialTheme.typography.labelMedium, color = if (unread) cs.primary else cs.onSurfaceVariant)
                if (unread) {
                    Spacer(Modifier.height(6.dp))
                    Badge(containerColor = cs.primary, contentColor = cs.onPrimary) { Text(c.unread.toString()) }
                }
            }
        },
    )
    }
}
