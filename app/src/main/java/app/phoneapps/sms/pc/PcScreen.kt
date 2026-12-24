package app.phoneapps.sms.pc

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.phoneapps.sms.ui.Header
import app.phoneapps.sms.ui.Hint
import app.phoneapps.sms.ui.SubPage
import app.phoneapps.sms.ui.SwitchRow
import app.phoneapps.sms.ui.ago
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Настройки → «Компьютер»: SMS и звонки видны в браузере на ПК (свой сервер pc-bridge). */
@Composable
fun PcScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val st by PcLink.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    var busy by remember { mutableStateOf<String?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var pairing by remember { mutableStateOf<PcLink.Pairing?>(null) }
    var pairJob by remember { mutableStateOf<Job?>(null) }
    var pendingVpn by remember { mutableStateOf<String?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var waitingApproval by remember { mutableStateOf(false) }
    var browsers by remember { mutableStateOf<List<PcLink.Browser>?>(null) }
    var phones by remember { mutableStateOf<PcLink.Devices?>(null) }
    var removePhone by remember { mutableStateOf<PcLink.Device?>(null) }
    var login by remember { mutableStateOf(false) }
    var confirmUnpair by remember { mutableStateOf(false) }
    // GrapheneOS: у приложения может быть выключено разрешение «Сеть» — без него ничего не уйдёт.
    var net by remember { mutableStateOf(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { net = PcLink.networkAllowed(ctx) }
    LaunchedEffect(st.linked) { if (st.linked) browsers = runCatching { PcLink.sessions() }.getOrNull() }
    // Список телефонов и новых заявок обновляется, пока экран открыт: новый телефон может попросить разрешения.
    LaunchedEffect(st.linked) { while (st.linked) { phones = runCatching { PcLink.devices() }.getOrNull() ?: phones; delay(3000) } }
    fun reloadPhones() = scope.launch { phones = runCatching { PcLink.devices() }.getOrNull() }

    SubPage("Компьютер", onBack) {
        item { Hint("Входящие SMS, звонки и пропущенные появляются на странице в браузере на ПК. Нужен свой сервер pc-bridge в домашней сети или в VPN. Запросы телефона шифруются ключом, о котором телефон и сервер договорились при подключении; на сервере данные хранятся открытым текстом. Войти на страницу можно только с кодом, подтверждённым на телефоне.") }
        if (!net) item {
            Surface(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(), shape = MaterialTheme.shapes.large, color = cs.errorContainer) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("У «Сообщений» выключено разрешение «Сеть»", style = MaterialTheme.typography.titleSmall)
                    Text("Без него телефон не может связаться с сервером. Включите: Разрешения → Сеть.", style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))) }) { Text("Открыть настройки приложения") }
                }
            }
        }
        if (!st.linked) {
            // Связь сброшена самим телефоном (ключ потерян или его не удалось защитить): почему нужно подключиться заново.
            st.lastError?.let { e -> item {
                Surface(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(), shape = MaterialTheme.shapes.large, color = cs.errorContainer) {
                    Text(e, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                }
            } }
            item {
                var lan by remember { mutableStateOf("") }
                var vpn by remember { mutableStateOf("") }
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(lan, { lan = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Адрес сервера в домашней сети") }, placeholder = { Text("например 192.168.0.10:8790") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    OutlinedTextField(vpn, { vpn = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Адрес через VPN (необязательно)") }, placeholder = { Text("например https://server.example.ts.net") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    Text("Только адреса домашней сети и VPN: 192.168.x.x, 10.x.x.x, 172.16–31.x.x, 100.64–127.x.x, *.ts.net, *.home.arpa, *.local.",
                        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    Button(enabled = busy == null, onClick = {
                        val u = PcAddress.normalize(lan)
                        val v = vpn.takeIf { it.isNotBlank() }?.let { PcAddress.normalize(it) ?: "" }
                        if (u == null || v == "") { msg = "Адрес не подходит: нужен адрес домашней сети или VPN"; return@Button }
                        msg = null; busy = "Подключение…"
                        pendingVpn = v
                        pairJob = scope.launch {
                            try { pairing = PcLink.startPair(u); busy = null }
                            catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (e: Exception) { pairing = null; busy = null; msg = e.message }
                        }
                    }) { Text(busy ?: "Подключить") }
                }
            }
            item {
                Header("Как это устроено")
                Hint("1. Запустите на домашнем компьютере или сервере pc-bridge и откройте его страницу в браузере (по HTTPS или на самом сервере).\n2. Введите здесь его адрес и нажмите «Подключить». Первому телефону понадобится код с сервера из его журнала: его вводят в окне сверки кодов.\n3. На телефоне и на странице появится код из 6 цифр. Если коды совпадают, нажмите на телефоне «Коды совпадают».\n4. Чтобы видеть сообщения, нажмите на странице «Войти» и введите её код здесь: «Войти в браузере».\n\nКод сверки защищает от подмены: если кто-то в сети перехватит подключение, коды будут разными.")
            }
        } else {
            item {
                Surface(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(), shape = MaterialTheme.shapes.large,
                    color = if (st.lastError != null) cs.errorContainer else cs.secondaryContainer) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(if (st.lastError != null) "Нет связи с сервером" else "Подключено", style = MaterialTheme.typography.titleMedium)
                        Text(st.urls.joinToString("\n"), style = MaterialTheme.typography.bodyMedium)
                        Text("Последняя отправка: " + ago(st.lastOkAt), style = MaterialTheme.typography.bodySmall)
                        if (st.queued > 0) Text("Ждут отправки: ${st.queued}", style = MaterialTheme.typography.bodySmall)
                        st.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(enabled = busy == null, onClick = {
                        busy = "Проверка…"
                        scope.launch { val e = PcLink.hello(); if (e == null) PcLink.flush(); msg = e ?: "Связь есть"; busy = null }
                    }) { Text(busy ?: "Проверить связь") }
                    Button(onClick = { login = true }) { Text("Войти в браузере") }
                }
            }
            item { Header("Что отправлять") }
            item {
                val p = st.prefs
                SwitchRow("SMS", "Входящие сообщения", p.sms) { PcLink.setPrefs(p.copy(sms = it)) }
                SwitchRow("Коды подтверждения", "Код виден крупно, его можно скопировать на ПК", p.codes) { PcLink.setPrefs(p.copy(codes = it)) }
                SwitchRow("Спам и реклама", null, p.spam) { PcLink.setPrefs(p.copy(spam = it)) }
                SwitchRow("Входящие звонки", "«Звонит сейчас» на экране ПК (сообщает «Телефон»)", p.calls) { PcLink.setPrefs(p.copy(calls = it)) }
                SwitchRow("Пропущенные", null, p.missed) { PcLink.setPrefs(p.copy(missed = it)) }
            }
            item {
                Header("Адрес через VPN")
                var vpn by remember { mutableStateOf(st.urls.getOrNull(1).orEmpty()) }
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Когда телефон не дома, события уходят по этому адресу (например, через Tailscale).", style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                    OutlinedTextField(vpn, { vpn = it.trim() }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Адрес через VPN") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    OutlinedButton(onClick = {
                        if (vpn.isBlank()) { PcLink.setVpnUrl(null); msg = "Адрес через VPN убран" }
                        else PcAddress.normalize(vpn)?.let { PcLink.setVpnUrl(it); msg = "Сохранено" } ?: run { msg = "Адрес не подходит" }
                    }) { Text("Сохранить") }
                }
            }
            item {
                Header("Управление с ПК")
                val p = st.prefs
                val rs by PcRemote.state.collectAsStateWithLifecycle()
                SwitchRow("Разрешить управление с ПК", "Вся переписка на странице, ответы и новые SMS с ПК, удаление и «прочитано» на телефоне. Пока включено, в шторке тихий значок «Связь с компьютером».", p.remote) { PcLink.setPrefs(p.copy(remote = it)) }
                if (p.remote) {
                    SwitchRow("Звонки с ПК", "Кнопка «Перезвонить» на странице начинает звонок на телефоне (звонит «Телефон»)", p.remoteCalls) { PcLink.setPrefs(p.copy(remoteCalls = it)) }
                    Hint(when {
                        !rs.running -> "Служба не запущена — откройте приложение ещё раз"
                        rs.online -> "На связи" + (if (rs.lastSync > 0) " · переписка: ${rs.synced} SMS, выгружено " + ago(rs.lastSync) else "")
                        else -> rs.error ?: "Нет связи"
                    })
                    TextButton(onClick = { PcRemote.resync(ctx); msg = "Переписка будет выгружена заново" }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Выгрузить переписку заново") }
                }
            }
            item {
                Header("Телефоны")
                val ph = phones
                if (ph == null) Hint("Список недоступен: нет связи с сервером")
                else {
                    val owner = ph.selfIsOwner
                    ph.pending.forEach { p ->
                        Surface(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth(), shape = MaterialTheme.shapes.large, color = cs.tertiaryContainer) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Новый телефон «${p.name}» просит подключиться", style = MaterialTheme.typography.titleSmall)
                                Text(PcCrypto.sasPretty(p.sas), fontSize = 28.sp, fontFamily = FontFamily.Monospace)
                                Text(when {
                                    !owner -> "Разрешить может первый подключённый телефон (владелец) или браузер, где выполнен вход."
                                    p.phoneConfirmed -> "Разрешайте, только если на новом телефоне тот же код."
                                    else -> "Ждём, пока на новом телефоне нажмут «Коды совпадают»."
                                }, style = MaterialTheme.typography.bodySmall)
                                if (owner) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(enabled = p.phoneConfirmed, onClick = { scope.launch { msg = PcLink.deviceAction("approve", p.pairId) ?: "Телефон «${p.name}» подключён"; reloadPhones() } }) { Text("Разрешить") }
                                    OutlinedButton(onClick = { scope.launch { msg = PcLink.deviceAction("reject", p.pairId) ?: "Отклонено"; reloadPhones() } }) { Text("Отклонить") }
                                }
                            }
                        }
                    }
                    ph.devices.forEach { d ->
                        val self = d.id == ph.self
                        ListItem(headlineContent = { Text(d.name + (if (self) " · этот телефон" else "") + (if (d.owner) " · владелец" else "")) },
                            supportingContent = { Text("подключён " + ago(d.pairedAt) + " · был " + ago(d.lastSeen)) },
                            leadingContent = { Icon(Icons.Outlined.Smartphone, null) },
                            trailingContent = if (self || !owner) null else { { TextButton(onClick = { removePhone = d }) { Text("Отключить") } } })
                    }
                    Hint("Ещё один телефон: на нём в «Компьютере» введите тот же адрес сервера. На странице ПК или на телефоне-владельце появится запрос с кодом — разрешите его.")
                }
            }
            item {
                Header("Вошедшие браузеры")
                val list = browsers
                when {
                    list == null -> Hint("Список недоступен: нет связи с сервером")
                    list.isEmpty() -> Hint("Пока ни один браузер не вошёл")
                    else -> list.forEach { b ->
                        ListItem(headlineContent = { Text(b.ua.ifBlank { "Браузер" }) },
                            supportingContent = { Text(b.ip + " · был " + ago(b.lastSeen)) },
                            trailingContent = { TextButton(onClick = { scope.launch { msg = PcLink.revoke(b.id) ?: "Вход отозван"; browsers = runCatching { PcLink.sessions() }.getOrNull() } }) { Text("Выйти") } })
                    }
                }
            }
            item {
                Header("Отключение")
                Hint("Сервер забудет этот телефон. Если он был последним, выйдут и все браузеры. Сообщения на сервере остаются, их удаляют на странице.")
                OutlinedButton(onClick = { confirmUnpair = true }, modifier = Modifier.padding(horizontal = 16.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error)) { Text("Отключить этот телефон") }
            }
        }
        msg?.let { m -> item { Text(m, style = MaterialTheme.typography.bodyMedium, color = cs.primary, modifier = Modifier.padding(16.dp)) } }
    }

    pairing?.let { p ->
        // Сервер свободен: первому телефону нужен код настройки. Он уходит только вместе с «Коды совпадают», зашифрованным.
        var setup by remember(p) { mutableStateOf("") }
        AlertDialog(onDismissRequest = {},
            title = { Text("Сверьте код") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    Text(PcCrypto.sasPretty(p.sas), fontSize = 40.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace)
                    Spacer(Modifier.height(12.dp))
                    if (waitingApproval) {
                        Text("Ждём разрешения. К серверу уже подключён другой телефон: на странице ПК или на телефоне-владельце (Сообщения → Настройки → Компьютер) сверьте этот код и нажмите «Разрешить».")
                        Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        Text("Откройте страницу сервера на компьютере. Если там тот же код — нажмите «Коды совпадают». Если другой — отмените: кто-то мог вмешаться в подключение.")
                        if (p.needsSetup) {
                            Spacer(Modifier.height(12.dp))
                            OutlinedTextField(setup, { setup = it.filter(Char::isDigit).take(8) }, Modifier.fillMaxWidth(), singleLine = true,
                                enabled = !confirming, label = { Text("Код с сервера") }, placeholder = { Text("8 цифр") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                            Text("К серверу ещё не подключён ни один телефон, поэтому первому нужен код настройки. Сервер печатает его при запуске: journalctl -u pc-bridge на сервере или файл setup-code в его папке данных. Неверный код отменяет подключение.",
                                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !confirming && (!p.needsSetup || setup.length == 8), onClick = {
                    confirming = true
                    pairJob = scope.launch {
                        val e = PcLink.confirmPair(p, setup.takeIf { p.needsSetup }) { waitingApproval = true }
                        confirming = false; pairing = null; waitingApproval = false
                        if (e == null) {
                            pendingVpn?.let { PcLink.setVpnUrl(it) }
                            // Код браузера спрашиваем сами только у первого телефона: у следующих на странице обычно уже вошли.
                            msg = if (p.needsSetup) "Подключено. Теперь войдите в браузере."
                                else "Подключено. Новые SMS с этого телефона появятся на странице. Чтобы войти ещё в одном браузере, нажмите «Войти в браузере»."
                            PcLink.hello(); login = p.needsSetup
                        }
                        else msg = e
                    }
                }) { Text("Коды совпадают") }
            },
            dismissButton = { TextButton(onClick = { pairJob?.cancel(); pairing = null; confirming = false; waitingApproval = false; msg = "Подключение отменено" }) { Text("Отмена") } })
    }
    if (login) {
        var code by remember { mutableStateOf("") }
        var err by remember { mutableStateOf<String?>(null) }
        var sending by remember { mutableStateOf(false) }
        // Сначала узнаём у сервера, какой браузер просит войти, и показываем это; вход подтверждается вторым нажатием.
        var who by remember { mutableStateOf<PcLink.LoginInfo?>(null) }
        AlertDialog(onDismissRequest = { login = false },
            title = { Text(if (who == null) "Вход в браузере" else "Разрешить вход?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val w = who
                    if (w == null) {
                        Text("Откройте страницу сервера в браузере и введите шесть цифр с неё. По SMS код не приходит. Если страница уже показывает сообщения, вы вошли и код не нужен.")
                        OutlinedTextField(code, { code = it.filter(Char::isDigit).take(6); err = null }, singleLine = true, label = { Text("Код из 6 цифр") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), isError = err != null,
                            supportingText = err?.let { e -> { Text(e) } })
                    } else {
                        Text("С этим кодом просит войти браузер:")
                        Text(w.ua, style = MaterialTheme.typography.titleMedium)
                        if (w.ip.isNotBlank()) Text("адрес " + w.ip, style = MaterialTheme.typography.bodyMedium)
                        Text("Разрешайте, только если это ваш компьютер и вы сами только что нажали «Войти». Браузер увидит сообщения на сервере.",
                            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        err?.let { Text(it, color = cs.error, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            },
            confirmButton = {
                if (who == null) TextButton(enabled = code.length == 6 && !sending, onClick = {
                    sending = true
                    scope.launch { val (info, e) = PcLink.previewLogin(code); sending = false; if (info != null) who = info else err = e }
                }) { Text("Далее") }
                else TextButton(enabled = !sending, onClick = {
                    sending = true
                    scope.launch { val e = PcLink.approve(code); sending = false; if (e == null) { login = false; msg = "Браузер вошёл"; browsers = runCatching { PcLink.sessions() }.getOrNull() } else err = e }
                }) { Text("Разрешить вход") }
            },
            dismissButton = { TextButton(onClick = { login = false }) { Text("Отмена") } })
    }
    removePhone?.let { d -> AlertDialog(onDismissRequest = { removePhone = null },
        title = { Text("Отключить «${d.name}»?") },
        text = { Text("Его сообщения перестанут приходить на компьютер. Уже полученные останутся.") },
        confirmButton = { TextButton(onClick = { removePhone = null; scope.launch { msg = PcLink.deviceAction("remove", d.id) ?: "Отключён"; reloadPhones() } }) { Text("Отключить") } },
        dismissButton = { TextButton(onClick = { removePhone = null }) { Text("Отмена") } }) }
    if (confirmUnpair) AlertDialog(onDismissRequest = { confirmUnpair = false },
        title = { Text("Отключить этот телефон?") },
        text = { Text("Чтобы снова видеть сообщения на ПК, понадобится подключиться заново и сверить код.") },
        confirmButton = { TextButton(onClick = { confirmUnpair = false; scope.launch { PcLink.unpair(); msg = "Отключено" } }) { Text("Отключить") } },
        dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text("Отмена") } })
}
