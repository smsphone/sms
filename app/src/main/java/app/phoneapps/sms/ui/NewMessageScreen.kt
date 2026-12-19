package app.phoneapps.sms.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Dialpad
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.phoneapps.sms.Graph
import app.phoneapps.sms.data.ContactHit
import app.phoneapps.sms.smart.Senders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewMessageScreen(initialBody: String, onBack: () -> Unit, onOpen: (Long, String, String) -> Unit) {
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var permTick by remember { mutableIntStateOf(0) }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }
    // Поиск и опознание (банк, своё оформление, аватарка) — в фоне: в композиции только готовые данные.
    val results by produceState(emptyList<Pair<ContactHit, app.phoneapps.sms.smart.SenderInfo>>(), query, permTick) {
        value = withContext(Dispatchers.IO) {
            Graph.contacts.search(query.trim()).map { c -> c to Graph.repo.identify(c.number, emptyMap()).copy(contactName = c.name) }
        }
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    fun open(number: String) = scope.launch {
        val t = withContext(Dispatchers.IO) { runCatching { Graph.repo.threadIdFor(number) }.getOrDefault(-1L) }
        onOpen(t, number, initialBody)
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Новый чат") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") } },
        )
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                label = { Text("Имя или номер") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).focusRequester(focus),
            )
            LazyColumn(Modifier.fillMaxSize()) {
                val q = query.trim()
                if (Senders.kind(q) == Senders.Kind.PHONE || Senders.kind(q) == Senders.Kind.SHORT) item {
                    ListItem(
                        modifier = Modifier.clickable { open(q) },
                        leadingContent = { Icon(Icons.Outlined.Dialpad, null) },
                        headlineContent = { Text("Написать на $q") },
                    )
                }
                if (!Graph.contacts.granted()) item {
                    Column(Modifier.padding(16.dp)) {
                        Text("Разрешите доступ к контактам, чтобы искать по именам.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FilledTonalButton(onClick = { perm.launch(Manifest.permission.READ_CONTACTS) }, modifier = Modifier.padding(top = 8.dp)) { Text("Разрешить") }
                    }
                }
                items(results, key = { it.first.name + it.first.number }) { (c, info) ->
                    ListItem(
                        modifier = Modifier.clickable { open(c.number) },
                        leadingContent = { Avatar(info, 44.dp) },
                        headlineContent = { Text(c.name) },
                        supportingContent = { Text(c.label + " · " + c.number) },
                    )
                }
            }
        }
    }
}
