package app.phoneapps.sms.ui

import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import app.phoneapps.sms.notify.SenderSounds

/** Выбор своего звука уведомлений для отправителя (SMS04). */
@Composable
fun SoundDialog(address: String, label: String, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val state = remember(tick) { SenderSounds.state(ctx, address) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) r.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        else @Suppress("DEPRECATION") r.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        when {
            uri == null -> SenderSounds.set(ctx, address, label, null)
            uri == Settings.System.DEFAULT_NOTIFICATION_URI -> SenderSounds.reset(ctx, address)
            else -> SenderSounds.set(ctx, address, label, uri)
        }
        tick++
    }
    val colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Звук уведомлений") },
        text = {
            Column {
                val now = when (state) {
                    SenderSounds.State.Default -> "Как у всех сообщений"
                    is SenderSounds.State.Custom -> state.title + if (state.blocked) " · уведомления выключены в системе" else ""
                }
                Text("Сейчас: $now", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ListItem(
                    colors = colors, modifier = Modifier.clickable {
                        picker.launch(Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
                            .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                            .putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Звук для: $label")
                            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                            .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, SenderSounds.current(ctx, address)))
                    },
                    leadingContent = { Icon(Icons.Outlined.MusicNote, null) },
                    headlineContent = { Text("Выбрать мелодию") },
                )
                ListItem(
                    colors = colors, modifier = Modifier.clickable { SenderSounds.set(ctx, address, label, null); tick++ },
                    leadingContent = { Icon(Icons.Outlined.NotificationsOff, null) },
                    headlineContent = { Text("Без звука") },
                    supportingContent = { Text("Уведомление придёт тихо") },
                )
                if (state is SenderSounds.State.Custom) {
                    ListItem(
                        colors = colors, modifier = Modifier.clickable { SenderSounds.reset(ctx, address); tick++ },
                        leadingContent = { Icon(Icons.Outlined.Restore, null) },
                        headlineContent = { Text("Как у всех сообщений") },
                    )
                    ListItem(
                        colors = colors, modifier = Modifier.clickable { ctx.startActivity(SenderSounds.systemSettings(ctx, state.channelId)) },
                        leadingContent = { Icon(Icons.Outlined.Tune, null) },
                        headlineContent = { Text("Вибрация и остальное") },
                        supportingContent = { Text("Системные настройки этого отправителя") },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Готово") } },
    )
}
