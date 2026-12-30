package net.molamphy.tyler.classicassistant.viewmodel

import android.Manifest
import android.app.Application
import android.app.role.RoleManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.time.LocalTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.molamphy.tyler.classicassistant.BuildConfig
import net.molamphy.tyler.classicassistant.assist.AssistGraph
import net.molamphy.tyler.classicassistant.assist.Capture
import net.molamphy.tyler.classicassistant.assist.CaptureWorker
import net.molamphy.tyler.classicassistant.assist.InboxReminderScheduler
import net.molamphy.tyler.classicassistant.assist.InboxReminders
import net.molamphy.tyler.classicassistant.assist.VoiceConfig
import net.molamphy.tyler.classicassistant.assist.WordCorrection
import net.molamphy.tyler.classicassistant.assist.hasPermission
import net.molamphy.tyler.classicassistant.data.PreferencesRepository
import net.molamphy.tyler.classicassistant.network.ServiceException
import net.molamphy.tyler.classicassistant.network.TickTickProject
import net.molamphy.tyler.classicassistant.pebble.WatchApp

/** Things outside the app's own settings that the assistant depends on. */
data class SetupStatus(
    val isAssistant: Boolean = false,
    val microphone: Boolean = false,
    val notifications: Boolean = false,
    /** Null if there is no Pebble app on this phone. */
    val watch: WatchStatus? = null
)

data class WatchStatus(
    /** Whether the Pebble app was given this version of the watch app. */
    val isCurrent: Boolean,
    val wasInstalled: Boolean,
    /** Whether timers and alarms can be set while the phone isn't in use. */
    val canSetTimers: Boolean
)

/** A row of the word corrections. [id] stays the same while it's edited. */
data class CorrectionRow(val id: Int, val correction: WordCorrection)

/** Progress and result of checking a key with its service. */
sealed interface KeyCheck {
    data object Idle : KeyCheck
    data object Checking : KeyCheck
    data object Works : KeyCheck
    data class Failed(val reason: String) : KeyCheck
}

class VoiceSettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val preferences = PreferencesRepository(application)
    private val store = AssistGraph.captureStore(application)

    val config: StateFlow<VoiceConfig?> = preferences.voiceConfig
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val inboxReminders: StateFlow<InboxReminders> = preferences.inboxReminders
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), InboxReminders())

    private val _setup = MutableStateFlow(SetupStatus())
    val setup: StateFlow<SetupStatus> = _setup.asStateFlow()

    private val _pending = MutableStateFlow<List<Capture>>(emptyList())
    val pending: StateFlow<List<Capture>> = _pending.asStateFlow()

    private val _openRouterCheck = MutableStateFlow<KeyCheck>(KeyCheck.Idle)
    val openRouterCheck: StateFlow<KeyCheck> = _openRouterCheck.asStateFlow()

    private val _tickTickCheck = MutableStateFlow<KeyCheck>(KeyCheck.Idle)
    val tickTickCheck: StateFlow<KeyCheck> = _tickTickCheck.asStateFlow()

    private val _projects = MutableStateFlow<List<TickTickProject>>(emptyList())
    val projects: StateFlow<List<TickTickProject>> = _projects.asStateFlow()

    /** Null until loaded. Every change is saved right away. Compose state, so that typing never lags behind. */
    var corrections by mutableStateOf<List<CorrectionRow>?>(null)
        private set
    private var nextCorrectionId = 0

    init {
        viewModelScope.launch {
            corrections = preferences.wordCorrections.first().map { CorrectionRow(nextCorrectionId++, it) }
        }
    }

    /** Returns the id of the new, empty row. */
    fun addCorrection(): Int {
        val row = CorrectionRow(nextCorrectionId++, WordCorrection())
        changeCorrections { it + row }
        return row.id
    }

    fun editCorrection(id: Int, correction: WordCorrection) =
        changeCorrections { rows -> rows.map { if (it.id == id) it.copy(correction = correction) else it } }

    fun removeCorrection(id: Int) = changeCorrections { rows -> rows.filterNot { it.id == id } }

    private fun changeCorrections(change: (List<CorrectionRow>) -> List<CorrectionRow>) {
        corrections = change(corrections ?: return)
        viewModelScope.launch {
            // Leaving the screen right after typing mustn't lose the last change
            withContext(NonCancellable) {
                preferences.setWordCorrections { corrections.orEmpty().map { it.correction } }
            }
        }
    }

    /** Call when the screen is shown: these can all change while the user is elsewhere. */
    fun refresh() {
        viewModelScope.launch {
            val app = getApplication<Application>()
            _setup.value = SetupStatus(
                isAssistant = isAssistant(),
                microphone = app.hasPermission(Manifest.permission.RECORD_AUDIO),
                notifications = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    app.hasPermission(Manifest.permission.POST_NOTIFICATIONS),
                watch = watchStatus()
            )
            loadPending()
            // Android drops alarms when it force-stops an app
            InboxReminderScheduler.sync(app)
        }
    }

    private suspend fun watchStatus(): WatchStatus? = withContext(Dispatchers.IO) {
        val app = getApplication<Application>()
        if (!WatchApp.canInstall(app)) return@withContext null
        val installed = preferences.watchAppVersion.first()
        WatchStatus(
            isCurrent = installed == BuildConfig.WATCH_APP_VERSION,
            wasInstalled = installed != null,
            canSetTimers = Settings.canDrawOverlays(app)
        )
    }

    /** Hands the watch app to the Pebble app, using [open] to open it. */
    fun installWatchApp(open: (Intent) -> Boolean) {
        viewModelScope.launch {
            val intent = withContext(Dispatchers.IO) { WatchApp.installIntent(getApplication()) } ?: return@launch
            if (open(intent)) preferences.setWatchAppVersion(BuildConfig.WATCH_APP_VERSION)
        }
    }

    fun saveOpenRouterKey(key: String) {
        viewModelScope.launch {
            preferences.setOpenRouterKey(key.trim())
            checkOpenRouter()
        }
    }

    fun checkOpenRouter() = check(_openRouterCheck, { it.openRouterKey }) { key ->
        AssistGraph.openRouter(key).checkKey()
    }

    fun removeOpenRouterKey() {
        _openRouterCheck.value = KeyCheck.Idle
        viewModelScope.launch { preferences.setOpenRouterKey(null) }
    }

    fun saveTickTickToken(token: String) {
        viewModelScope.launch {
            preferences.setTickTickToken(token.trim())
            InboxReminderScheduler.sync(getApplication())
            checkTickTick()
        }
    }

    /** Also loads the lists to choose from. */
    fun checkTickTick() = check(_tickTickCheck, { it.tickTickToken }) { token ->
        _projects.value = AssistGraph.tickTick(token).getProjects()
    }

    fun removeTickTickToken() {
        _tickTickCheck.value = KeyCheck.Idle
        _projects.value = emptyList()
        viewModelScope.launch {
            preferences.setTickTickToken(null)
            InboxReminderScheduler.sync(getApplication())
        }
    }

    fun setInboxReminders(enabled: Boolean) = changeInboxReminders { it.copy(enabled = enabled) }

    fun addInboxReminder(time: LocalTime) = changeInboxReminders { it.with(time) }

    fun removeInboxReminder(time: LocalTime) = changeInboxReminders { it.without(time) }

    private fun changeInboxReminders(change: (InboxReminders) -> InboxReminders) {
        viewModelScope.launch {
            // Leaving the screen right away mustn't leave the alarm at an old time
            withContext(NonCancellable) {
                preferences.updateInboxReminders(change)
                InboxReminderScheduler.sync(getApplication())
            }
        }
    }

    /** Null chooses the inbox. */
    fun selectProject(project: TickTickProject?) {
        viewModelScope.launch { preferences.setTickTickProject(project?.id, project?.name) }
    }

    fun saveModels(speech: String, text: String) {
        viewModelScope.launch { preferences.setModels(speech, text) }
    }

    /** Tries everything pending again, including items that needed attention. */
    fun retryPending() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.unblockAll() }
            CaptureWorker.enqueue(getApplication())
            loadPending()
        }
    }

    fun discard(capture: Capture) {
        _pending.update { list -> list.filterNot { it.id == capture.id } }
        viewModelScope.launch(Dispatchers.IO) {
            AssistGraph.log(getApplication()).discarded(capture.id)
            store.remove(capture.id)
            CaptureWorker.cancelQuestions(getApplication(), capture.id, capture.questions.map { it.index })
        }
    }

    private suspend fun loadPending() {
        _pending.value = withContext(Dispatchers.IO) { store.list() }
    }

    private fun check(
        result: MutableStateFlow<KeyCheck>,
        key: (VoiceConfig) -> String?,
        request: suspend (String) -> Unit
    ) {
        result.value = KeyCheck.Checking
        viewModelScope.launch {
            result.value = try {
                val value = withContext(Dispatchers.IO) { key(preferences.voiceConfig.first()) }
                if (value == null) {
                    KeyCheck.Idle
                } else {
                    request(value)
                    if (store.list().isNotEmpty()) retryPending()
                    KeyCheck.Works
                }
            } catch (e: ServiceException) {
                KeyCheck.Failed(e.message.orEmpty())
            } catch (e: IllegalArgumentException) {
                // OkHttp rejects header values with characters no real key has
                KeyCheck.Failed("That doesn't look like a valid key.")
            }
        }
    }

    private fun isAssistant(): Boolean {
        val app = getApplication<Application>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return app.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        }
        return Settings.Secure.getString(app.contentResolver, "assistant").orEmpty()
            .startsWith("${app.packageName}/")
    }
}
