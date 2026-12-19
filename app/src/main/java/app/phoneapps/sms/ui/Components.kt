package app.phoneapps.sms.ui

import androidx.compose.foundation.background
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountBalance
import androidx.compose.material.icons.outlined.GppBad
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.ReportProblem
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.phoneapps.sms.smart.Risk
import app.phoneapps.sms.smart.RiskLevel
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Senders

@Composable
fun Avatar(sender: SenderInfo, size: Dp = 48.dp) {
    val cs = MaterialTheme.colorScheme
    // Своё оформление пользователя важнее автоматического; у подделки банка — всегда красный щит.
    val look = rememberLook(Senders.prefKey(sender.address))
    if (look != null && sender.lookalikeOf == null) {
        LookAvatar(look, size, (sender.contactName ?: sender.display).firstOrNull { it.isLetter() }, cs.primaryContainer, cs.onPrimaryContainer)
        return
    }
    // Известный банк из реестра — оригинальный логотип (кроме подделок и контактов).
    if (sender.lookalikeOf == null && sender.contactName == null && sender.bank != null && !sender.bank.shared && BankLogo(sender.official?.logo, size)) return
    // Известная организация (Госуслуги, mos.ru, магазины…) — её логотип.
    if (sender.lookalikeOf == null && sender.contactName == null && sender.org?.logo != null && BankLogo(sender.org.logo, size)) return
    val palette = listOf(
        cs.primaryContainer to cs.onPrimaryContainer,
        cs.secondaryContainer to cs.onSecondaryContainer,
        cs.tertiaryContainer to cs.onTertiaryContainer,
    )
    val (bg, fg) = when {
        sender.lookalikeOf != null -> cs.errorContainer to cs.onErrorContainer
        else -> palette[(sender.address.hashCode() and 0x7fffffff) % palette.size]
    }
    Box(Modifier.size(size).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        val letter = (sender.contactName ?: sender.address.takeIf { sender.kind == Senders.Kind.ALPHA })
            ?.firstOrNull { it.isLetter() }?.uppercaseChar()
        when {
            sender.lookalikeOf != null -> Icon(Icons.Outlined.GppBad, null, tint = fg, modifier = Modifier.size(size * 0.5f))
            sender.isBank && sender.contactName == null -> Icon(Icons.Outlined.AccountBalance, null, tint = fg, modifier = Modifier.size(size * 0.5f))
            letter != null -> Text(letter.toString(), color = fg, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            else -> Icon(Icons.Outlined.Person, null, tint = fg, modifier = Modifier.size(size * 0.55f))
        }
    }
}

/** Маленький значок рядом с именем: банк / подделка банка. */
@Composable
fun SenderMark(sender: SenderInfo) {
    val cs = MaterialTheme.colorScheme
    when {
        sender.lookalikeOf != null -> Icon(Icons.Outlined.GppBad, "Похоже на подделку", tint = cs.error, modifier = Modifier.padding(start = 4.dp).size(16.dp))
        sender.isBank -> Icon(Icons.Outlined.VerifiedUser, "Известный отправитель банка", tint = cs.primary, modifier = Modifier.padding(start = 4.dp).size(16.dp))
    }
}

@Composable
fun Pill(text: String, icon: ImageVector? = null, container: Color, content: Color) {
    Surface(color = container, contentColor = content, shape = RoundedCornerShape(50)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) { Icon(icon, null, modifier = Modifier.size(14.dp)); Spacer(Modifier.width(4.dp)) }
            Text(text, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
fun RiskCard(risks: List<Risk>, modifier: Modifier = Modifier) {
    if (risks.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    val danger = risks.any { it.level == RiskLevel.DANGER }
    Surface(
        color = if (danger) cs.errorContainer else cs.secondaryContainer,
        contentColor = if (danger) cs.onErrorContainer else cs.onSecondaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (r in risks) Row(verticalAlignment = Alignment.Top) {
                Icon(if (r.level == RiskLevel.DANGER) Icons.Outlined.ReportProblem else Icons.Outlined.Info, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(r.text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/**
 * Карточка отправителя вверху чата: кто это, чему можно доверять и полные технические данные.
 * Текст можно выделить и скопировать.
 */
@Composable
fun SenderCard(sender: SenderInfo, showVerdict: Boolean = true) {
    val cs = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val verdict: Triple<String, String, Boolean>? = if (!showVerdict) null else when {
        sender.lookalikeOf != null -> Triple(
            "Похоже на подделку «${sender.lookalikeOf}»",
            "Имя отправителя только похоже на банковское. Не переходите по ссылкам и не звоните по номерам из этих сообщений.", true,
        )
        sender.bank?.shared == true -> Triple(
            "Банковский шлюз",
            "Этим именем пользуются несколько банков: ${sender.bank.names.take(4).joinToString()}.", false,
        )
        sender.bank != null -> Triple(
            "Известный отправитель банка: ${sender.bank.title}",
            "Имя совпадает с реестром банков. Но имя в SMS можно подделать, поэтому ниже проверяется и текст. Банк никогда не просит назвать код из SMS.", false,
        )
        sender.userTrusted -> Triple("Вы отметили отправителя как свой банк", "Метка поставлена вручную.", false)
        else -> null
    }
    val danger = verdict?.third == true
    Surface(
        color = if (danger) cs.errorContainer else cs.surfaceContainerHigh,
        contentColor = if (danger) cs.onErrorContainer else cs.onSurface,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.clickable { open = !open }.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when { danger -> Icons.Outlined.GppBad; verdict != null -> Icons.Outlined.VerifiedUser; else -> Icons.Outlined.Info }, null,
                    tint = if (danger) cs.onErrorContainer else cs.primary, modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(verdict?.first ?: "Об отправителе", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (open) "Свернуть" else "Подробнее", modifier = Modifier.size(20.dp))
            }
            if (verdict != null) {
                Spacer(Modifier.size(6.dp))
                Text(verdict.second, style = MaterialTheme.typography.bodySmall, color = if (danger) cs.onErrorContainer else cs.onSurfaceVariant)
            }
            Spacer(Modifier.size(6.dp))
            Text(
                Senders.kindLabel(sender.kind).replaceFirstChar { it.uppercase() } + ": " + Senders.technical(sender.address),
                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
            )
            if (open) {
                Spacer(Modifier.size(8.dp))
                SelectionContainer { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { for ((k, v) in senderFacts(sender)) InfoLine(k, v) } }
            }
        }
    }
}

/** Все известные факты об отправителе, по строке на факт. */
fun senderFacts(s: SenderInfo): List<Pair<String, String>> = buildList {
    add("Адрес, как пришёл" to "«${s.address}»")
    add("Тип" to Senders.kindLabel(s.kind))
    Senders.e164(s.address)?.let { add("Международный формат" to it) }
    s.contactName?.let { add("Контакт" to it) }
    if (s.hiddenContact) add("Скрытый контакт" to "хранится только в «Телефоне», другим приложениям не виден")
    s.bank?.let { add(if (it.shared) "Банки с этим именем" to it.names.joinToString() else "Банк по реестру" to it.title) }
    s.official?.let { o ->
        if (o.short.isNotEmpty()) add("Короткие номера банка" to o.short.joinToString())
        if (o.phones.isNotEmpty()) add("Телефоны банка" to o.phones.joinToString { Senders.pretty(it) })
        if (o.callsFrom.isNotEmpty()) add("Банк звонит с" to o.callsFrom.joinToString { Senders.pretty(it) })
        if (o.domains.isNotEmpty()) add("Сайты банка" to o.domains.joinToString())
        if (o.src.isNotBlank()) add("Источник справочника" to o.src)
    }
    s.lookalikeOf?.let { add("Похоже на" to it) }
    if (s.bank == null && s.lookalikeOf == null && s.contactName == null) add("Реестр банков" to "не найден")
    if (s.userTrusted) add("Ваше правило" to "мой банк")
    if (s.allSpam) add("Ваше правило" to "всё от отправителя в спам")
}

@Composable
private fun InfoLine(k: String, v: String) {
    Row {
        Text("$k: ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(v, style = MaterialTheme.typography.bodySmall)
    }
}
