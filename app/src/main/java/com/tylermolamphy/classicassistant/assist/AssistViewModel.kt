package com.tylermolamphy.classicassistant.assist

import android.Manifest
import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tylermolamphy.classicassistant.R
import com.tylermolamphy.classicassistant.data.PreferencesRepository
import com.tylermolamphy.classicassistant.network.ServiceException
import java.io.IOException
import java.time.Duration
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface AssistState {
    data object Starting : AssistState
    data object Listening : AssistState
    /** Sending the recording, of which the share [sent] has gone out, then waiting for replies. */
    data class Thinking(val sent: Float = 0f, val transcript: String? = null) : AssistState
    /** What was added from the recording [captureId], and what wasn't. */
    data class Saved(
        val captureId: String,
        val items: List<SavedRow>,
        val unsaved: Unsaved? = null,
        val rejected: List<Rejected> = emptyList()
    ) : AssistState
    /** A closing message. [needsSettings] offers a way to fix it, [canRetry] to speak again. */
    data class Message(
        val title: String,
        val detail: String? = null,
        val needsSettings: Boolean = false,
        val canRetry: Boolean = false
    ) : AssistState
}

/** A saved item on the result card. */
data class SavedRow(val saved: SavedItem, val status: Status = Status.ADDED, val error: String? = null) {
    enum class Status { ADDED, REMOVING, REMOVED }
}

class AssistViewModel(application: Application) : AndroidViewModel(application) {

    private val store = AssistGraph.captureStore(application)
    private val processor = AssistGraph.processor(application, onScreen = true)
    private val preferences = PreferencesRepository(application)
    private val sounds = AssistSounds(application)
    private val music = SpeakerMusic(application)

    private val _state = MutableStateFlow<AssistState>(AssistState.Starting)
    val state: StateFlow<AssistState> = _state.asStateFlow()

    private val _level = MutableStateFlow(0f)
    /** Voice loudness from 0 to 1 while listening. */
    val level: StateFlow<Float> = _level.asStateFlow()

    private var job: Job? = null
    @Volatile private var stopRequested = false

    /** Starts listening, unless it already is or a recording is still being handled. */
    fun start() {
        if (job?.isActive == true) return
        stopRequested = false
        _level.value = 0f
        _state.value = AssistState.Starting
        job = viewModelScope.launch { music.pausedDuring { listenAndSave() } }
    }

    /** The user tapped to say they're done. */
    fun finishSpeaking() {
        stopRequested = true
    }

    /** Like [finishSpeaking], but returns false and does nothing if it isn't listening. */
    fun finishListening(): Boolean {
        if (_state.value != AssistState.Listening) return false
        finishSpeaking()
        return true
    }

    /** Throws away what is being said. Returns false and does nothing if it isn't listening. */
    fun cancelListening(): Boolean {
        if (_state.value != AssistState.Listening) return false
        // Nothing is stored until listening ends
        job?.cancel()
        return true
    }

    fun undo(ref: SavedRef) {
        val shown = _state.value as? AssistState.Saved ?: return
        viewModelScope.launch { remove(shown.captureId, listOf(ref)) }
    }

    /** Removes everything that came from the recording, and stops the rest from being added. */
    fun undoAll() {
        val shown = _state.value as? AssistState.Saved ?: return
        viewModelScope.launch {
            if (shown.unsaved != null) {
                processor.discard(shown.captureId)
                updateSaved(shown.captureId) { it.copy(unsaved = null) }
            }
            remove(shown.captureId, shown.items.map { it.saved.ref })
        }
    }

    /** Adds an alarm that couldn't be set to the calendar, with a reminder. */
    fun addToCalendar(rejected: Rejected) {
        val shown = _state.value as? AssistState.Saved ?: return
        // Taken off the card first, so that tapping twice doesn't add it twice
        if (rejected !in shown.rejected) return
        updateSaved(shown.captureId) { it.copy(rejected = it.rejected - rejected) }
        viewModelScope.launch {
            val saved = try {
                processor.saveAlarmAsEvent(rejected.item)
            } catch (e: ServiceException) {
                updateSaved(shown.captureId) {
                    it.copy(rejected = it.rejected + rejected.copy(reason = e.message.orEmpty()))
                }
                return@launch
            }
            updateSaved(shown.captureId) { it.copy(items = it.items + SavedRow(saved)) }
        }
    }

