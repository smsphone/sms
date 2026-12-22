package app.phoneapps.sms

import android.app.Application
import android.os.StrictMode
import android.provider.ContactsContract
import app.phoneapps.sms.data.AppSettings
import app.phoneapps.sms.data.ContactsCache
import app.phoneapps.sms.data.LocalStore
import app.phoneapps.sms.data.SettingsRepo
import app.phoneapps.sms.data.SmsRepository
import app.phoneapps.sms.data.contentChanges
import app.phoneapps.sms.notify.Notifier
import app.phoneapps.sms.smart.BankRegistry
import app.phoneapps.sms.smart.NumberInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SmsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Только в debug: чтение диска/сети в главном потоке и утечки — в logcat. В release StrictMode не включается.
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build())
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectAll().penaltyLog().build())
        }
        app.phoneapps.sms.ui.Looks.init(this)
        app.phoneapps.sms.smart.Orgs.init(this)
        Graph.init(this)
        // «Компьютер» и обновления: состояние из своих SharedPreferences, неотправленное — отправить.
        app.phoneapps.sms.pc.PcLink.init(this)
        app.phoneapps.sms.update.Updater.init(this)
        Graph.scope.launch(Dispatchers.IO) { app.phoneapps.sms.data.Sims.refresh(this@SmsApp) }
        if (!BuildConfig.DEMO) Graph.scope.launch { app.phoneapps.sms.pc.PcLink.flush() }
    }
}

/** Простые синглтоны приложения: без DI-фреймворка, чтобы старт был быстрым. */
object Graph {
    lateinit var app: Application; private set
    lateinit var settings: SettingsRepo; private set
    /** Настройки для экранов: одна подписка на DataStore на всё приложение; null — ещё не прочитаны. */
    lateinit var settingsState: StateFlow<AppSettings?>; private set
    lateinit var store: LocalStore; private set
    lateinit var registry: BankRegistry; private set
    lateinit var contacts: ContactsCache; private set
    lateinit var repo: SmsRepository; private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Диалог, открытый на экране прямо сейчас: для него не показываем уведомление. */
    @Volatile var openThread: Long = -1L

    fun init(a: Application) {
        app = a
        settings = SettingsRepo(a)
        settingsState = settings.flow.stateIn(scope, SharingStarted.Eagerly, null)
        store = LocalStore(a)
        registry = BankRegistry(a)
        contacts = ContactsCache(a)
        repo = SmsRepository(a, store, registry, contacts, settings, scope)
        Notifier.createChannels(a)
        // Демо-сборка: за контактами и «Телефоном» не следим — данные вымышленные и не меняются.
        if (!BuildConfig.DEMO) observeChanges(a)
        // Первый снимок готовим сразу при старте, чтобы список открылся уже заполненным.
        scope.launch { repo.state.first { it.loaded } }
    }

    private fun observeChanges(a: Application) {
        // Кеш имён контактов нужен и уведомлениям в фоне, поэтому этот наблюдатель живёт всё время.
        scope.launch {
            a.contentResolver.contentChanges(ContactsContract.Contacts.CONTENT_URI).collect { contacts.clear(); repo.requestRefresh() }
        }
        // Скрытые контакты в «Телефоне» изменились (он шлёт notifyChange) — сбросить кеш имён от него.
        scope.launch {
            a.contentResolver.contentChanges(NumberInfo.CHANGES_URI).collect {
                NumberInfo.clear(); repo.requestRefresh()
            }
        }
    }
}
