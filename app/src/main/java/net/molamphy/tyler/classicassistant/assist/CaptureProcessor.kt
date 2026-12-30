package net.molamphy.tyler.classicassistant.assist

import android.util.Log
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import net.molamphy.tyler.classicassistant.model.CalendarEvent
import net.molamphy.tyler.classicassistant.network.OpenRouterClient
import net.molamphy.tyler.classicassistant.network.ServiceException
import net.molamphy.tyler.classicassistant.network.TickTickClient
import net.molamphy.tyler.classicassistant.network.TickTickTask
import net.molamphy.tyler.classicassistant.validation.InputValidation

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

/**
 * An event that isn't added until the user says so, as it [overlaps] with events that have these
 * titles. [index] is its place in [Capture.entries].
 */
data class Question(val index: Int, val item: SpokenItem, val overlaps: List<String>) {
    /** Such as "Overlaps with Lunch and 2 more". Without [withTitles] it says nothing about the other events. */
    fun describeOverlaps(withTitles: Boolean): String {
        val named = overlaps.filter { withTitles && it.isNotBlank() }
        val others = overlaps.size - 1
        return "Overlaps with " + when {
            named.isEmpty() -> if (overlaps.size == 1) "another event" else "${overlaps.size} other events"
            others == 0 -> named.first()
            named.size == 2 && others == 1 -> "${named[0]} and ${named[1]}"
            else -> "${named.first()} and $others more"
        }
    }
}

sealed interface Outcome {
    /**
     * At least one item was added or rejected just now, or needs an answer first. [unsaved] is set if
     * others weren't added.
     */
    data class Saved(
        val items: List<SavedItem>,
        val unsaved: Unsaved? = null,
        val rejected: List<Rejected> = emptyList(),
        val questions: List<Question> = emptyList()
    ) : Outcome
    /** Everything there was to add overlaps with other events, and the user didn't want it then. */
    data object Declined : Outcome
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

    /** Titles of the events that take place during [event], other than [except]. They may be blank. */
    suspend fun overlapping(event: CalendarEvent, except: Set<Long>): List<String>
}

/**
 * Takes a stored [Capture] through transcription, understanding and saving. Used both by the
 * assistant screen and by background retries; [LOCK] keeps them from handling one at once.
 */
