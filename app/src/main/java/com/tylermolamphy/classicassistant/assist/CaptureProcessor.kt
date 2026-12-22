package com.tylermolamphy.classicassistant.assist

import com.tylermolamphy.classicassistant.model.CalendarEvent
import com.tylermolamphy.classicassistant.network.OpenRouterClient
import com.tylermolamphy.classicassistant.network.ServiceException
import com.tylermolamphy.classicassistant.network.TickTickClient
import com.tylermolamphy.classicassistant.network.TickTickTask
import com.tylermolamphy.classicassistant.validation.InputValidation
import android.util.Log
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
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

    /** A timer or alarm. The Clock app doesn't say which one it made, so it can't be undone. */
    @Serializable
    @SerialName("clock")
    data class Clock(val isTimer: Boolean, val index: Int) : SavedRef
}

/** [destination] is the name of the calendar or list. */
data class SavedItem(val item: SpokenItem, val destination: String, val ref: SavedRef)

/** A timer or alarm that couldn't be set. It isn't kept, as it would be too late to retry it. */
data class Rejected(val item: SpokenItem, val reason: String)

/** Items from the same recording that aren't added yet. They will be retried if [reason] is null. */
data class Unsaved(val count: Int, val reason: String?)

sealed interface Outcome {
    /** At least one item was added or rejected just now. [unsaved] is set if others weren't. */
    data class Saved(
        val items: List<SavedItem>,
        val unsaved: Unsaved? = null,
        val rejected: List<Rejected> = emptyList()
    ) : Outcome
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
    val tickTickProjectName: String,
    val corrections: List<WordCorrection> = emptyList()
)

interface EventStore {
    /** Returns the event id and calendar name. Throws [ServiceException] if it can't be saved. */
    suspend fun save(event: CalendarEvent): Pair<Long, String>

    /** The highest event id so far, or 0 if there are no events. Later events get higher ids. */
    suspend fun newestId(): Long

    /** Like [save], but for an event that was already saved after [afterId] and isn't in [except]. */
    suspend fun find(event: CalendarEvent, afterId: Long, except: Set<Long>): Pair<Long, String>?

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
    private val tickTick: (token: String) -> TickTickClient,
    /** Null in the background, where timers and alarms can't be set and would be late anyway. */
    private val clock: ClockApp? = null,
    private val now: () -> ZonedDateTime = ZonedDateTime::now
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

    /**
     * Removes something that was just saved, even if the caller goes away in the meantime.
     * Throws [ServiceException] if it can't.
     */
    suspend fun undo(ref: SavedRef) {
        uninterrupted("It couldn't be removed.") {
            when (ref) {
                is SavedRef.Event -> events.delete(ref.eventId)
                is SavedRef.Task -> tickTick(requireToken(config())).deleteTask(ref.projectId, ref.taskId)
                is SavedRef.Clock -> throw blocked("Change it in the Clock app.")
            }
        }
    }

    /** Adds an alarm that the Clock app can't set to the calendar instead. Throws [ServiceException] if it can't. */
    suspend fun saveAlarmAsEvent(item: SpokenItem): SavedItem = uninterrupted("It couldn't be added to the calendar.") {
        val (id, calendar) = events.save(item.alarmAsCalendarEvent())
        SavedItem(item.copy(type = SpokenItem.Type.EVENT, title = item.title.ifBlank { "Alarm" }), calendar, SavedRef.Event(id))
    }

