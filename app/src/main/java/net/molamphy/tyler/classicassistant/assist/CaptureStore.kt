package net.molamphy.tyler.classicassistant.assist

import java.io.File
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One thing to add from a recording, and how far that got. */
@Serializable
data class Entry(
    val item: SpokenItem,
    /** Set just before a task is sent: it may exist even if no reply was received. */
    val submitted: Boolean = false,
    /**
     * Set just before an event is saved, to the newest event id at the time: if this was interrupted,
     * the event may exist with a higher id.
     */
    val eventsBefore: Long? = null,
    /** Set once it has been added. */
    val ref: SavedRef? = null,
    /** The name of the calendar or list it was added to. Set together with [ref]. */
    val destination: String = "",
    /** Why it can't be done and won't be retried, or null. Only for timers and alarms. */
    val rejected: String? = null,
    /**
     * Titles of the events this one overlaps with, if the user has to say whether to add it anyway.
     * Empty if there's nothing to ask, or it has been answered.
     */
    val overlaps: List<String> = emptyList(),
    /** Whether the user wants it even though it overlaps. */
    val addAnyway: Boolean = false,
    /** Whether the user doesn't want it because it overlaps. */
    val declined: Boolean = false
) {
    /** Whether nothing more will be done about it. */
    val isDone: Boolean get() = ref != null || rejected != null || declined
}

/**
 * A recording or shared text that hasn't been (completely) added yet, with the steps finished so far so that a retry
 * continues where the last attempt stopped.
 */
@Serializable
data class Capture(
    val id: String,
    /** When and in which zone it was spoken, so "tomorrow" stays right on a late retry. */
    val spokenAt: String,
    val transcript: String? = null,
    /** What a [WordCorrection] put into [transcript]. */
    val corrected: Set<String> = emptySet(),
    /** Whether [transcript] is text shared from another app rather than speech. There is no audio then. */
    val isShared: Boolean = false,
    /** Whether it was spoken to the watch, so that the phone may not be in use. */
    val isFromWatch: Boolean = false,
    /** What was asked for, or null if that isn't known yet. */
    val entries: List<Entry>? = null,
    val attempts: Int = 0,
    /** Why this needs the user before it can be retried, or null if it can be. */
    val blockedReason: String? = null,
    /** Written instead of [entries] by version 0.2.0. [CaptureStore] converts them when reading. */
    @SerialName("item") val legacyItem: SpokenItem? = null,
    @SerialName("taskSubmitted") val legacyTaskSubmitted: Boolean = false
) {
    /** What can be added without asking the user anything, but wasn't yet. */
    val unsaved: List<Entry> get() = entries.orEmpty().filter { !it.isDone && it.overlaps.isEmpty() }

    /** What the user has to answer before the rest can be added. */
    val questions: List<Question>
        get() = entries.orEmpty().mapIndexedNotNull { index, entry ->
            if (entry.isDone || entry.overlaps.isEmpty()) null else Question(index, entry.item, entry.overlaps)
        }

    val rejected: List<Rejected> get() = entries.orEmpty().mapNotNull { entry -> entry.rejected?.let { Rejected(entry.item, it) } }

    val spokenAtTime: ZonedDateTime get() = ZonedDateTime.parse(spokenAt)
}

