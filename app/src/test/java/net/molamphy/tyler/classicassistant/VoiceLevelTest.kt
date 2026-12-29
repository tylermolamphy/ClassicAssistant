package net.molamphy.tyler.classicassistant

import java.util.Random
import net.molamphy.tyler.classicassistant.assist.VoiceLevel
import net.molamphy.tyler.classicassistant.assist.WordDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLevelTest {

    private val frameMs = 30
    private val random = Random(1)

    /** Loudness in dB of a room that strays about [stray] from [db]. */
    private fun room(ms: Int, db: Double, stray: Double) = List(ms / frameMs) { db + stray * random.nextGaussian() }

    /** Syllables of [db] with gaps in which only the [room] is heard. */
    private fun speech(ms: Int, db: Double, room: Double) = List(ms / frameMs) { if (it % 8 < 6) db else room }

    private fun levels(frames: List<Double>) = VoiceLevel(frameMs).let { voice -> frames.map { voice.heard(it) } }

    private fun words(levels: List<Float>): Int {
        val detector = WordDetector()
        return levels.withIndex().count { (index, level) -> detector.heard(level, index * 30L) }
    }

    @Test
    fun `a noisy room isn't a voice, however loud it is`() {
        for (db in listOf(-60.0, -45.0, -30.0, -15.0)) {
            for (stray in listOf(0.0, 1.0, 3.0)) {
                assertTrue("$db ± $stray", levels(room(20_000, db, stray)).all { it == 0f })
            }
        }
    }

    @Test
    fun `clatter isn't a voice`() {
        val frames = room(10_000, -40.0, 2.0).mapIndexed { index, db -> if (index % 40 < 3) db + 25 else db }
        assertTrue(levels(frames).all { it == 0f })
    }

    @Test
    fun `a voice shows within a second, also over noise`() {
        for ((room, voice) in listOf(-65.0 to -25.0, -45.0 to -25.0, -35.0 to -20.0)) {
            val levels = levels(room(2_000, room, 1.5) + speech(3_000, voice, room))
            val shownAfter = levels.indexOfFirst { it > 0f } * frameMs - 2_000
            assertTrue("$voice over $room after $shownAfter ms", shownAfter in 300..1_000)
            assertTrue(words(levels) >= 5)
        }
    }

    @Test
    fun `speaking right away shows too`() {
        assertTrue(levels(speech(3_000, -25.0, -65.0)).indexOfFirst { it > 0f } * frameMs in 300..1_500)
    }

    @Test
    fun `the room adds no words once the user is done`() {
        val speaking = room(1_000, -40.0, 2.0) + speech(3_000, -20.0, -40.0)
        val levels = levels(speaking + room(5_000, -40.0, 2.0))
        assertEquals(words(levels.take(speaking.size)), words(levels))
    }

    @Test
    fun `a microphone that starts silent doesn't make the room seem loud`() {
        for (silentMs in listOf(30, 150, 600)) {
            val frames = List(silentMs / frameMs) { -90.3 } + listOf(-70.0, -50.0) + room(10_000, -35.0, 2.0)
            assertTrue("$silentMs ms", levels(frames).all { it == 0f })
        }
    }
}