class CaptureProcessor(
    private val store: CaptureStore,
    private val log: AssistLog,
    private val events: EventStore,
    private val config: suspend () -> VoiceConfig,
    private val openRouter: (key: String) -> OpenRouterClient,
    private val tickTick: (token: String) -> TickTickClient,
    /** Null in the background, where timers and alarms can't be set and would be late anyway. */
    private val clock: ClockApp? = null,
    /** Sets what was asked for on the watch, for which this app isn't on screen. Null if Android doesn't allow that. */
    private val watchClock: ClockApp? = null,
    private val now: () -> ZonedDateTime = ZonedDateTime::now
) {
    /**
     * [onSent] gets the share of the recording sent so far, from 0 to 1, on a network thread.
     * [onSaved] reports each item as it is added, even if the caller is cancelled before the end.
     */
    suspend fun process(
        captureId: String,
        onSent: (Float) -> Unit = {},
        onSaved: (SavedItem) -> Unit = {}
    ): Outcome = LOCK.withLock {
        val capture = store.get(captureId) ?: return Outcome.Nothing
        log.note(capture)
        val outcome = try {
            run(capture, onSent, onSaved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordFailure(captureId, e.asServiceException())
        }
        log.note(capture) { it.copy(status = statusAfter(outcome, it)) }
        outcome
    }

    /**
     * Stores whether to [add] the event that a [Question] was about anyway. [process] then does it.
     * Does nothing if it was already answered, or the capture is gone.
     */
    suspend fun answer(captureId: String, index: Int, add: Boolean) = withContext(NonCancellable + Dispatchers.IO) {
        LOCK.withLock {
            val capture = store.get(captureId) ?: return@withLock
            val question = capture.questions.find { it.index == index } ?: return@withLock
            store.update(
                capture.copy(
                    entries = capture.entries.orEmpty().mapIndexed { i, entry ->
                        if (i == index) entry.copy(overlaps = emptyList(), addAnyway = add, declined = !add) else entry
                    }
                )
            )
            if (!add) log.add(captureId, LogLine(question.item, LogLine.Result.DECLINED))
        }
    }

    /** What [LogEntry.status] should say. Items that were added or refused are already in the log. */
    private fun statusAfter(outcome: Outcome, entry: LogEntry): String? = when {
        // The user knows, and whatever was still going on then doesn't matter any more
        entry.status == AssistLog.DISCARDED -> entry.status
        outcome is Outcome.Saved -> listOfNotNull(
            outcome.questions.size.takeIf { it > 0 }?.let { count ->
                if (count == 1) "1 event overlaps with others. $ASKED" else "$count events overlap with others. $ASKED"
            },
            outcome.unsaved?.let { unsaved ->
                val what = if (unsaved.count == 1) "1 more item" else "${unsaved.count} more items"
                "$what not added yet. ${unsaved.reason ?: RETRIED}"
            }
        ).joinToString(" ").ifEmpty { null }
        outcome == Outcome.Declined -> null
        outcome is Outcome.NotUnderstood -> if (entry.isShared) "No event found" else "Nothing to add was found"
        outcome is Outcome.Blocked -> "Not added yet. ${outcome.reason}"
        outcome == Outcome.Later -> "Not added yet. $RETRIED"
        entry.text.isNullOrBlank() -> "No words were heard"
        // Everything had been added before, but the app was killed before it could note that
        else -> null
    }

    /** Like the other [undo], and notes in the log that [item] from the capture was removed. */
    suspend fun undo(captureId: String, item: SpokenItem, ref: SavedRef) = withContext(NonCancellable) {
        undo(ref)
        withContext(Dispatchers.IO) { log.removed(captureId, item, ref) }
    }

    /**
     * Removes something that was saved, even if the caller goes away in the meantime.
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

    private suspend fun run(
        initial: Capture,
        onSent: (Float) -> Unit,
        onSaved: (SavedItem) -> Unit
    ): Outcome {
        var capture = initial
        val config = config()
        val client by lazy {
            openRouter(config.openRouterKey ?: throw blocked("Add your OpenRouter key in Settings."))
        }

        val transcript = capture.transcript ?: run {
            val heard = client.transcribe(store.readAudio(capture.id), config.speechModel, onSent)
            val corrected = mutableSetOf<String>()
            val text = config.corrections.applyTo(heard) { corrected += it }
            capture = capture.copy(transcript = text, corrected = corrected)
            if (!store.update(capture)) return Outcome.Nothing
            text
        }
        if (transcript.isBlank()) {
            store.remove(capture.id)
            return Outcome.Nothing
        }
        log.note(capture)

        if (capture.entries == null) {
            val items = if (capture.isShared) {
                SharedTextExtractor.extract(client, config.textModel, transcript, capture.spokenAtTime)
            } else {
                IntentExtractor.extract(client, config.textModel, transcript, capture.spokenAtTime)
            }
            capture = capture.copy(entries = items.map { Entry(it.copy(corrected = capture.corrected)) })
            if (!store.update(capture)) return Outcome.Nothing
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
        /** Added just as the capture was discarded, and couldn't be removed again. */
        val stuck = mutableListOf<SavedItem>()
        var failure: ServiceException? = null
        var tickTickDown = false
        // Timers are already running late, so don't let them wait for the network
        for (index in progress.entries.indices.sortedByDescending { progress.entries[it].item.isForClock }) {
            val entry = progress.entries[index]
            if (entry.isDone) continue
            val isTask = entry.item.type == SpokenItem.Type.TASK
            // Don't wait for it again for every task
            if (isTask && tickTickDown) continue

            currentCoroutineContext().ensureActive()
            if (!store.contains(capture.id)) break
            try {
                // Not cancellable: stopping between saving and noting it would add it twice
                withContext(NonCancellable) {
                    val item = when (entry.item.type) {
                        SpokenItem.Type.TASK -> saveTask(index, progress, capture, config)
                        SpokenItem.Type.EVENT -> saveEvent(index, progress, capture) ?: return@withContext
                        SpokenItem.Type.TIMER, SpokenItem.Type.ALARM -> sendToClock(index, entry.item, capture)
                    }
                    val noted = progress.update(index) { it.copy(ref = item.ref, destination = item.destination) }
                    // Discarded while it was being added, so nobody else knows about it
                    if (!noted && removed(item)) return@withContext
                    if (!noted) stuck += item
                    saved[index] = item
                    log.add(capture.id, LogLine(item.item, LogLine.Result.ADDED, item.destination, item.ref))
                    onSaved(item)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Discarded) {
                break
            } catch (e: Exception) {
                val error = e.asServiceException()
                if (entry.item.isForClock) {
                    val reason = error.message.orEmpty()
                    progress.update(index) { it.copy(rejected = reason) }
                    rejected[index] = Rejected(entry.item, reason)
                    log.add(capture.id, LogLine(entry.item, LogLine.Result.REFUSED, reason))
                    continue
                }
                if (isTask && error.retryable) tickTickDown = true
                // One worth retrying decides what happens to the recording
                if (failure == null || error.retryable) failure = error
            }
        }

        val questions = progress.questions
        val isFinished = failure == null && questions.isEmpty()
        val wanted = if (isFinished) store.finish(capture.id) else store.contains(capture.id)
        if (!wanted) {
            // What was added before it was discarded stays, unless it is being undone
            val undone = store.wasTakenBack(capture.id)
            val left = if (undone) stuck else saved.values.toList()
            val refused = if (undone) emptyList() else rejected.values.toList()
            return if (left.isEmpty() && refused.isEmpty()) Outcome.Nothing else Outcome.Saved(left, rejected = refused)
        }
        val outcome = failure?.let { recordFailure(capture.id, it) }
        if (saved.isEmpty() && rejected.isEmpty() && questions.isEmpty()) {
            return outcome ?: if (progress.entries.any { it.declined }) Outcome.Declined else Outcome.Nothing
        }
        val unsaved = outcome?.let { Unsaved(progress.unsavedCount, (it as? Outcome.Blocked)?.reason) }
        return Outcome.Saved(saved.values.toList(), unsaved, rejected.values.toList(), questions)
    }

    private suspend fun removed(item: SavedItem): Boolean = try {
        undo(item.ref)
        true
    } catch (e: ServiceException) {
        Log.w("CaptureProcessor", "Couldn't remove a discarded item", e)
        false
    }

    /** Thrown instead of adding something from a capture that was discarded. */
    private class Discarded : Exception()

    /** The entries of a capture, stored again after every change. */
    private inner class Progress(private var capture: Capture) {
        val entries: List<Entry> get() = capture.entries.orEmpty()
        val unsavedCount: Int get() = capture.unsaved.size
        val questions: List<Question> get() = capture.questions
        val spokenAt = capture.spokenAtTime

        /** The events added so far. */
        val eventIds: Set<Long> get() = entries.mapNotNull { (it.ref as? SavedRef.Event)?.eventId }.toSet()

        /** Returns false if the capture was discarded. */
        fun update(index: Int, change: (Entry) -> Entry): Boolean {
            capture = capture.copy(entries = entries.mapIndexed { i, entry -> if (i == index) change(entry) else entry })
            return store.update(capture)
        }

        /** Notes that an entry is about to be added, unless the capture was discarded. */
        fun begin(index: Int, change: (Entry) -> Entry) {
            if (!update(index, change)) throw Discarded()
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

    /** Returns null, noting what is in the way, if the user has to be asked first. */
    private suspend fun saveEvent(index: Int, progress: Progress, capture: Capture): SavedItem? {
        val entry = progress.entries[index]
        val item = entry.item
        // With several items a transcript is mostly about other things. Shared text is kept anyway, as
        // it may have details that aren't in any other field.
        val transcript = capture.transcript?.takeIf { capture.isShared || capture.entries?.size == 1 }
        val description = InputValidation.truncate(
            listOfNotNull(item.notes, transcript).filter { it.isNotBlank() }.joinToString("\n\n"),
            InputValidation.MAX_DESCRIPTION_LENGTH
        )
        val event = item.toCalendarEvent(description)
        // An earlier attempt may have been killed between saving the event and noting it
        val existing = entry.eventsBefore?.let { before ->
            // The same thing may have been asked for twice in one recording
            events.find(event, before, progress.eventIds)
        }
        val (id, calendar) = existing ?: run {
            if (!entry.addAnyway) {
                // Checked again every time, as the calendar may have changed since. What was asked for
                // in one go is meant to overlap.
                val overlaps = events.overlapping(event, except = progress.eventIds)
                if (overlaps != entry.overlaps) progress.begin(index) { it.copy(overlaps = overlaps) }
                if (overlaps.isNotEmpty()) return null
            }
            val newest = events.newestId()
            progress.begin(index) { it.copy(eventsBefore = newest) }
            events.save(event)
        }
        return SavedItem(item, calendar, SavedRef.Event(id))
    }

    /** Errors thrown here are final: see [Rejected]. */
    private suspend fun sendToClock(index: Int, item: SpokenItem, capture: Capture): SavedItem {
        val isTimer = item.type == SpokenItem.Type.TIMER
        if (isTimer && item.seconds == null) throw blocked("Say how long it should run.")
        if (!isTimer && item.startTime == null) throw blocked("Say what time it should ring.")
        val clock = clockFor(capture)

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

    private fun clockFor(capture: Capture): ClockApp {
        if (clock != null) return clock
        // It was spoken from then on
        val finishedAt = capture.spokenAtTime.plusSeconds(store.audioSize(capture.id) / WAV_BYTES_PER_SECOND)
        val isRecent = Duration.between(finishedAt, now()) < RECENT
        if (!capture.isFromWatch || !isRecent) {
            throw blocked("There was no connection when you asked. Ask again if you still need it.")
        }
        return watchClock
            ?: throw blocked("To set timers and alarms from your watch, allow “Display over other apps” in Settings.")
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

    private suspend fun saveTask(index: Int, progress: Progress, capture: Capture, config: VoiceConfig): SavedItem {
        val entry = progress.entries[index]
        val client = tickTick(requireToken(config))
        val task = entry.item.toTask(progress.spokenAt.zone, config.tickTickProjectId, capture.transcript)
        val existing = if (entry.submitted) findSubmitted(client, task, progress) else null
        val saved = existing ?: run {
            progress.begin(index) { it.copy(submitted = true) }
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
        /**
         * Takes about 24 hours of failing while online: [CaptureWorker] waits twice as long each time, from
         * 30 seconds up to Android's limit of 5 hours. Waiting for a connection doesn't count.
         */
        const val MAX_ATTEMPTS = 15
        const val TOO_FAR_AHEAD = "The Clock app can only set alarms for the next 24 hours."
        /** How long after speaking to the watch a timer can still be set. */
        private val RECENT = Duration.ofMinutes(2)
        private const val WAV_BYTES_PER_SECOND = 32_000
        private const val ASKED = "Waiting for your answer."
        private const val RETRIED = "It will be retried automatically."
        private const val MAX_TIMER_SECONDS = 24 * 60 * 60
        private val LOCK = Mutex()
    }
}
