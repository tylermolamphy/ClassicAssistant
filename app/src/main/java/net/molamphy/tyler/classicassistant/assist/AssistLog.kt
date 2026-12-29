package net.molamphy.tyler.classicassistant.assist

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import net.molamphy.tyler.classicassistant.validation.InputValidation

/** Something that happened to one item. [detail] is where it was added, or why it couldn't be. */
@Serializable
data class LogLine(
    val item: SpokenItem,
    val result: Result,
    val detail: String = "",
    /** What was added or removed. Null if it was refused, or logged before version 1.9.4. */
    val ref: SavedRef? = null
) {
    /** [DECLINED] is an event that the user didn't want because it overlaps with others. */
    enum class Result { ADDED, REFUSED, REMOVED, DECLINED }
}

/** What was heard or shared, and what came of it. [id] is that of the [Capture]. */
@Serializable
data class LogEntry(
    val id: String,
    /** When it was spoken or shared. */
    val at: String,
    val isShared: Boolean,
    /** When this entry last changed, in milliseconds since 1970. */
    val changedAt: Long,
    /** Null if it hasn't been turned into text yet. */
    val text: String? = null,
    val lines: List<LogLine> = emptyList(),
    /** What is left to do or went wrong, or null if everything was handled. */
    val status: String? = null
) {
    val time: ZonedDateTime get() = ZonedDateTime.parse(at)

    /** Whether [line] says that something was added which can still be removed. */
    fun canUndo(line: LogLine): Boolean =
        line.result == LogLine.Result.ADDED && line.ref != null && line.ref !is SavedRef.Clock && !isRemoved(line.ref)

    fun isRemoved(ref: SavedRef): Boolean = lines.any { it.result == LogLine.Result.REMOVED && it.ref == ref }
}

/**
 * Keeps a [LogEntry] in [directory] for each recording and shared text, until [KEPT_FOR] after it
 * last changed. Problems with the log are only reported to Logcat, so they can't stop anything from
 * being added.
 */
class AssistLog(
    private val directory: File,
    private val now: () -> Instant = Instant::now,
    /** Called when there is a new entry, which has to be deleted at some point. */
    private val onNewEntry: () -> Unit = {}
) {
    /** Changes the entry for [capture], adding it if needed. */
    fun note(capture: Capture, change: (LogEntry) -> LogEntry = { it }) = edit(capture.id) { existing ->
        val entry = existing ?: LogEntry(capture.id, capture.spokenAt, capture.isShared, changedAt = 0)
        change(entry.copy(text = capture.transcript?.let { InputValidation.truncate(it, MAX_TEXT_LENGTH) } ?: entry.text))
    }

    /** Adds [line] to an entry, if there still is one. */
    fun add(id: String, line: LogLine) = edit(id) { it?.copy(lines = it.lines + line) }

    /** Notes that [item] was removed. Does nothing if that's already known, as it can be undone in two places. */
    fun removed(id: String, item: SpokenItem, ref: SavedRef) = edit(id) { entry ->
        entry?.takeUnless { it.isRemoved(ref) }?.let { it.copy(lines = it.lines + LogLine(item, LogLine.Result.REMOVED, ref = ref)) }
    }

    /** Notes that the user doesn't want what wasn't added yet. */
    fun discarded(id: String) = edit(id) { it?.copy(status = DISCARDED) }

    /** Newest first. */
    @Synchronized
    fun list(): List<LogEntry> {
        prune()
        return files().mapNotNull(::read).sortedByDescending { it.time.toInstant() }
    }

    /** Deletes entries that are too old. Returns whether any are left. */
    @Synchronized
    fun prune(): Boolean {
        val oldest = now().minus(KEPT_FOR).toEpochMilli()
        // Unreadable ones are deleted too
        files().filter { file -> (read(file)?.changedAt ?: Long.MIN_VALUE) <= oldest }.forEach { it.delete() }
        return files().isNotEmpty()
    }

    @Synchronized
    private fun edit(id: String, change: (LogEntry?) -> LogEntry?) {
        try {
            val file = File(directory, "$id.json")
            val existing = read(file)
            val changed = change(existing) ?: return
            if (changed == existing) return
            directory.mkdirs()
            val temporary = File(directory, "$id.tmp")
            temporary.writeText(FORMAT.encodeToString(LogEntry.serializer(), changed.copy(changedAt = now().toEpochMilli())))
            check(temporary.renameTo(file)) { "Couldn't store ${file.name}" }
            if (existing == null) onNewEntry()
        } catch (e: Exception) {
            Log.w("AssistLog", "Couldn't write to the log", e)
        }
    }

    private fun files(): List<File> = directory.listFiles { file -> file.extension == "json" }.orEmpty().toList()

    private fun read(file: File): LogEntry? =
        runCatching { FORMAT.decodeFromString(LogEntry.serializer(), file.readText()) }.getOrNull()

    companion object {
        val KEPT_FOR: Duration = Duration.ofHours(1)
        const val DISCARDED = "Discarded"
        private const val MAX_TEXT_LENGTH = 1_000
        private val FORMAT = Json { ignoreUnknownKeys = true }
    }
}

/** Deletes old log entries even if the app isn't opened, for as long as there are any. */
class LogCleaner(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result {
        if (!AssistGraph.log(applicationContext).prune()) {
            WorkManager.getInstance(applicationContext).cancelUniqueWork(WORK_NAME)
        }
        return Result.success()
    }

    companion object {
        const val WORK_NAME = "log"
        /** The shortest that Android allows. */
        private val INTERVAL: Duration = Duration.ofMinutes(15)

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                // Replaces the slower schedule of versions before 1.9.2
                WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<LogCleaner>(INTERVAL).setInitialDelay(AssistLog.KEPT_FOR).build()
            )
        }

        /** Starts over, even if the work failed, which [schedule] can't change. Stops by itself if the log is empty. */
        fun restart(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
                PeriodicWorkRequestBuilder<LogCleaner>(INTERVAL).build()
            )
        }
    }
}
