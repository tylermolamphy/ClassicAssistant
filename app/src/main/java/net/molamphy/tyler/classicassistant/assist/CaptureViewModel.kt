package net.molamphy.tyler.classicassistant.assist

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.molamphy.tyler.classicassistant.network.OpenRouterClient
import net.molamphy.tyler.classicassistant.network.ServiceException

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

    /** Completed with the answer to the [AssistState.Asking] on screen. */
    private var answer: CompletableDeferred<Boolean>? = null

    /**
     * Says whether to [add] the event on screen although it overlaps with others. Returns false and does
     * nothing if that isn't being asked.
     */
    fun answer(add: Boolean): Boolean {
        if (mutableState.value !is AssistState.Asking) return false
        answer?.complete(add)
        return true
    }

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
            log.add(shown.captureId, LogLine(saved.item, LogLine.Result.ADDED, saved.destination, saved.ref))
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
                if (item != null) processor.undo(captureId, item, ref) else processor.undo(ref)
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

    /**
     * Handles [capture] while the user waits, and asks about events that overlap with others, calling
     * [onAsk] each time. If the user leaves without answering, a notification asks again.
     */
    protected suspend fun handle(capture: Capture, onAsk: suspend () -> Unit = {}): Outcome {
        var outcome = process(capture)
        while (true) {
            val before = outcome as? Outcome.Saved ?: return outcome
            if (before.questions.isEmpty()) return outcome
            store.setAsking(capture.id, true)
            askingAbout = capture.id
            before.questions.forEachIndexed { position, question ->
                val reply = CompletableDeferred<Boolean>().also { answer = it }
                mutableState.value = AssistState.Asking(question, position + 1, before.questions.size)
                // Can be answered while the sound plays
                val sound = viewModelScope.launch { onAsk() }
                val add = reply.await()
                sound.cancel()
                processor.answer(capture.id, question.index, add)
            }
            mutableState.value = AssistState.Thinking(sent = 1f)
            stopAsking()
            outcome = combine(capture, before, process(capture))
        }
    }

    /** Everything that came of one capture, handled in two goes. */
    private suspend fun combine(capture: Capture, before: Outcome.Saved, next: Outcome): Outcome {
        if (next is Outcome.Saved) {
            // One that took too long also has what was rejected before
            return next.copy(items = before.items + next.items, rejected = (before.rejected + next.rejected).distinct())
        }
        if (before.items.isEmpty() && before.rejected.isEmpty()) return next
        val unsaved = if (next == Outcome.Later || next is Outcome.Blocked) {
            val left = withContext(Dispatchers.IO) { store.get(capture.id)?.unsaved?.size ?: 0 }
            Unsaved(left, (next as? Outcome.Blocked)?.reason)
        } else {
            null
        }
        return Outcome.Saved(before.items, unsaved, before.rejected)
    }

    private var askingAbout: String? = null

    private fun stopAsking() {
        askingAbout?.let { store.setAsking(it, false) }
        askingAbout = null
    }

    /** Handles [capture] while the user waits. Anything that takes too long is finished in the background. */
    private suspend fun process(capture: Capture): Outcome {
        val savedSoFar = mutableListOf<SavedItem>()
        val extraMs = withContext(Dispatchers.IO) { OpenRouterClient.extraTimeMs(store.audioSize(capture.id)) }
        val outcome = withTimeoutOrNull(INTERACTIVE_TIMEOUT_MS + extraMs) {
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
            val questions = latest?.questions.orEmpty()
            if (savedSoFar.isEmpty() && rejected.isEmpty() && questions.isEmpty()) return@run Outcome.Later
            // Took too long, but part of it was handled
            val left = latest?.unsaved?.size ?: 0
            Outcome.Saved(savedSoFar.toList(), if (left > 0) Unsaved(left, reason = null) else null, rejected, questions)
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
        stopAsking()
        if (mutableState.value.let { it is AssistState.Thinking || it is AssistState.Asking }) CaptureWorker.enqueue(getApplication())
    }

    protected companion object {
        const val NOT_ADDED = "Not added"
        private const val INTERACTIVE_TIMEOUT_MS = 25_000L
        private val RETRY_DELAY: Duration = Duration.ofSeconds(10)
    }
}