/** Keeps pending [Capture]s in [directory] as `<id>.json`, plus `<id>.wav` for recordings. */
class CaptureStore(private val directory: File) {
    /**
     * What came of finished captures, so that it can still be taken back. Only a screen that is
     * open asks for this, so it needn't outlive the app, and the last few are enough.
     */
    private val finished = object : LinkedHashMap<String, List<Entry>>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, List<Entry>>) = size > MAX_FINISHED
    }
    private val takenBack = mutableSetOf<String>()
    /** Captures whose questions are on a screen now, so that a notification needn't ask as well. */
    private val asking = mutableSetOf<String>()

    @Synchronized
    fun isAsking(id: String): Boolean = id in asking

    @Synchronized
    fun setAsking(id: String, isAsking: Boolean) {
        if (isAsking) asking += id else asking -= id
    }

    @Synchronized
    fun add(wav: ByteArray, spokenAt: ZonedDateTime, fromWatch: Boolean = false): Capture {
        directory.mkdirs()
        val capture = Capture(
            id = UUID.randomUUID().toString(), spokenAt = spokenAt.toString(), isFromWatch = fromWatch
        )
        writeAtomically(wavFile(capture.id), wav)
        write(capture)
        return capture
    }

    @Synchronized
    fun addText(text: String, sharedAt: ZonedDateTime): Capture {
        directory.mkdirs()
        val capture = Capture(
            id = UUID.randomUUID().toString(), spokenAt = sharedAt.toString(), transcript = text, isShared = true
        )
        write(capture)
        return capture
    }

    @Synchronized
    fun get(id: String): Capture? = read(jsonFile(id))

    /** Oldest first. */
    @Synchronized
    fun list(): List<Capture> = directory.listFiles { file -> file.extension == "json" }.orEmpty()
        .mapNotNull(::read)
        .sortedBy { it.spokenAtTime.toInstant() }

    /** The size of the recording in bytes, or 0 if there is none. */
    fun audioSize(id: String): Long = wavFile(id).length()

    fun readAudio(id: String): ByteArray = wavFile(id).readBytes()

    /** Returns false, storing nothing, if the capture was removed in the meantime, e.g. discarded by the user. */
    @Synchronized
    fun update(capture: Capture): Boolean {
        if (!contains(capture.id)) return false
        write(capture)
        return true
    }

    @Synchronized
    fun contains(id: String): Boolean = jsonFile(id).exists()

    /** Removes a capture that is done. Returns false if it was already removed, e.g. discarded by the user. */
    @Synchronized
    fun finish(id: String): Boolean {
        val capture = get(id) ?: return false
        finished[id] = capture.entries.orEmpty()
        remove(id)
        return true
    }

    /** Removes a capture, finished or not, and returns what was added from it for the caller to undo. */
    @Synchronized
    fun takeBack(id: String): List<SavedItem> {
        val entries = get(id)?.entries ?: finished[id]
        remove(id)
        finished.remove(id)
        takenBack += id
        return entries.orEmpty().mapNotNull { entry -> entry.ref?.let { SavedItem(entry.item, entry.destination, it) } }
    }

    /** Whether [takeBack] was called, so that whatever was added is being undone. */
    @Synchronized
    fun wasTakenBack(id: String): Boolean = id in takenBack

    @Synchronized
    fun remove(id: String) {
        jsonFile(id).delete()
        wavFile(id).delete()
    }

    /** Lets every pending capture be tried again, e.g. after the user changed a key. */
    @Synchronized
    fun unblockAll() = list().forEach { update(it.copy(blockedReason = null, attempts = 0)) }

    private fun read(file: File): Capture? = runCatching {
        val capture = FORMAT.decodeFromString(Capture.serializer(), file.readText())
        if (capture.legacyItem == null) return@runCatching capture
        capture.copy(
            entries = listOf(Entry(capture.legacyItem, submitted = capture.legacyTaskSubmitted)),
            legacyItem = null,
            legacyTaskSubmitted = false
        )
    }.getOrNull()

    private fun write(capture: Capture) = writeAtomically(
        jsonFile(capture.id), FORMAT.encodeToString(Capture.serializer(), capture).encodeToByteArray()
    )

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temporary = File(directory, "${target.name}.tmp")
        temporary.writeBytes(bytes)
        check(temporary.renameTo(target)) { "Couldn't store ${target.name}" }
    }

    private fun jsonFile(id: String) = File(directory, "$id.json")
    private fun wavFile(id: String) = File(directory, "$id.wav")

    private companion object {
        const val MAX_FINISHED = 20
        val FORMAT = Json { ignoreUnknownKeys = true }
    }
}
