package app.phoneapps.sms.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.phoneapps.sms.Graph
import app.phoneapps.sms.data.Item
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpamScreen(onBack: () -> Unit, onOpen: (Long, String) -> Unit) {
    val vm: ConversationsViewModel = viewModel()
    val snap by vm.snapshot.collectAsStateWithLifecycle()
    val s by vm.settings.collectAsStateWithLifecycle()
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Спам и реклама") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } },
        )
    }) { pad ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 4.dp, bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(20.dp)) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.NotificationsOff, null)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            if (s.notifySpam) "Уведомления о спаме включены (тихие). Выключить можно в настройках."
                            else "Здесь реклама и мусор. Уведомлений о них нет. Если сообщение попало сюда по ошибке — нажмите «Не спам».",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            items(snap.spam, key = { it.msg.id }) { SpamCard(it, onOpen) }
            if (snap.spam.isEmpty()) item {
                Text("Спама нет", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(top = 48.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }
}

/** Скрытое сообщение: в «Спаме» и в «Чёрном списке». */
@Composable
internal fun SpamCard(item: Item, onOpen: (Long, String) -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = RoundedCornerShape(20.dp),
        modifier = modifier.fillMaxWidth().animateContentSize().clickable { expanded = !expanded },
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(item.sender, 36.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(item.sender.display, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(Fmt.short(item.msg.date) + " · " + Fmt.time(item.msg.date), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.padding(top = 8.dp))
            Text(item.msg.preview, maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            val why = when {
                item.sender.allSpam -> null // причина и так ясна: карточка лежит в «Чёрном списке»
                item.verdict.userSet -> "Скрыто вами"
                item.verdict.reasons.isNotEmpty() -> "Признаки рекламы: " + item.verdict.reasons.take(5).joinToString()
                else -> null
            }
            if (why != null) Text(why, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(top = 6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { scope.launch { Graph.repo.deleteMessage(item.msg.id) } }) { Text("Удалить") }
                TextButton(onClick = { onOpen(item.msg.threadId, item.msg.address) }) { Text("Открыть чат") }
                TextButton(onClick = { scope.launch { Graph.repo.setHidden(item.msg.id, false) } }) { Text(if (item.sender.allSpam) "Показать в чате" else "Не спам") }
            }
        }
    }
}
