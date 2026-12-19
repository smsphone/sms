package app.phoneapps.sms.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.phoneapps.sms.Roles

@Composable
fun OnboardingScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onDone() }
    val role = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Roles.isDefaultSms(ctx)) perms.launch(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.POST_NOTIFICATIONS))
        else onDone()
    }
    val cs = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(32.dp))
        Box(Modifier.size(96.dp).clip(CircleShape).background(cs.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Shield, null, tint = cs.onPrimaryContainer, modifier = Modifier.size(48.dp))
        }
        Spacer(Modifier.height(24.dp))
        Text("Сообщения", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            "Чтобы принимать и отправлять SMS, приложение должно стать приложением сообщений по умолчанию. Всё анализируется на телефоне, тексты никуда не отправляются.",
            style = MaterialTheme.typography.bodyLarge, color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        val colors = ListItemDefaults.colors(containerColor = Color.Transparent)
        Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
            ListItem(colors = colors, leadingContent = { Icon(Icons.Outlined.VerifiedUser, null) },
                headlineContent = { Text("Метки банков") }, supportingContent = { Text("Известные имена 230+ банков и проверка подделок вроде «9ОО»") })
            ListItem(colors = colors, leadingContent = { Icon(Icons.Outlined.Password, null) },
                headlineContent = { Text("Коды всегда приходят") }, supportingContent = { Text("Коды входа и операции не скрываются, код можно скопировать из уведомления") })
            ListItem(colors = colors, leadingContent = { Icon(Icons.Outlined.FolderOff, null) },
                headlineContent = { Text("Спам в отдельной папке") }, supportingContent = { Text("Реклама не засоряет чаты и не присылает уведомлений") })
            ListItem(colors = colors, leadingContent = { Icon(Icons.Outlined.Palette, null) },
                headlineContent = { Text("Material You") }, supportingContent = { Text("Цвета обоев, тёмная тема, свои акценты и размеры") })
        }
        Spacer(Modifier.height(24.dp))
        Button(onClick = { role.launch(Roles.requestIntent(ctx)) }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
            Text("Сделать приложением по умолчанию")
        }
    }
}
