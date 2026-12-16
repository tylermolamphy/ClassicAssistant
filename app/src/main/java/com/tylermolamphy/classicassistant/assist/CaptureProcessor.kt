package com.tylermolamphy.classicassistant.assist

import com.tylermolamphy.classicassistant.model.CalendarEvent
import com.tylermolamphy.classicassistant.network.OpenRouterClient
import com.tylermolamphy.classicassistant.network.ServiceException
import com.tylermolamphy.classicassistant.network.TickTickClient
import com.tylermolamphy.classicassistant.network.TickTickTask
import com.tylermolamphy.classicassistant.validation.InputValidation
import android.util.Log
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Where something was saved, so it can be undone or opened. */
@Serializable
sealed interface SavedRef {
    @Serializable
    @SerialName("event")
    data class Event(val eventId: Long) : SavedRef

    @Serializable
    @SerialName("task")
    data class Task(val projectId: String, val taskId: String) : SavedRef
}

/** [destination] is the name of the calendar or list. */
data class SavedItem(val item: SpokenItem, val destination: String, val ref: SavedRef)

/** Items from the same recording that aren't added yet. They will be retried if [reason] is null. */
data class Unsaved(val count: Int, val reason: String?)

sealed interface Outcome {
    /** At least one item was added just now. [unsaved] is set if others weren't. */
    data class Saved(val items: List<SavedItem>, val unsaved: Unsaved? = null) : Outcome
    /** The recording had no words, or was already handled elsewhere. */
    data object Nothing : Outcome
    data class NotUnderstood(val transcript: String) : Outcome
    /** Kept, and worth trying again later. */
    data object Later : Outcome
    /** Kept, but the user has to fix something first. */
    data class Blocked(val reason: String) : Outcome
}

data class VoiceConfig(
    val openRouterKey: String?,
    val speechModel: String,
    val textModel: String,
    val tickTickToken: String?,
    /** Null means the inbox. */
    val tickTickProjectId: String?,
    val tickTickProjectName: String
)

interface EventStore {
    /** Returns the event id and calendar name. Throws [ServiceException] if it can't be saved. */
    suspend fun save(event: CalendarEvent): Pair<Long, String>
    suspend fun delete(eventId: Long): Boolean
}

/**
 * Takes a stored [Capture] through transcription, understanding and saving. Used both by the
 * assistant screen and by background retries; [LOCK] keeps them from handling one at once.
 */
