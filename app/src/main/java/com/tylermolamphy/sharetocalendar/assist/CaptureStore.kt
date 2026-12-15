package com.tylermolamphy.sharetocalendar.assist

import java.io.File
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A recording that hasn't been added yet, with the steps finished so far so that a retry
 * continues where the last attempt stopped.
 */
@Serializable
data class Capture(
    val id: String,
    /** When and in which zone it was spoken, so "tomorrow" stays right on a late retry. */
    val spokenAt: String,
    val transcript: String? = null,
    val item: SpokenItem? = null,
    /** Set just before the task is sent: it may exist even if no reply was received. */
    val taskSubmitted: Boolean = false,
    val attempts: Int = 0,
    /** Why this needs the user before it can be retried, or null if it can be. */
    val blockedReason: String? = null
) {
    val spokenAtTime: ZonedDateTime get() = ZonedDateTime.parse(spokenAt)
}

/** Keeps pending [Capture]s in [directory] as `<id>.json` plus `<id>.wav`. */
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
        FORMAT.decodeFromString(Capture.serializer(), file.readText())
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
