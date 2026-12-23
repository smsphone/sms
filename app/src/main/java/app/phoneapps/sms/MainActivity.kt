package app.phoneapps.sms

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.phoneapps.sms.notify.Notifier
import app.phoneapps.sms.receive.NotificationActionReceiver
import app.phoneapps.sms.smart.Senders
import app.phoneapps.sms.ui.BlockedScreen
import app.phoneapps.sms.ui.ConversationsScreen
import app.phoneapps.sms.ui.NewMessageScreen
import app.phoneapps.sms.ui.OnboardingScreen
import app.phoneapps.sms.ui.SettingsScreen
import app.phoneapps.sms.ui.SpamScreen
import app.phoneapps.sms.ui.ThreadScreen
import app.phoneapps.sms.ui.theme.AppTheme
import app.phoneapps.sms.ui.theme.isDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object Roles {
    /** Демо-сборка ведёт себя как SMS-приложение по умолчанию: без онбординга и запроса роли. */
    fun isDefaultSms(ctx: Context) = BuildConfig.DEMO || ctx.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_SMS) == true
    fun requestIntent(ctx: Context): Intent = ctx.getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_SMS)
}

class MainActivity : ComponentActivity() {
    companion object {
        /** Из уведомления «Доступно обновление»: открыть Настройки → Обновления. */
        const val EXTRA_UPDATES = "open_updates"
    }
    private val incoming = MutableStateFlow<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) incoming.value = intent
        setContent {
            // Настройки — общий StateFlow приложения; до первого чтения (null) ничего не рисуем, чтобы не мигала тема.
            val settings by Graph.settingsState.collectAsStateWithLifecycle()
            val s = settings ?: return@setContent
            AppTheme(s) {
                val dark = isDark(s)
                LaunchedEffect(dark) {
                    val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
                    else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                }
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { Root(incoming) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        incoming.value = intent
    }

    override fun onResume() {
        super.onResume()
        // Роль SMS по умолчанию и разрешения меняются вне приложения — ContentObserver этого не видит.
        Graph.repo.requestRefresh()
        // SIM и разрешение «Телефон» тоже меняются вне приложения.
        Graph.scope.launch(Dispatchers.IO) { app.phoneapps.sms.data.Sims.refresh(applicationContext) }
        app.phoneapps.sms.update.Updater.uiVisible = true
        // Служба управления с ПК запускается отсюда: из фона Android может не дать её запустить.
        app.phoneapps.sms.pc.PcRemote.update(this)
    }

    override fun onPause() { app.phoneapps.sms.update.Updater.uiVisible = false; super.onPause() }
}

@Composable
private fun Root(incoming: MutableStateFlow<Intent?>) {
    val ctx = LocalContext.current
    var isDefault by remember { mutableStateOf(Roles.isDefaultSms(ctx)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { isDefault = Roles.isDefaultSms(ctx) }
    if (!isDefault) {
        OnboardingScreen(onDone = { isDefault = Roles.isDefaultSms(ctx); Graph.repo.requestRefresh() })
    } else {
        AppNav(incoming)
    }
}

/**
 * read = false — не отмечать диалог прочитанным при открытии (открыт чужим приложением или ссылкой).
 * pasted = true — текст вставлен чужой ссылкой, а получатель — банк, короткий номер или буквенное имя: предупредить над полем ввода.
 */
fun threadRoute(threadId: Long, address: String, body: String = "", read: Boolean = true, pasted: Boolean = false) =
    "thread/$threadId?address=${Uri.encode(address)}&body=${Uri.encode(body)}&read=$read&pasted=$pasted"

@Composable
private fun AppNav(incoming: MutableStateFlow<Intent?>) {
    val nav = rememberNavController()
    val ctx = LocalContext.current
    val intent by incoming.collectAsState()
    LaunchedEffect(intent) {
        val i = intent ?: return@LaunchedEffect
        incoming.value = null
        handleIntent(ctx, i, nav)
    }
    NavHost(
        navController = nav, startDestination = "list",
        enterTransition = { slideInHorizontally { it / 5 } + fadeIn() },
        exitTransition = { fadeOut() },
        popEnterTransition = { fadeIn() },
        popExitTransition = { slideOutHorizontally { it / 5 } + fadeOut() },
    ) {
        composable("list") {
            ConversationsScreen(
                onOpen = { t, a -> nav.navigate(threadRoute(t, a)) },
                onNew = { nav.navigate("new") },
                onSpam = { nav.navigate("spam") },
                onBlocked = { nav.navigate("blocked") },
                onSettings = { nav.navigate("settings") },
            )
        }
        composable(
            "thread/{id}?address={address}&body={body}&read={read}&pasted={pasted}",
            arguments = listOf(
                navArgument("id") { type = NavType.LongType },
                navArgument("address") { type = NavType.StringType; defaultValue = "" },
                navArgument("body") { type = NavType.StringType; defaultValue = "" },
                navArgument("read") { type = NavType.BoolType; defaultValue = true },
                navArgument("pasted") { type = NavType.BoolType; defaultValue = false },
            ),
        ) { e ->
            val a = e.arguments!!
            ThreadScreen(a.getLong("id"), a.getString("address").orEmpty(), a.getString("body").orEmpty(),
                autoRead = a.getBoolean("read", true), pastedWarning = a.getBoolean("pasted", false), onBack = { nav.popBackStack() })
        }
        composable("new?body={body}", arguments = listOf(navArgument("body") { type = NavType.StringType; defaultValue = "" })) { e ->
            NewMessageScreen(
                initialBody = e.arguments?.getString("body").orEmpty(),
                onBack = { nav.popBackStack() },
                onOpen = { t, a, body -> nav.navigate(threadRoute(t, a, body)) { popUpTo("list") } },
            )
        }
        composable("spam") { SpamScreen(onBack = { nav.popBackStack() }, onOpen = { t, a -> nav.navigate(threadRoute(t, a)) }) }
        composable("blocked") { BlockedScreen(onBack = { nav.popBackStack() }, onOpen = { t, a -> nav.navigate(threadRoute(t, a)) }) }
        composable("settings") { SettingsScreen(onBack = { nav.popBackStack() }, onBlocked = { nav.navigate("blocked") }, onPc = { nav.navigate("settings/pc") }, onUpdates = { nav.navigate("settings/updates") }) }
        composable("settings/pc") { app.phoneapps.sms.pc.PcScreen(onBack = { nav.popBackStack() }) }
        composable("settings/updates") { app.phoneapps.sms.update.UpdatesScreen(onBack = { nav.popBackStack() }) }
    }
}

private suspend fun handleIntent(ctx: Context, i: Intent, nav: NavHostController) {
    if (i.getBooleanExtra(MainActivity.EXTRA_UPDATES, false)) { nav.navigate("settings/updates") { popUpTo("list") }; return }
    val threadId = i.getLongExtra(NotificationActionReceiver.EXTRA_THREAD, -1L)
    if (threadId >= 0) {
        // thread_id может прислать любое приложение. Отметить прочитанным и снять уведомление можно только
        // из своего уведомления (в нём секрет установки); чужой интент диалог только открывает.
        val own = withContext(Dispatchers.IO) { Notifier.isOwnOpen(ctx, i) }
        nav.navigate(threadRoute(threadId, i.getStringExtra(NotificationActionReceiver.EXTRA_ADDRESS).orEmpty(), read = own)) { popUpTo("list") }
        return
    }
    val body = i.getStringExtra("sms_body") ?: i.getStringExtra(Intent.EXTRA_TEXT) ?: ""
    val data = i.data
    if (data != null && data.scheme in setOf("sms", "smsto", "mms", "mmsto")) {
        val address = Uri.decode(data.schemeSpecificPart.substringBefore('?')).split(';', ',').firstOrNull()?.trim().orEmpty()
        val queryBody = data.schemeSpecificPart.substringAfter("?body=", "").let(Uri::decode)
        if (address.isNotEmpty()) {
            // Только уже существующий диалог: новый в системной базе появится, когда пользователь отправит SMS.
            val t = runCatching { existingThread(address) }.getOrDefault(-1L)
            val text = body.ifEmpty { queryBody }
            val pasted = text.isNotBlank() && withContext(Dispatchers.IO) { riskyRecipient(ctx, address) }
            nav.navigate(threadRoute(t, address, text, read = false, pasted = pasted)) { popUpTo("list") }
        } else nav.navigate("new?body=${Uri.encode(body)}")
        return
    }
    if (i.action == Intent.ACTION_SEND && body.isNotEmpty()) nav.navigate("new?body=${Uri.encode(body)}")
}

/** Получатель — банк (реестр, «мой банк», официальный номер банка, похожее на банк имя), короткий номер или буквенное имя. */
private fun riskyRecipient(ctx: Context, address: String): Boolean {
    if (Senders.kind(address) != Senders.Kind.PHONE) return true
    val info = runCatching { Graph.repo.identify(address) }.getOrNull() ?: return true
    return info.isBank || info.official != null || info.lookalikeOf != null || app.phoneapps.sms.pc.RemoteConfirm.bankPhone(ctx, address)
}

/** Диалог с этим адресом из снимка переписки или -1. В системной базе ничего не создаёт. */
private suspend fun existingThread(address: String): Long {
    val snap = withTimeoutOrNull(5_000) { Graph.repo.state.first { it.loaded } } ?: return -1L
    val key = Senders.prefKey(address)
    if (key.isEmpty()) return -1L
    return withContext(Dispatchers.Default) {
        snap.threads.entries.firstOrNull { (_, items) -> items.firstOrNull()?.let { Senders.prefKey(it.msg.address) == key } == true }?.key ?: -1L
    }
}
