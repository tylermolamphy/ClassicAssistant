package com.tylermolamphy.classicassistant.assist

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
    /** Why it can't be done and won't be retried, or null. Only for timers and alarms. */
    val rejected: String? = null
)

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
    /** Whether [transcript] is text shared from another app rather than speech. There is no audio then. */
    val isShared: Boolean = false,
    /** What was asked for, or null if that isn't known yet. */
    val entries: List<Entry>? = null,
    val attempts: Int = 0,
    /** Why this needs the user before it can be retried, or null if it can be. */
    val blockedReason: String? = null,
    /** Written instead of [entries] by version 0.2.0. [CaptureStore] converts them when reading. */
    @SerialName("item") val legacyItem: SpokenItem? = null,
    @SerialName("taskSubmitted") val legacyTaskSubmitted: Boolean = false
) {
    val unsaved: List<Entry> get() = entries.orEmpty().filter { it.ref == null && it.rejected == null }

    val rejected: List<Rejected> get() = entries.orEmpty().mapNotNull { entry -> entry.rejected?.let { Rejected(entry.item, it) } }

    val spokenAtTime: ZonedDateTime get() = ZonedDateTime.parse(spokenAt)
}

/** Keeps pending [Capture]s in [directory] as `<id>.json`, plus `<id>.wav` for recordings. */
class CaptureStore(private val directory: File) {

    @Synchronized
    fun add(wav: ByteArray, spokenAt: ZonedDateTime): Capture {
        directory.mkdirs()
        val capture = Capture(id = UUID.randomUUID().toString(), spokenAt = spokenAt.toString())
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

    fun readAudio(id: String): ByteArray = wavFile(id).readBytes()

    /** Does nothing if the capture was removed in the meantime, e.g. discarded by the user. */
    @Synchronized
    fun update(capture: Capture) {
        if (jsonFile(capture.id).exists()) write(capture)
    }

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
        val FORMAT = Json { ignoreUnknownKeys = true }
    }
}
