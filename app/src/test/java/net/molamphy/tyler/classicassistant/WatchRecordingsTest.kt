package net.molamphy.tyler.classicassistant

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.time.Duration
import java.time.ZonedDateTime
import java.util.zip.CRC32
import net.molamphy.tyler.classicassistant.assist.CaptureStore
import net.molamphy.tyler.classicassistant.pebble.WatchAudio
import net.molamphy.tyler.classicassistant.pebble.WatchRecordings
import net.molamphy.tyler.classicassistant.pebble.WatchRecordings.Heard
import net.molamphy.tyler.classicassistant.pebble.WatchRecordings.Result
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WatchRecordingsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var directory: File
    private lateinit var store: CaptureStore
    private lateinit var recordings: WatchRecordings
    private var now = ZonedDateTime.parse("2026-12-30T09:00:00-05:00[America/New_York]")

    /** Speech, as sent by the watch app: three chunks of half a second, then two of a second at half the rate. */
    private val speech: List<ByteArray> =
        DataInputStream(javaClass.getResourceAsStream("/watch-chunks.bin")!!).use { input ->
            buildList { while (input.available() > 0) add(ByteArray(input.readInt()).also(input::readFully)) }
        }

    /** Half a second. A code of 0 or 8 hardly changes the sample. */
    private val silence = ByteArray(4004) { if (it < 4) 0 else 0x80.toByte() }

    @Before
    fun setUp() {
        directory = folder.newFolder("watch")
        store = CaptureStore(folder.newFolder("captures"))
        restart()
    }

    /** As if Android had stopped the app. */
    private fun restart() {
        recordings = WatchRecordings(directory, store, now = { now })
    }

    private fun addAll(chunks: List<ByteArray>, session: Long = 1) =
        chunks.mapIndexed { i, chunk -> recordings.add(session, i.toLong(), chunk) }

    private fun pcm(chunks: List<ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        chunks.flatMap { WatchAudio.decode(it).asIterable() }.forEach {
            bytes.write(it.toInt())
            bytes.write(it.toInt() shr 8)
        }
        return bytes.toByteArray()
    }

    @Test
    fun `audio from the watch app is decoded at both rates`() {
        assertEquals(listOf(8000, 8000, 8000, 16000, 16000), speech.map { WatchAudio.decode(it).size })
        // Checked against another decoder
        val samples = pcm(speech.take(3))
        assertEquals(48_000, samples.size)
        assertEquals(FULL_RATE_CRC, CRC32().apply { update(samples) }.value)
    }

    @Test
    fun `anything else isn't audio`() {
        assertFalse(WatchAudio.isValid(ByteArray(0)))
        assertFalse(WatchAudio.isValid(ByteArray(4)))
        assertFalse("unknown rate", WatchAudio.isValid(byteArrayOf(2, 0, 0, 0, 0)))
        assertFalse("impossible step", WatchAudio.isValid(byteArrayOf(0, 89, 0, 0, 0)))
        assertFalse("impossible step", WatchAudio.isValid(byteArrayOf(0, -1, 0, 0, 0)))
        assertTrue(WatchAudio.isValid(byteArrayOf(0, 88, 0, 0, 0)))
        assertNull(recordings.add(1, 0, byteArrayOf(2, 0, 0, 0, 0)))
        assertNull("too long", recordings.add(1, 0, ByteArray(9000)))
    }

    @Test
    fun `a finished recording is stored with the time it started`() {
        val start = now
        recordings.add(1, 0, speech[0])
        now += Duration.ofMinutes(1)
        speech.drop(1).forEachIndexed { i, chunk -> assertEquals(Heard.SPEECH, recordings.add(1, i + 1L, chunk)) }

        val capture = (recordings.finish(1, 5) as Result.Stored).capture

        assertEquals(capture, store.list().single())
        assertTrue(capture.isFromWatch)
        assertEquals(start, capture.spokenAtTime)
        val wav = store.readAudio(capture.id)
        assertArrayEquals(pcm(speech), wav.copyOfRange(44, wav.size))
    }

    @Test
    fun `messages that arrive twice change nothing`() {
        addAll(speech)
        assertEquals(Heard.SPEECH, recordings.add(1, 4, speech[4]))
        assertEquals(Heard.SPEECH, recordings.add(1, 0, speech[0]))
        assertTrue(recordings.finish(1, 5) is Result.Stored)
        assertEquals(Result.Known, recordings.finish(1, 5))
        assertNull(recordings.add(1, 0, speech[0]))
        restart()
        assertEquals(Result.Known, recordings.finish(1, 5))

        assertEquals(pcm(speech).size + 44L, store.audioSize(store.list().single().id))
    }

    @Test
    fun `a recording with a missing part isn't accepted`() {
        assertNull("no beginning", recordings.add(1, 1, speech[1]))
        recordings.add(1, 0, speech[0])
        assertNull("a gap", recordings.add(1, 2, speech[2]))
        assertEquals(Result.Incomplete, recordings.finish(1, 3))
        assertEquals(Result.Incomplete, recordings.finish(1, 0))
        assertEquals("unknown", Result.Incomplete, recordings.finish(2, 1))
        assertTrue(store.list().isEmpty())
        // The watch sends the rest again
        assertEquals(Heard.SPEECH, recordings.add(1, 1, speech[1]))
        assertTrue(recordings.finish(1, 2) is Result.Stored)
    }

    @Test
    fun `goes on where it was after a restart`() {
        val start = now
        addAll(speech.take(3))
        restart()
        now += Duration.ofMinutes(1)
        assertEquals(Heard.SPEECH, recordings.add(1, 3, speech[3]))
        restart()
        val capture = (recordings.finish(1, 4) as Result.Stored).capture
        assertEquals(start, capture.spokenAtTime)
        assertEquals(pcm(speech.take(4)).size + 44L, store.audioSize(capture.id))
    }

    @Test
    fun `a cancelled recording is thrown away`() {
        addAll(speech)
        recordings.discard(1)
        assertEquals(Result.Incomplete, recordings.finish(1, 5))
        assertTrue(directory.listFiles()!!.isEmpty())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `a new recording replaces one that was never finished`() {
        addAll(speech, session = 1)
        addAll(speech.take(2), session = 2)
        assertEquals(1, directory.listFiles()!!.size)
        assertEquals(Result.Incomplete, recordings.finish(1, 5))
        assertTrue(recordings.finish(2, 2) is Result.Stored)
    }

    @Test
    fun `a damaged recording isn't accepted`() {
        addAll(speech)
        val file = directory.listFiles()!!.single()
        file.writeBytes(file.readBytes().dropLast(10).toByteArray())
        restart()
        assertNull(recordings.add(1, 5, speech[0]))
        assertEquals(Result.Incomplete, recordings.finish(1, 5))
    }

    @Test
    fun `hears when the user is done, also after a restart`() {
        val heard = addAll(speech + List(5) { silence })
        assertEquals(Heard.SPEECH, heard[5])
        assertEquals(Heard.FINISHED, heard.last())
        restart()
        assertEquals(Heard.FINISHED, recordings.add(1, 10, silence))
    }

    @Test
    fun `hears that nothing is said`() {
        val heard = addAll(List(13) { silence })
        assertTrue(heard.take(11).all { it == Heard.SPEECH })
        assertEquals(Heard.NOTHING, heard.last())
    }

    private companion object {
        const val FULL_RATE_CRC = 154606264L
    }
}
