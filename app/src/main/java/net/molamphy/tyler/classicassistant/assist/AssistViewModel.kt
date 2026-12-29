package net.molamphy.tyler.classicassistant.assist

import android.Manifest
import android.app.Application
import android.util.Log
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.molamphy.tyler.classicassistant.R
import net.molamphy.tyler.classicassistant.data.PreferencesRepository

sealed interface AssistState {
    data object Starting : AssistState
    data object Listening : AssistState
    /** Sending the recording, of which the share [sent] has gone out, then waiting for replies. */
    data class Thinking(val sent: Float = 0f) : AssistState
    /** Whether to add an event that overlaps with others. It's number [position] of [count] to ask about. */
    data class Asking(val question: Question, val position: Int, val count: Int) : AssistState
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

class AssistViewModel(application: Application) :
    CaptureViewModel(application, onScreen = true, initial = AssistState.Starting) {

    private val preferences = PreferencesRepository(application)
    private val sounds = AssistSounds(application)
    private val music = SpeakerMusic(application)

    private val _level = MutableStateFlow(0f)
    /** Voice loudness from 0 to 1 while listening. */
    val level: StateFlow<Float> = _level.asStateFlow()

    private var job: Job? = null
    @Volatile private var stopRequested = false
    private var cancelledByUser = false
    private var retryRequested = false

    /** Starts listening, unless it already is or a recording is still being handled. */
    fun start() {
        if (job?.isActive == true) return
        cancelledByUser = false
        prepare()
        job = viewModelScope.launch {
            // Music stays paused in between
            music.pausedDuring { do listenUnlessCancelled() while (retryRequested) }
        }
    }

    /** Listens again. If the sound that comes with a result is still playing, that ends first. */
    fun retry() {
        if (job?.isActive != true) return start()
        val state = mutableState.value
        if (state !is AssistState.Message && state !is AssistState.Saved) return
        prepare()
        retryRequested = true
    }

    private fun prepare() {
        stopRequested = false
        retryRequested = false
        _level.value = 0f
        mutableState.value = AssistState.Starting
    }

    /** The user tapped to say they're done. */
    fun finishSpeaking() {
        stopRequested = true
    }

    /** Like [finishSpeaking], but returns false and does nothing if it isn't listening. */
    fun finishListening(): Boolean {
        if (mutableState.value != AssistState.Listening) return false
        finishSpeaking()
        return true
    }

    /** Throws away what is being said. Returns false and does nothing if it isn't listening. */
    fun cancelListening(): Boolean {
        if (mutableState.value != AssistState.Listening) return false
        cancel()
        return true
    }

    /** The user is leaving. Like [cancelListening] if it's listening or about to, or else does nothing. */
    fun leave() {
        if (mutableState.value == AssistState.Starting || mutableState.value == AssistState.Listening) cancel()
    }

    private fun cancel() {
        cancelledByUser = true
        // Nothing is stored until listening ends
        job?.cancel()
    }

    private suspend fun listenUnlessCancelled() {
        retryRequested = false
        try {
            listenAndSave()
        } catch (e: CancellationException) {
            // The screen may close before the sound ends
            if (cancelledByUser) withContext(NonCancellable) { sounds.play(R.raw.assist_problem) }
            throw e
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
            mutableState.value = AssistState.Message("Finish setting up", missing, needsSettings = true)
            return
        }

        sounds.play(R.raw.assist_listening)
        mutableState.value = AssistState.Listening
        val spokenAt = ZonedDateTime.now()
        val wav = try {
            AssistGraph.recorderFactory(app).record(onLevel = { _level.value = it }, stopRequested = { stopRequested })
        } catch (e: IOException) {
            Log.w("AssistViewModel", "Recording failed", e)
            return fail(AssistState.Message("Can't use the microphone", "Another app may be using it.", canRetry = true))
        }
        if (wav == null) return fail(AssistState.Message("Didn't hear anything", canRetry = true))

        mutableState.value = AssistState.Thinking()
        val capture = keep { store.add(wav, spokenAt) }
        when (val outcome = handle(capture) { sounds.play(R.raw.assist_problem) }) {
            is Outcome.Saved -> {
                mutableState.value = outcome.toState(capture.id)
                sounds.play(if (outcome.unsaved == null && outcome.rejected.isEmpty()) R.raw.assist_success else R.raw.assist_problem)
            }
            Outcome.Later ->
                fail(AssistState.Message("Saved for later", "It will be added when the connection works again."))
            is Outcome.Blocked ->
                fail(AssistState.Message("Kept, but not added yet", outcome.reason, needsSettings = true))
            is Outcome.NotUnderstood ->
                fail(AssistState.Message("Not sure what to add", canRetry = true))
            Outcome.Declined -> mutableState.value = AssistState.Message(NOT_ADDED)
            Outcome.Nothing -> fail(AssistState.Message("Didn't catch that", canRetry = true))
        }
    }

    private suspend fun fail(message: AssistState.Message) {
        mutableState.value = message
        sounds.play(R.raw.assist_problem)
    }
}
