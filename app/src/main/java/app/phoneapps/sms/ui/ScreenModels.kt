package app.phoneapps.sms.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.phoneapps.sms.Graph
import app.phoneapps.sms.data.AppSettings
import app.phoneapps.sms.data.Item
import app.phoneapps.sms.data.Snapshot
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn

/** Настройки для экрана: общий StateFlow приложения без null (до первого чтения — значения по умолчанию). */
private fun ViewModel.screenSettings(): StateFlow<AppSettings> =
    Graph.settingsState.filterNotNull().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Graph.settingsState.value ?: AppSettings())

/** Список диалогов и «Спам и реклама»: снимок репозитория (сам следит за SMS через ContentObserver) и настройки. */
class ConversationsViewModel : ViewModel() {
    val snapshot: StateFlow<Snapshot> = Graph.repo.state
    val settings: StateFlow<AppSettings> = screenSettings()
}

/** Один диалог: сообщения из общего снимка (кеш — сразу последний известный список) и настройки. */
class ThreadViewModel(private val threadId: Long) : ViewModel() {
    private val repo = Graph.repo
    val items: StateFlow<List<Item>> = repo.thread(threadId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), repo.state.value.threads[threadId].orEmpty())
    val settings: StateFlow<AppSettings> = screenSettings()

    /** Отметить входящие прочитанными; список обновится сам. */
    suspend fun markRead() = repo.markRead(threadId)

    companion object {
        fun factory(threadId: Long) = viewModelFactory { initializer { ThreadViewModel(threadId) } }
    }
}