    /** Any unexpected error, such as one from the calendar, becomes a [ServiceException] saying [failed]. */
    private suspend fun <T> uninterrupted(failed: String, block: suspend () -> T): T = withContext(NonCancellable) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServiceException) {
            throw e
        } catch (e: Exception) {
            Log.e("CaptureProcessor", failed, e)
            throw ServiceException(failed, retryable = false, cause = e)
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
            ?: config.corrections.applyTo(
                client.transcribe(store.readAudio(capture.id), config.speechModel, onSent)
            ).also {
                capture = capture.copy(transcript = it)
                store.update(capture)
            }
        if (transcript.isBlank()) {
            store.remove(capture.id)
            return Outcome.Nothing
        }
        onTranscript(transcript)

        if (capture.entries == null) {
            val items = if (capture.isShared) {
                listOfNotNull(SharedTextExtractor.extract(client, config.textModel, transcript, capture.spokenAtTime))
            } else {
                IntentExtractor.extract(client, config.textModel, transcript, capture.spokenAtTime)
            }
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
        val saved = sortedMapOf<Int, SavedItem>()
        val rejected = sortedMapOf<Int, Rejected>()
        var failure: ServiceException? = null
        var tickTickDown = false
        // Timers are already running late, so don't let them wait for the network
        for (index in progress.entries.indices.sortedByDescending { progress.entries[it].item.isForClock }) {
            val entry = progress.entries[index]
            if (entry.ref != null || entry.rejected != null) continue
            val isTask = entry.item.type == SpokenItem.Type.TASK
            // Don't wait for it again for every task
            if (isTask && tickTickDown) continue

            currentCoroutineContext().ensureActive()
            try {
                // Not cancellable: stopping between saving and noting it would add it twice
                saved[index] = withContext(NonCancellable) {
                    val item = when (entry.item.type) {
                        SpokenItem.Type.TASK -> saveTask(index, progress, config)
                        SpokenItem.Type.EVENT -> saveEvent(index, progress, capture)
                        SpokenItem.Type.TIMER, SpokenItem.Type.ALARM -> sendToClock(index, entry.item)
                    }
                    progress.update(index) { it.copy(ref = item.ref) }
                    onSaved(item)
                    item
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = e.asServiceException()
                if (entry.item.isForClock) {
                    val reason = error.message.orEmpty()
                    progress.update(index) { it.copy(rejected = reason) }
                    rejected[index] = Rejected(entry.item, reason)
                    continue
                }
                if (isTask && error.retryable) tickTickDown = true
                // One worth retrying decides what happens to the recording
                if (failure == null || error.retryable) failure = error
            }
        }

        if (failure == null) {
            store.remove(capture.id)
            return if (saved.isEmpty() && rejected.isEmpty()) Outcome.Nothing
            else Outcome.Saved(saved.values.toList(), rejected = rejected.values.toList())
        }
        val outcome = recordFailure(capture.id, failure)
        if (saved.isEmpty() && rejected.isEmpty()) return outcome
        val reason = (outcome as? Outcome.Blocked)?.reason
        return Outcome.Saved(saved.values.toList(), Unsaved(progress.unsavedCount, reason), rejected.values.toList())
    }

    /** The entries of a capture, stored again after every change. */
    private inner class Progress(private var capture: Capture) {
        val entries: List<Entry> get() = capture.entries.orEmpty()
        val unsavedCount: Int get() = capture.unsaved.size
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
        return ServiceException("Something went wrong while adding this.", retryable = false, cause = this)
    }

    private suspend fun saveEvent(index: Int, progress: Progress, capture: Capture): SavedItem {
        val entry = progress.entries[index]
        val item = entry.item
        // With several items the transcript is mostly about other things
        val transcript = capture.transcript?.takeIf { capture.entries?.size == 1 }
        val description = InputValidation.truncate(
            listOfNotNull(item.notes, transcript).filter { it.isNotBlank() }.joinToString("\n\n"),
            InputValidation.MAX_DESCRIPTION_LENGTH
        )
        val event = item.toCalendarEvent(description)
        // An earlier attempt may have been killed between saving the event and noting it
        val existing = entry.eventsBefore?.let { before ->
            // The same thing may have been asked for twice in one recording
            val others = progress.entries.mapNotNull { (it.ref as? SavedRef.Event)?.eventId }.toSet()
            events.find(event, before, others)
        }
        val (id, calendar) = existing ?: run {
            val newest = events.newestId()
            progress.update(index) { it.copy(eventsBefore = newest) }
            events.save(event)
        }
        return SavedItem(item, calendar, SavedRef.Event(id))
    }

    /** Errors thrown here are final: see [Rejected]. */
    private suspend fun sendToClock(index: Int, item: SpokenItem): SavedItem {
        val isTimer = item.type == SpokenItem.Type.TIMER
        if (isTimer && item.seconds == null) throw blocked("Say how long it should run.")
        if (!isTimer && item.startTime == null) throw blocked("Say what time it should ring.")
        if (clock == null) throw blocked("There was no connection when you asked. Ask again if you still need it.")

        val done = if (isTimer) {
            val seconds = requireNotNull(item.seconds)
            if (seconds > MAX_TIMER_SECONDS) throw blocked("Timers can't be longer than 24 hours.")
            clock.startTimer(seconds, item.title)
            item
        } else {
            val time = LocalTime.parse(item.startTime)
            val dated = if (item.repeatDays.isEmpty()) item.copy(date = ringsOn(item, time).toString()) else item
            clock.setAlarm(time, item.repeatDays, item.title)
            dated
        }
        return SavedItem(done, "Clock", SavedRef.Clock(isTimer, index))
    }

    /** The day an alarm will ring. The Clock app can't be given a date, only the next time it's [time]. */
    private fun ringsOn(item: SpokenItem, time: LocalTime): LocalDate {
        val now = now().toLocalDateTime()
        val today = now.toLocalDate()
        val next = if (time.isAfter(now.toLocalTime())) today else today.plusDays(1)
        val asked = item.date?.let(LocalDate::parse) ?: return next
        if (asked.isAfter(next)) throw blocked(TOO_FAR_AHEAD)
        return next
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
        const val TOO_FAR_AHEAD = "The Clock app can only set alarms for the next 24 hours."
        private const val MAX_TIMER_SECONDS = 24 * 60 * 60
        private val LOCK = Mutex()
    }
}