    private suspend fun remove(captureId: String, refs: List<SavedRef>) {
        val removing = refs.filter { ref ->
            val shown = _state.value as? AssistState.Saved
            shown?.captureId == captureId && ref !is SavedRef.Clock &&
                shown.items.any { it.saved.ref == ref && it.status == SavedRow.Status.ADDED }
        }
        removing.forEach { ref -> updateRow(captureId, ref) { it.copy(status = SavedRow.Status.REMOVING, error = null) } }
        removing.forEach { ref ->
            val error = try {
                processor.undo(ref)
                null
            } catch (e: ServiceException) {
                e.message
            }
            updateRow(captureId, ref) {
                if (error == null) it.copy(status = SavedRow.Status.REMOVED)
                else it.copy(status = SavedRow.Status.ADDED, error = "Couldn't undo. $error")
            }
        }
        _state.update { current ->
            val allGone = current is AssistState.Saved && current.captureId == captureId &&
                current.unsaved == null && current.rejected.isEmpty() && current.items.all { it.status == SavedRow.Status.REMOVED }
            if (allGone) AssistState.Message("Removed") else current
        }
    }

    private fun updateRow(captureId: String, ref: SavedRef, change: (SavedRow) -> SavedRow) =
        updateSaved(captureId) { shown ->
            shown.copy(items = shown.items.map { if (it.saved.ref == ref) change(it) else it })
        }

    /** Does nothing if the screen has moved on, e.g. because the user is speaking again. */
    private fun updateSaved(captureId: String, change: (AssistState.Saved) -> AssistState.Saved) =
        _state.update { if (it is AssistState.Saved && it.captureId == captureId) change(it) else it }

    private suspend fun listenAndSave() {
        val app = getApplication<Application>()
        val missing = when {
            !app.hasPermission(Manifest.permission.RECORD_AUDIO) -> "Allow microphone access first."
            preferences.voiceConfig.first().openRouterKey == null -> "Add your OpenRouter key first."
            else -> null
        }
        if (missing != null) {
            _state.value = AssistState.Message("Finish setting up", missing, needsSettings = true)
            return
        }

        sounds.play(R.raw.assist_listening)
        _state.value = AssistState.Listening
        val spokenAt = ZonedDateTime.now()
        val wav = try {
            AssistGraph.recorderFactory(app).record(onLevel = { _level.value = it }, stopRequested = { stopRequested })
        } catch (e: IOException) {
            Log.w("AssistViewModel", "Recording failed", e)
            return fail(AssistState.Message("Can't use the microphone", "Another app may be using it.", canRetry = true))
        }
        if (wav == null) return fail(AssistState.Message("Didn't hear anything", canRetry = true))

        _state.value = AssistState.Thinking()
        val capture = withContext(Dispatchers.IO) { store.add(wav, spokenAt) }
        // If the app is killed while working on it, this picks it up
        CaptureWorker.enqueue(app, Duration.ofMinutes(2))

        val savedSoFar = mutableListOf<SavedItem>()
        val outcome = withTimeoutOrNull(INTERACTIVE_TIMEOUT_MS) {
            processor.process(
                capture.id,
                onSent = { sent ->
                    _state.update { if (it is AssistState.Thinking) it.copy(sent = sent) else it }
                },
                onTranscript = { _state.value = AssistState.Thinking(sent = 1f, transcript = it) },
                onSaved = { savedSoFar += it }
            )
        } ?: run {
            val latest = withContext(Dispatchers.IO) { store.get(capture.id) }
            val rejected = latest?.rejected.orEmpty()
            if (savedSoFar.isEmpty() && rejected.isEmpty()) return@run Outcome.Later
            // Took too long, but part of it was handled
            val left = latest?.unsaved?.size ?: 0
            Outcome.Saved(savedSoFar.toList(), if (left > 0) Unsaved(left, reason = null) else null, rejected)
        }
        when (outcome) {
            is Outcome.Saved -> {
                if (outcome.unsaved != null && outcome.unsaved.reason == null) CaptureWorker.enqueue(app, RETRY_DELAY)
                _state.value = AssistState.Saved(capture.id, outcome.items.map { SavedRow(it) }, outcome.unsaved, outcome.rejected)
                sounds.play(if (outcome.unsaved == null && outcome.rejected.isEmpty()) R.raw.assist_success else R.raw.assist_problem)
            }
            Outcome.Later -> {
                CaptureWorker.enqueue(app, RETRY_DELAY)
                fail(AssistState.Message("Saved for later", "It will be added when the connection works again."))
            }
            is Outcome.Blocked ->
                fail(AssistState.Message("Kept, but not added yet", outcome.reason, needsSettings = true))
            is Outcome.NotUnderstood ->
                fail(AssistState.Message("Not sure what to add", "“${outcome.transcript}”", canRetry = true))
            Outcome.Nothing -> fail(AssistState.Message("Didn't catch that", canRetry = true))
        }
    }

    private suspend fun fail(message: AssistState.Message) {
        _state.value = message
        sounds.play(R.raw.assist_problem)
    }

    /** The screen was left. Anything being worked on is finished in the background. */
    override fun onCleared() {
        if (_state.value is AssistState.Thinking) CaptureWorker.enqueue(getApplication())
    }

    private companion object {
        const val INTERACTIVE_TIMEOUT_MS = 25_000L
        val RETRY_DELAY: Duration = Duration.ofSeconds(10)
    }
}
