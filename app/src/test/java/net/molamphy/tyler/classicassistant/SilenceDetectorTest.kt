package net.molamphy.tyler.classicassistant

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import net.molamphy.tyler.classicassistant.assist.SilenceDetector
import net.molamphy.tyler.classicassistant.assist.SilenceDetector.State
import net.molamphy.tyler.classicassistant.assist.wavOf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceDetectorTest {

    private val frameMs = 30
    private val random = Random(1)

    /** One frame of background [noise] with a tone of [voice] amplitude on top. */
    private fun frame(noise: Int, voice: Int = 0) = ShortArray(480) { i ->
        (random.nextGaussian() * noise + voice * sin(2 * PI * 200 * i / 16_000)).toInt()
            .coerceIn(-32768, 32767).toShort()
    }

    /** Syllables with short gaps, like speech. */
    private fun speech(ms: Int, noise: Int, voice: Int) =
        List(ms / frameMs) { frame(noise, if (it % 8 < 6) voice else 0) }

    private fun quiet(ms: Int, noise: Int) = List(ms / frameMs) { frame(noise) }

    /** Feeds [frames] until the detector stops; returns its state and the time it took. */
    private fun run(detector: SilenceDetector, frames: List<ShortArray>): Pair<State, Int> {
        frames.forEachIndexed { i, samples ->
            val state = detector.process(samples)
            if (state != State.LISTENING) return state to (i + 1) * frameMs
        }
        return State.LISTENING to frames.size * frameMs
    }

    @Test
    fun `finishes about 1500 ms after speech ends`() {
        for ((noise, voice) in listOf(20 to 3_000, 300 to 6_000, 20 to 600)) {
            val (state, ms) = run(
                SilenceDetector(frameMs), quiet(600, noise) + speech(2_400, noise, voice) + quiet(4_000, noise)
            )
            assertEquals("noise $noise", State.FINISHED, state)
            assertTrue("noise $noise took $ms", ms in 4_300..4_900)
        }
    }

    @Test
    fun `speaking immediately is detected`() {
        val (state, ms) = run(SilenceDetector(frameMs), speech(1_500, 20, 4_000) + quiet(4_000, 20))
        assertEquals(State.FINISHED, state)
        assertTrue("took $ms", ms in 2_800..3_400)
    }

    @Test
    fun `a pause shorter than the limit does not end it`() {
        val frames = speech(1_000, 20, 4_000) + quiet(1_100, 20) + speech(1_000, 20, 4_000)
        assertEquals(State.LISTENING, run(SilenceDetector(frameMs), frames).first)
    }

    /** Others talk from [othersDb] down to 15 dB less, which alone never is quiet for long enough. */
    private fun others(ms: Int, othersDb: Double) = List(ms / frameMs) { if (it % 30 < 20) othersDb else othersDb - 15 }

    private fun runDb(frames: List<Double>): Pair<State, Int> {
        val detector = SilenceDetector(frameMs)
        frames.forEachIndexed { i, db ->
            val state = detector.process(db)
            if (state != State.LISTENING) return state to (i + 1) * frameMs
        }
        return State.LISTENING to frames.size * frameMs
    }

    /** The user at -20 dB over [room], with syllables like in [speech]. */
    private fun over(room: List<Double>) = room.mapIndexed { i, db -> if (i % 8 < 6) -20.0 else db }

    @Test
    fun `finishes while others keep talking nearby`() {
        val (state, ms) = runDb(others(1_200, -42.0) + over(others(3_000, -42.0)) + others(15_000, -42.0))
        assertEquals(State.FINISHED, state)
        assertTrue("took $ms", ms in 5_700..6_700)
    }

    @Test
    fun `a pause while others keep talking does not end it`() {
        val frames = others(1_200, -42.0) + over(others(2_000, -42.0)) + others(1_500, -42.0) + over(others(1_500, -42.0))
        assertEquals(State.LISTENING, runDb(frames).first)
    }

    @Test
    fun `a clang louder than the user does not end it`() {
        val frames = (List(40) { -60.0 } + over(List(150) { -60.0 })).mapIndexed { i, db -> if (i in 60..61) -3.0 else db }
        assertEquals(State.LISTENING, runDb(frames).first)
    }

    @Test
    fun `silence and steady noise time out as no speech`() {
        for (noise in listOf(0, 20, 300)) {
            assertEquals("noise $noise", State.NO_SPEECH to 6_000, run(SilenceDetector(frameMs), quiet(9_000, noise)))
        }
    }

    @Test
    fun `a click is not speech`() {
        val detector = SilenceDetector(frameMs)
        run(detector, quiet(600, 20) + listOf(frame(20, 20_000)) + quiet(600, 20))
        assertFalse(detector.heardSpeech)
    }

    @Test
    fun `long speech is cut off at the limit`() {
        assertEquals(State.FINISHED to 300_000, run(SilenceDetector(frameMs), speech(310_000, 20, 4_000)))
    }

    @Test
    fun `someone thinking aloud may pause for longer`() {
        for (noise in listOf(20, 300)) {
            val pauses = List(4) { speech(16_000, noise, 6_000) + quiet(2_500, noise) }.flatten()
            assertEquals("noise $noise", State.LISTENING, run(SilenceDetector(frameMs), pauses).first)

            val (state, ms) = run(SilenceDetector(frameMs), speech(20_000, noise, 6_000) + quiet(6_000, noise))
            assertEquals("noise $noise", State.FINISHED, state)
            assertTrue("noise $noise took $ms", ms in 22_800..23_700)
        }
    }

    @Test
    fun `wav header describes the audio`() {
        val pcm = ByteArray(3_200) { it.toByte() }
        val wav = wavOf(pcm, 16_000)
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(wav.size - 8, header.getInt(4))
        assertEquals("WAVEfmt ", String(wav, 8, 8))
        assertEquals(16_000, header.getInt(24))
        assertEquals(32_000, header.getInt(28))
        assertEquals(pcm.size, header.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }
}
