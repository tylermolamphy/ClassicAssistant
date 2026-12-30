package net.molamphy.tyler.classicassistant.pebble

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import net.molamphy.tyler.classicassistant.assist.Capture
import net.molamphy.tyler.classicassistant.assist.CaptureStore
import net.molamphy.tyler.classicassistant.assist.SilenceDetector
import net.molamphy.tyler.classicassistant.assist.wavOf

/**
 * Puts recordings from the watch together. They arrive as numbered chunks, which are kept in [directory] until the
 * watch says how many there were, so that nothing is lost if Android stops the app in between. The recording then
 * goes to [store]. Messages can arrive twice, as the watch sends them again if it missed the answer.
 */
class WatchRecordings(
    private val directory: File,
    private val store: CaptureStore,
    private val now: () -> ZonedDateTime = ZonedDateTime::now
) {
    enum class Heard { SPEECH, FINISHED, NOTHING }

    /** Listens along while a recording comes in. */
    private class Listener(val session: Long) {
        private val detector = SilenceDetector(FRAME_MS)
        private val frame = ShortArray(WatchAudio.SAMPLE_RATE * FRAME_MS / 1000)
        private var filled = 0
        var heard = Heard.SPEECH
            private set

        fun listen(samples: ShortArray) {
            for (sample in samples) {
                frame[filled++] = sample
                if (filled < frame.size) continue
                filled = 0
                if (heard != Heard.SPEECH) return
                heard = when (detector.process(frame)) {
                    SilenceDetector.State.LISTENING -> Heard.SPEECH
                    SilenceDetector.State.FINISHED -> Heard.FINISHED
                    SilenceDetector.State.NO_SPEECH -> Heard.NOTHING
                }
            }
        }
    }

    /** The recording that is coming in, or null if the app was restarted since the last chunk. */
    private class Incoming(val listener: Listener, var chunks: Long)

    private var incoming: Incoming? = null

    /**
     * Stores a chunk. Returns what was heard up to now, or null if it can't be stored, e.g. because an earlier
     * one is missing.
     */
    @Synchronized
    fun add(session: Long, sequence: Long, audio: ByteArray): Heard? {
        if (!WatchAudio.isValid(audio) || audio.size > MAX_CHUNK_SIZE) return null
        if (sequence == 0L && !partFile(session).exists() && !doneFile(session).exists()) begin(session)
        val current = incoming?.takeIf { it.listener.session == session } ?: resume(session) ?: return null
        // Sent again, but stored already
        if (sequence < current.chunks) return current.listener.heard
        if (sequence > current.chunks || sequence >= MAX_CHUNKS) return null
        FileOutputStream(partFile(session), true).use { out ->
            // Written in one go, so that it's unlikely to be cut off
            out.write(ByteBuffer.allocate(Int.SIZE_BYTES + audio.size).putInt(audio.size).put(audio).array())
            out.fd.sync()
        }
        current.chunks++
        current.listener.listen(WatchAudio.decode(audio))
        return current.listener.heard
    }

    private fun resume(session: Long): Incoming? {
        val recording = read(session) ?: return null
        val listener = Listener(session)
        recording.chunks.forEach { listener.listen(WatchAudio.decode(it)) }
        return Incoming(listener, recording.chunks.size.toLong()).also { incoming = it }
    }

    sealed interface Result {
        data class Stored(val capture: Capture) : Result
        /** It was stored before, and the watch missed the answer. */
        data object Known : Result
        data object Incomplete : Result
    }

    /** Stores the recording of which there are [total] chunks. */
    @Synchronized
    fun finish(session: Long, total: Long): Result {
        if (doneFile(session).exists()) return Result.Known
        val recording = read(session) ?: return Result.Incomplete
        if (total == 0L || recording.chunks.size.toLong() != total) return Result.Incomplete
        val capture = store.add(wavOf(pcmOf(recording.chunks), WatchAudio.SAMPLE_RATE), recording.startedAt, fromWatch = true)
        doneFile(session).createNewFile()
        partFile(session).delete()
        incoming = null
        return Result.Stored(capture)
    }

    /** Throws away a recording that isn't finished. */
    @Synchronized
    fun discard(session: Long) {
        partFile(session).delete()
        if (incoming?.listener?.session == session) incoming = null
    }

    /** Earlier recordings that are still here can't be finished any more. The watch app was closed halfway. */
    private fun begin(session: Long) {
        directory.mkdirs()
        directory.listFiles().orEmpty().forEach { it.delete() }
        val startedAt = now()
        val zone = startedAt.zone.id.encodeToByteArray()
        partFile(session).writeBytes(
            ByteBuffer.allocate(Long.SIZE_BYTES + 1 + zone.size)
                .putLong(startedAt.toInstant().toEpochMilli()).put(zone.size.toByte()).put(zone).array()
        )
    }

    private class Recording(val startedAt: ZonedDateTime, val chunks: List<ByteArray>)

    private fun read(session: Long): Recording? {
        val file = partFile(session)
        if (!file.exists()) return null
        return try {
            val bytes = ByteBuffer.wrap(file.readBytes())
            val time = Instant.ofEpochMilli(bytes.getLong())
            val zone = ByteArray(bytes.get().toInt()).also(bytes::get).decodeToString()
            val chunks = mutableListOf<ByteArray>()
            while (bytes.hasRemaining()) chunks += ByteArray(bytes.getInt()).also(bytes::get)
            Recording(time.atZone(ZoneId.of(zone)), chunks)
        } catch (e: BufferUnderflowException) {
            // Cut off, which takes something like an empty battery. The watch shows that it failed.
            Log.w("WatchRecordings", "A recording is damaged", e)
            null
        }
    }

    private fun pcmOf(chunks: List<ByteArray>): ByteArray {
        val pcm = ByteArrayOutputStream()
        for (chunk in chunks) {
            for (sample in WatchAudio.decode(chunk)) {
                pcm.write(sample.toInt())
                pcm.write(sample.toInt() shr 8)
            }
        }
        return pcm.toByteArray()
    }

    private fun partFile(session: Long) = File(directory, "$session.part")
    private fun doneFile(session: Long) = File(directory, "$session.done")

    private companion object {
        const val FRAME_MS = 30
        /** More than the watch app ever sends. */
        const val MAX_CHUNK_SIZE = 8_192
        const val MAX_CHUNKS = 1_000
    }
}