class CaptureProcessor(
    private val store: CaptureStore,
    private val events: EventStore,
    private val config: suspend () -> VoiceConfig,
    private val openRouter: (key: String) -> OpenRouterClient,
    private val tickTick: (token: String) -> TickTickClient
) {
    /**
     * [onSent] gets the share of the recording sent so far, from 0 to 1, on a network thread.
     * [onSaved] reports each item as it is added, even if the caller is cancelled before the end.
     */
    suspend fun process(
        captureId: String,
        onSent: (Float) -> Unit = {},
        onTranscript: (String) -> Unit = {},
        onSaved: (SavedItem) -> Unit = {}
    ): Outcome = LOCK.withLock {
        val capture = store.get(captureId) ?: return Outcome.Nothing
        try {
            run(capture, onSent, onTranscript, onSaved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordFailure(captureId, e.asServiceException())
        }
    }

    /** Removes something that was just saved, even if the caller goes away in the meantime. */
    suspend fun undo(ref: SavedRef) {
        withContext(NonCancellable) {
            when (ref) {
                is SavedRef.Event -> events.delete(ref.eventId)
                is SavedRef.Task -> tickTick(requireToken(config())).deleteTask(ref.projectId, ref.taskId)
            }
        }
    }

    /** Forgets a recording, so that nothing more from it is added. */
    suspend fun discard(captureId: String) = LOCK.withLock { store.remove(captureId) }

    private suspend fun run(
        initial: Capture,
        onSent: (Float) -> Unit,
        onTranscript: (String) -> Unit,
        onSaved: (SavedItem) -> Unit
    ): Outcome {
        var capture = initial
        val config = config()
        val client by lazy {
            openRouter(config.openRouterKey ?: throw blocked("Add your OpenRouter key in Settings."))
        }

        val transcript = capture.transcript
            ?: client.transcribe(store.readAudio(capture.id), config.speechModel, onSent).also {
                capture = capture.copy(transcript = it)
                store.update(capture)
            }
        if (transcript.isBlank()) {
            store.remove(capture.id)
            return Outcome.Nothing
        }
        onTranscript(transcript)

        if (capture.entries == null) {
            val items = IntentExtractor.extract(client, config.textModel, transcript, capture.spokenAtTime)
            capture = capture.copy(entries = items.map { Entry(it) })
            store.update(capture)
        }
        if (capture.entries.isNullOrEmpty()) {
            store.remove(capture.id)
            return Outcome.NotUnderstood(transcript)
        }
        return saveEntries(capture, config, onSaved)
    }

    /** Adds every entry that isn't saved yet. One that fails doesn't hold back the others. */
    private suspend fun saveEntries(
        capture: Capture,
        config: VoiceConfig,
        onSaved: (SavedItem) -> Unit
    ): Outcome {
        val progress = Progress(capture)
        val saved = mutableListOf<SavedItem>()
        var failure: ServiceException? = null
        var tickTickDown = false
        for (index in progress.entries.indices) {
            val entry = progress.entries[index]
            if (entry.ref != null) continue
            val isTask = entry.item.type == SpokenItem.Type.TASK
            // Don't wait for it again for every task
            if (isTask && tickTickDown) continue

            currentCoroutineContext().ensureActive()
            try {
                // Not cancellable: stopping between saving and noting it would add it twice
                saved += withContext(NonCancellable) {
                    val item = if (isTask) saveTask(index, progress, config) else saveEvent(entry.item, capture)
                    progress.update(index) { it.copy(ref = item.ref) }
                    onSaved(item)
                    item
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = e.asServiceException()
                if (isTask && error.retryable) tickTickDown = true
                // One worth retrying decides what happens to the recording
                if (failure == null || error.retryable) failure = error
            }
        }

        if (failure == null) {
            store.remove(capture.id)
            return if (saved.isEmpty()) Outcome.Nothing else Outcome.Saved(saved)
        }
        val outcome = recordFailure(capture.id, failure)
        if (saved.isEmpty()) return outcome
        val reason = (outcome as? Outcome.Blocked)?.reason
        return Outcome.Saved(saved, Unsaved(progress.entries.count { it.ref == null }, reason))
    }

    /** The entries of a capture, stored again after every change. */
    private inner class Progress(private var capture: Capture) {
        val entries: List<Entry> get() = capture.entries.orEmpty()
        val spokenAt = capture.spokenAtTime

        fun update(index: Int, change: (Entry) -> Entry) {
            capture = capture.copy(entries = entries.mapIndexed { i, entry -> if (i == index) change(entry) else entry })
            store.update(capture)
        }
    }

    /** Notes the failed attempt and decides whether it's worth another. */
    private fun recordFailure(captureId: String, e: ServiceException): Outcome {
        val latest = store.get(captureId) ?: return Outcome.Nothing
        val attempts = latest.attempts + 1
        if (e.retryable && attempts < MAX_ATTEMPTS) {
            store.update(latest.copy(attempts = attempts))
            return Outcome.Later
        }
        val reason = e.message.orEmpty()
        store.update(latest.copy(attempts = attempts, blockedReason = reason))
        return Outcome.Blocked(reason)
    }

    private fun Exception.asServiceException(): ServiceException {
        if (this is ServiceException) return this
        Log.e("CaptureProcessor", "Failed to process recording", this)
        return ServiceException("Something went wrong with this recording.", retryable = false, cause = this)
    }

    private suspend fun saveEvent(item: SpokenItem, capture: Capture): SavedItem {
        // With several items the transcript is mostly about other things
        val transcript = capture.transcript?.takeIf { capture.entries?.size == 1 }
        val description = InputValidation.truncate(
            listOfNotNull(item.notes, transcript).filter { it.isNotBlank() }.joinToString("\n\n"),
            InputValidation.MAX_DESCRIPTION_LENGTH
        )
        val (id, calendar) = events.save(item.toCalendarEvent(description))
        return SavedItem(item, calendar, SavedRef.Event(id))
    }

    private suspend fun saveTask(index: Int, progress: Progress, config: VoiceConfig): SavedItem {
        val entry = progress.entries[index]
        val client = tickTick(requireToken(config))
        val task = entry.item.toTask(progress.spokenAt.zone, config.tickTickProjectId)
        val existing = if (entry.submitted) findSubmitted(client, task, progress) else null
        val saved = existing ?: run {
            progress.update(index) { it.copy(submitted = true) }
            client.createTask(task)
        }
        val id = saved.id
            ?: throw ServiceException("TickTick sent an unexpected reply.", retryable = true)
        return SavedItem(
            entry.item,
            config.tickTickProjectName,
            SavedRef.Task(saved.projectId ?: config.tickTickProjectId ?: "inbox", id)
        )
    }

    /** Finds the task if an earlier attempt created it but its reply never arrived. */
    private suspend fun findSubmitted(
        client: TickTickClient,
        task: TickTickTask,
        progress: Progress
    ): TickTickTask? {
        // Allow for the phone's clock being slightly ahead of the server's
        val earliest = progress.spokenAt.toInstant().minus(Duration.ofMinutes(2))
        // The same thing may have been asked for twice in one recording
        val others = progress.entries.mapNotNull { (it.ref as? SavedRef.Task)?.taskId }
        return client.getOpenTasks(task.projectId).firstOrNull {
            it.title == task.title && it.id !in others && it.createdAt?.isAfter(earliest) == true
        }
    }

    private fun requireToken(config: VoiceConfig): String =
        config.tickTickToken ?: throw blocked("Add your TickTick token in Settings to save tasks.")

    private fun blocked(reason: String) = ServiceException(reason, retryable = false)

    companion object {
        const val MAX_ATTEMPTS = 12
        private val LOCK = Mutex()
    }
}
