package com.tylermolamphy.sharetocalendar.assist

import android.Manifest
import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tylermolamphy.sharetocalendar.R
import com.tylermolamphy.sharetocalendar.data.PreferencesRepository
import com.tylermolamphy.sharetocalendar.network.ServiceException
import java.io.IOException
import java.time.Duration
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface AssistState {
    data object Starting : AssistState
    data object Listening : AssistState
    data class Thinking(val transcript: String? = null) : AssistState
    data class Saved(val result: Outcome.Saved) : AssistState
    data object Undoing : AssistState
    /** A closing message. [needsSettings] offers a way to fix it, [canRetry] to speak again. */
    data class Message(
        val title: String,
        val detail: String? = null,
        val needsSettings: Boolean = false,
        val canRetry: Boolean = false
    ) : AssistState
}

class AssistViewModel(application: Application) : AndroidViewModel(application) {

    private val store = AssistGraph.captureStore(application)
    private val processor = AssistGraph.processor(application)
    private val preferences = PreferencesRepository(application)
    private val sounds = AssistSounds(application)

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
        job = viewModelScope.launch { listenAndSave() }
    }

    /** The user tapped to say they're done. */
    fun finishSpeaking() {
        stopRequested = true
    }

    fun undo(ref: SavedRef) {
        job?.cancel()
        _state.value = AssistState.Undoing
        job = viewModelScope.launch {
            _state.value = try {
                processor.undo(ref)
                AssistState.Message("Removed")
            } catch (e: ServiceException) {
                AssistState.Message("Couldn't undo", e.message)
            }
        }
    }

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
            AssistGraph.recorderFactory().record(onLevel = { _level.value = it }, stopRequested = { stopRequested })
        } catch (e: IOException) {
            Log.w("AssistViewModel", "Recording failed", e)
            return fail(AssistState.Message("Can't use the microphone", "Another app may be using it.", canRetry = true))
        }
        if (wav == null) return fail(AssistState.Message("Didn't hear anything", canRetry = true))

        _state.value = AssistState.Thinking()
        val capture = withContext(Dispatchers.IO) { store.add(wav, spokenAt) }
        // If the app is killed while working on it, this picks it up
        CaptureWorker.enqueue(app, Duration.ofMinutes(2))

        val outcome = withTimeoutOrNull(INTERACTIVE_TIMEOUT_MS) {
            processor.process(capture.id) { _state.value = AssistState.Thinking(it) }
        } ?: Outcome.Later
        when (outcome) {
            is Outcome.Saved -> {
                _state.value = AssistState.Saved(outcome)
                sounds.play(R.raw.assist_success)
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
