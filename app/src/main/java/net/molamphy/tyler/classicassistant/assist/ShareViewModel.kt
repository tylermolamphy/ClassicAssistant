package net.molamphy.tyler.classicassistant.assist

import android.app.Application
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Adds the events described by shared text to the calendar. */
class ShareViewModel(application: Application, private val savedState: SavedStateHandle) :
    CaptureViewModel(application, onScreen = false, initial = AssistState.Thinking(sent = 1f)) {

    private var job: Job? = null

    /** The app was killed after storing the text, which is then handled in the background. */
    val isHandledElsewhere: Boolean get() = job == null && savedState.get<Boolean>(STORED) == true

    /** Only the first call does anything, so that recreating the screen can't add anything again. */
    fun start(text: String) {
        if (job != null || isHandledElsewhere) return
        job = viewModelScope.launch { mutableState.value = add(text) }
    }

    private suspend fun add(text: String): AssistState {
        if (text.isBlank()) return AssistState.Message("Nothing to add", "The shared text is empty.")
        val capture = try {
            keep { store.addText(text, ZonedDateTime.now()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("ShareViewModel", "Couldn't store the shared text", e)
            return AssistState.Message("Couldn't add it", "The phone's storage may be full.")
        }
        savedState[STORED] = true
        return when (val outcome = handle(capture)) {
            is Outcome.Saved -> outcome.toState(capture.id)
            Outcome.Later -> AssistState.Message("Saved for later", "It will be added in the background.")
            is Outcome.Blocked -> AssistState.Message("Kept, but not added yet", outcome.reason, needsSettings = true)
            Outcome.Declined -> AssistState.Message(NOT_ADDED)
            is Outcome.NotUnderstood, Outcome.Nothing ->
                AssistState.Message("No event found", "Nothing was added to your calendar.")
        }
    }

    private companion object {
        const val STORED = "stored"
    }
}
