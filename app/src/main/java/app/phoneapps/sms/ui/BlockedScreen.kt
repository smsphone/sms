package app.phoneapps.sms.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.phoneapps.sms.Graph
import app.phoneapps.sms.smart.Alerts
import app.phoneapps.sms.smart.Blacklist
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Senders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** «Чёрный список»: кто в нём и что от них пришло. Добавить можно здесь, в меню чата и долгим нажатием на чат. */
@Composable
fun BlockedScreen(onBack: () -> Unit, onOpen: (Long, String) -> Unit) {
    val vm: ConversationsViewModel = viewModel()
    val snap by vm.snapshot.collectAsStateWithLifecycle()
    var input by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    // Личный чат отправителя, если он есть: из него берём полный адрес (в ключе только последние 10 цифр).
    val chats = remember(snap) {
        snap.threads.entries.filter { (_, l) -> l.none { it.msg.mms?.group == true } }
            .mapNotNull { (t, l) -> l.lastOrNull { it.msg.address.isNotBlank() }?.let { Senders.prefKey(it.msg.address) to (t to it.sender) } }.toMap()
    }
    fun add() {
        val k = Blacklist.key(input)
        when {
            Alerts.isOfficial(input) -> error = "Оповещения РСЧС и МЧС скрыть нельзя"
            k == null -> error = "Введите номер или имя отправителя, как в SMS"
            k in snap.blockedKeys -> error = "Уже в списке"
            else -> { input = ""; error = null; Graph.scope.launch { Graph.repo.setSender(k, false, true) } }
        }
    }

    SubPage("Чёрный список", onBack) {
        item { Hint("SMS и MMS от этих отправителей приходят сюда без уведомлений и не удаляются. На звонки список не действует: для них есть свой в «Телефоне».") }
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                OutlinedTextField(input, { input = it; error = null }, Modifier.fillMaxWidth(), label = { Text("Номер или имя отправителя") }, singleLine = true,
                    isError = error != null, supportingText = error?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { add() }))
                Button(onClick = { add() }, enabled = input.isNotBlank(), modifier = Modifier.padding(top = 4.dp)) { Text("Добавить") }
            }
        }
        if (snap.loaded && snap.blockedKeys.isEmpty()) item { Hint("Пока пусто. Добавить можно и из списка чатов: долгое нажатие на чат → «В чёрный список».") }
        items(snap.blockedKeys.sorted(), key = { "k$it" }) { k ->
            val chat = chats[k]
            var found by remember(k) { mutableStateOf<SenderInfo?>(null) }
            if (chat == null) LaunchedEffect(k) { found = withContext(Dispatchers.IO) { runCatching { Graph.repo.identify(Blacklist.address(k)) }.getOrNull() } }
            val who = chat?.second ?: found
            val technical = Senders.technical(who?.address ?: Blacklist.address(k))
            ListItem(
                modifier = if (chat != null) Modifier.clickable { onOpen(chat.first, chat.second.address) } else Modifier,
                leadingContent = { who?.let { Avatar(it, 40.dp) } ?: Icon(Icons.Rounded.Block, null) },
                headlineContent = { Text(who?.display ?: technical) },
                supportingContent = if (who != null && who.display != technical) { { Text(technical) } } else null,
                trailingContent = {
                    IconButton(onClick = { Graph.scope.launch { Graph.repo.setSender(k, false, false) } }) { Icon(Icons.Outlined.Close, "Убрать из чёрного списка") }
                },
            )
        }
        if (snap.blocked.isNotEmpty()) item { Header("Сообщения") }
        items(snap.blocked, key = { it.msg.id }) { SpamCard(it, onOpen, Modifier.padding(horizontal = 16.dp, vertical = 5.dp)) }
    }
}
