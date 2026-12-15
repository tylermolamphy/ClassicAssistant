package com.tylermolamphy.sharetocalendar.assist

import com.tylermolamphy.sharetocalendar.model.CalendarEvent
import com.tylermolamphy.sharetocalendar.network.OpenRouterClient
import com.tylermolamphy.sharetocalendar.network.ServiceException
import com.tylermolamphy.sharetocalendar.network.TickTickClient
import com.tylermolamphy.sharetocalendar.network.TickTickTask
import com.tylermolamphy.sharetocalendar.validation.InputValidation
import android.util.Log
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where something was saved, so it can be undone or opened. */
sealed interface SavedRef {
    data class Event(val eventId: Long) : SavedRef
    data class Task(val projectId: String, val taskId: String) : SavedRef
}

sealed interface Outcome {
    /** [destination] is the name of the calendar or list. */
    data class Saved(val item: SpokenItem, val destination: String, val ref: SavedRef) : Outcome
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
    suspend fun process(captureId: String, onTranscript: (String) -> Unit = {}): Outcome = LOCK.withLock {
        val capture = store.get(captureId) ?: return Outcome.Nothing
        try {
            run(capture, onTranscript)
        } catch (e: ServiceException) {
            val latest = store.get(captureId) ?: capture
            val attempts = latest.attempts + 1
            if (e.retryable && attempts < MAX_ATTEMPTS) {
                store.update(latest.copy(attempts = attempts))
                Outcome.Later
            } else {
                val reason = e.message.orEmpty()
                store.update(latest.copy(attempts = attempts, blockedReason = reason))
                Outcome.Blocked(reason)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("CaptureProcessor", "Failed to process recording", e)
            val reason = "Something went wrong with this recording."
            store.update((store.get(captureId) ?: capture).copy(blockedReason = reason))
            Outcome.Blocked(reason)
        }
    }

    /** Removes what was just saved. Returns false if it was already gone. */
    suspend fun undo(ref: SavedRef): Boolean = when (ref) {
        is SavedRef.Event -> events.delete(ref.eventId)
        is SavedRef.Task -> {
            tickTick(requireToken(config())).deleteTask(ref.projectId, ref.taskId)
            true
        }
    }

    private suspend fun run(initial: Capture, onTranscript: (String) -> Unit): Outcome {
        var capture = initial
        val config = config()
        val client by lazy {
            openRouter(config.openRouterKey ?: throw blocked("Add your OpenRouter key in Settings."))
        }

        val transcript = capture.transcript
            ?: client.transcribe(store.readAudio(capture.id), config.speechModel).also {
                capture = capture.copy(transcript = it)
                store.update(capture)
            }
        if (transcript.isBlank()) {
            store.remove(capture.id)
            return Outcome.Nothing
        }
        onTranscript(transcript)

        val item = capture.item
            ?: IntentExtractor.extract(client, config.textModel, transcript, capture.spokenAtTime)?.also {
                capture = capture.copy(item = it)
                store.update(capture)
            }
        if (item == null) {
            store.remove(capture.id)
            return Outcome.NotUnderstood(transcript)
        }

        // Not cancellable: stopping between saving and removing the capture would add it twice
        return withContext(NonCancellable) {
            val saved = when (item.type) {
                SpokenItem.Type.EVENT -> saveEvent(item, transcript)
                SpokenItem.Type.TASK -> saveTask(item, capture, config)
            }
            store.remove(capture.id)
            saved
        }
    }

    private suspend fun saveEvent(item: SpokenItem, transcript: String): Outcome.Saved {
        val description = InputValidation.truncate(
            listOf(item.notes, transcript).filter { it.isNotBlank() }.joinToString("\n\n"),
            InputValidation.MAX_DESCRIPTION_LENGTH
        )
        val (id, calendar) = events.save(item.toCalendarEvent(description))
        return Outcome.Saved(item, calendar, SavedRef.Event(id))
    }

    private suspend fun saveTask(item: SpokenItem, capture: Capture, config: VoiceConfig): Outcome.Saved {
        val client = tickTick(requireToken(config))
        val task = item.toTask(capture.spokenAtTime.zone, config.tickTickProjectId)
        val existing = if (capture.taskSubmitted) findSubmitted(client, task, capture) else null
        val saved = existing ?: run {
            store.update(capture.copy(taskSubmitted = true))
            client.createTask(task)
        }
        val id = saved.id
            ?: throw ServiceException("TickTick sent an unexpected reply.", retryable = true)
        return Outcome.Saved(
            item,
            config.tickTickProjectName,
            SavedRef.Task(saved.projectId ?: config.tickTickProjectId ?: "inbox", id)
        )
    }

    /** Finds the task if an earlier attempt created it but its reply never arrived. */
    private suspend fun findSubmitted(
        client: TickTickClient,
        task: TickTickTask,
        capture: Capture
    ): TickTickTask? {
        // Allow for the phone's clock being slightly ahead of the server's
        val earliest = capture.spokenAtTime.toInstant().minus(Duration.ofMinutes(2))
        return client.getOpenTasks(task.projectId).firstOrNull {
            it.title == task.title && it.createdAt?.isAfter(earliest) == true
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
