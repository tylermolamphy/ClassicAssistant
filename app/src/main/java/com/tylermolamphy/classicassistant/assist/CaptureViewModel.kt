package com.tylermolamphy.classicassistant.assist

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tylermolamphy.classicassistant.network.ServiceException
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What [AssistPanel] shows while a [Capture] is handled, and undoing what was added from it.
 * [onScreen] is whether timers and alarms can be set.
 */
abstract class CaptureViewModel(
    application: Application,
    onScreen: Boolean,
    initial: AssistState
) : AndroidViewModel(application) {

    protected val store = AssistGraph.captureStore(application)
    private val log = AssistGraph.log(application)
    private val processor = AssistGraph.processor(application, onScreen)

    protected val mutableState = MutableStateFlow(initial)
    val state: StateFlow<AssistState> = mutableState.asStateFlow()

    fun undo(ref: SavedRef) {
        val shown = mutableState.value as? AssistState.Saved ?: return
        viewModelScope.launch { remove(shown.captureId, listOf(ref)) }
    }

    /** Removes everything that came from the capture, and stops the rest from being added. */
    fun undoAll() {
        val shown = mutableState.value as? AssistState.Saved ?: return
        viewModelScope.launch {
            // Also has what a background retry added since the card was shown
            val added = withContext(Dispatchers.IO) {
                // Unless a background retry already added the rest
                if (shown.unsaved != null && store.contains(shown.captureId)) log.discarded(shown.captureId)
                store.takeBack(shown.captureId)
            }
            updateSaved(shown.captureId) { current ->
                val known = current.items.map { it.saved.ref }
                current.copy(items = current.items + added.filter { it.ref !in known }.map { SavedRow(it) }, unsaved = null)
            }
            val current = mutableState.value as? AssistState.Saved ?: return@launch
            remove(shown.captureId, current.items.map { it.saved.ref })
        }
    }

    /** Adds an alarm that couldn't be set to the calendar, with a reminder. */
    fun addToCalendar(rejected: Rejected) {
        val shown = mutableState.value as? AssistState.Saved ?: return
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
            log.add(shown.captureId, LogLine(saved.item, LogLine.Result.ADDED, saved.destination))
            updateSaved(shown.captureId) { it.copy(items = it.items + SavedRow(saved)) }
        }
    }

    private suspend fun remove(captureId: String, refs: List<SavedRef>) {
        val removing = refs.filter { ref ->
            val shown = mutableState.value as? AssistState.Saved
            shown?.captureId == captureId && ref !is SavedRef.Clock &&
                shown.items.any { it.saved.ref == ref && it.status == SavedRow.Status.ADDED }
        }
        removing.forEach { ref -> updateRow(captureId, ref) { it.copy(status = SavedRow.Status.REMOVING, error = null) } }
        removing.forEach { ref ->
            val item = (mutableState.value as? AssistState.Saved)?.items?.find { it.saved.ref == ref }?.saved?.item
            val error = try {
                processor.undo(ref)
                item?.let { log.add(captureId, LogLine(it, LogLine.Result.REMOVED)) }
                null
            } catch (e: ServiceException) {
                e.message
            }
            updateRow(captureId, ref) {
                if (error == null) it.copy(status = SavedRow.Status.REMOVED)
                else it.copy(status = SavedRow.Status.ADDED, error = "Couldn't undo. $error")
            }
        }
        mutableState.update { current ->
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
        mutableState.update { if (it is AssistState.Saved && it.captureId == captureId) change(it) else it }

    /** Stores what [add] makes, even if the screen is left in the meantime. */
    protected suspend fun keep(add: () -> Capture): Capture = withContext(NonCancellable + Dispatchers.IO) {
        // If the app is killed while working on it, this picks it up
        add().also { CaptureWorker.enqueue(getApplication(), Duration.ofMinutes(2)) }
    }

    /** Handles [capture] while the user waits. Anything that takes too long is finished in the background. */
    protected suspend fun process(capture: Capture): Outcome {
        val savedSoFar = mutableListOf<SavedItem>()
        val outcome = withTimeoutOrNull(INTERACTIVE_TIMEOUT_MS) {
            processor.process(
                capture.id,
                onSent = { sent ->
                    mutableState.update { if (it is AssistState.Thinking) it.copy(sent = sent) else it }
                },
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
        val retry = outcome == Outcome.Later ||
            outcome is Outcome.Saved && outcome.unsaved != null && outcome.unsaved.reason == null
        if (retry) CaptureWorker.enqueue(getApplication(), RETRY_DELAY)
        return outcome
    }

    protected fun Outcome.Saved.toState(captureId: String) =
        AssistState.Saved(captureId, items.map { SavedRow(it) }, unsaved, rejected)

    /** The screen was left. Anything being worked on is finished in the background. */
    override fun onCleared() {
        if (mutableState.value is AssistState.Thinking) CaptureWorker.enqueue(getApplication())
    }

    private companion object {
        const val INTERACTIVE_TIMEOUT_MS = 25_000L
        val RETRY_DELAY: Duration = Duration.ofSeconds(10)
    }
}
