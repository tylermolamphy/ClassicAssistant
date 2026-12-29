package net.molamphy.tyler.classicassistant

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import net.molamphy.tyler.classicassistant.assist.WordDetector
import net.molamphy.tyler.classicassistant.assist.WordDot
import net.molamphy.tyler.classicassistant.assist.WordDots
import net.molamphy.tyler.classicassistant.assist.danceX
import net.molamphy.tyler.classicassistant.assist.flowAlong
import net.molamphy.tyler.classicassistant.assist.isInRow
import net.molamphy.tyler.classicassistant.assist.waitingHop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListeningDotsTest {

    private val quiet = List(10) { 0.02f }
    /** About a third of a second, as loudness every 30 ms. */
    private val word = listOf(0.3f, 0.6f, 0.8f, 0.8f, 0.7f, 0.6f, 0.4f, 0.3f, 0.2f, 0.15f)

    private fun wordsIn(levels: List<Float>): Int {
        val detector = WordDetector()
        return levels.withIndex().count { (index, level) -> detector.heard(level, index * 30L) }
    }

    @Test
    fun `each word is noticed once`() {
        assertEquals(1, wordsIn(quiet + word + quiet))
        assertEquals(3, wordsIn(quiet + word + quiet + word + quiet + word + quiet))
        // Without a pause in between
        assertEquals(4, wordsIn(quiet + word + word + word + word))
    }

    @Test
    fun `words are noticed even if some of the loudness is skipped`() {
        val levels = List(5) { quiet + word }.flatten()
        val detector = WordDetector()
        assertEquals(5, levels.indices.filter { it % 3 == 0 }.count { detector.heard(levels[it], it * 30L) })
    }

    @Test
    fun `quiet, steady noise and faint sounds aren't words`() {
        assertEquals(0, wordsIn(List(200) { 0f }))
        assertEquals(0, wordsIn(List(200) { if (it % 2 == 0) 0.05f else 0.18f }))
        assertEquals(1, wordsIn(List(200) { 0.7f }))
    }

    @Test
    fun `every word adds dots inside the panel, up to a limit`() {
        val words = WordDots(Random(1))
        val levels = quiet + word
        repeat(3 * levels.size) { words.heard(levels[it % levels.size], it * 30L) }
        assertEquals(3 * WordDots.DOTS_PER_WORD, words.dots.size)
        assertEquals(3, words.count)

        repeat(200 * levels.size) { words.heard(levels[it % levels.size], 10_000 + it * 30L) }
        val staying = words.dots.filterNot { it.isLeaving }
        assertEquals(WordDots.MAX_DOTS, staying.size)
        assertEquals(words.dots.takeLast(WordDots.MAX_DOTS), staying)
        assertEquals(words.dots.size, words.dots.map { it.id }.toSet().size)
        assertTrue(words.dots.all { it.x in 0f..1f && it.y in 0f..1f })
    }

    @Test
    fun `dots sprout from the nearest dot that stays and is far enough for a long stick`() {
        fun distance(dot: WordDot, x: Float, y: Float) = hypot(4 * (dot.x - x), dot.y - y)
        val words = WordDots(Random(1))
        val levels = quiet + word
        var known = emptyList<WordDot>()
        repeat(30 * levels.size) { step ->
            words.heard(levels[step % levels.size], step * 30L)
            val new = words.dots - known.toSet()
            new.forEach { dot ->
                val parent = dot.parent
                if (parent == null) {
                    // The middle one of the row, which the third word takes
                    assertTrue(words.count < 3)
                } else {
                    assertTrue(!parent.isLeaving && parent.id < dot.id)
                    val others = words.dots.filter { it.id < dot.id && !it.isLeaving }.takeLast(WordDots.MAX_DOTS - 2)
                    val far = others.filter { abs(it.x - dot.x) >= WordDots.MIN_STICK }
                    if (far.isEmpty()) {
                        assertTrue(others.all { distance(it, dot.x, dot.y) <= distance(parent, dot.x, dot.y) })
                    } else {
                        assertTrue(parent in far)
                        assertTrue(far.all { distance(it, dot.x, dot.y) >= distance(parent, dot.x, dot.y) })
                    }
                }
            }
            known = words.dots.toList()
        }
        assertEquals(30, words.count)
    }

    @Test
    fun `dots stay inside while they bounce`() = runBlocking {
        val parent = WordDot(0, 0.3f, 0.6f, parent = null, Random(1))
        assertEquals(Offset(0.5f, 0.5f), parent.place())
        parent.sprouted.snapTo(1f)
        val dot = WordDot(1, 0.9f, 0.05f, parent, Random(1))
        assertEquals(parent.place(), dot.place())
        for (step in 0..30) {
            dot.sprouted.snapTo(step / 10f)
            for (stretch in listOf(-1f, 0f, 1f)) {
                val place = dot.place(stretch)
                assertTrue(place.x in 0f..1f && place.y in 0f..1f)
            }
        }
        dot.sprouted.snapTo(1f)
        assertEquals(0.9f, dot.place().x, 0.001f)
        assertEquals(0.05f, dot.place().y, 0.001f)
    }

    @Test
    fun `the voice stretches sticks away from where they start`() = runBlocking {
        val parent = WordDot(0, 0.2f, 0.5f, parent = null, Random(1))
        parent.sprouted.snapTo(1f)
        val dot = WordDot(1, 0.6f, 0.5f, parent, Random(1))
        dot.sprouted.snapTo(1f)
        assertEquals(0.7f, dot.place(0.25f).x, 0.001f)
        assertEquals(0.5f, dot.place(-0.25f).x, 0.001f)
    }

    @Test
    fun `a loose stick moves on to another dot`() {
        val words = WordDots(Random(1))
        fun dot(id: Int, x: Float, parent: WordDot?) = WordDot(id, x, 0.5f, parent, Random(1)).also { words.dots += it }
        val old = dot(0, 0.5f, null)
        val dot = dot(1, 0.1f, old)
        val child = dot(2, 0.4f, dot)
        val near = dot(3, 0.2f, old)
        val far = dot(4, 0.6f, old)
        dot(5, 0.9f, old)
        assertTrue(!words.isLoose(old) && !words.isLoose(dot))
        old.isLeaving = true
        assertTrue(words.isLoose(dot) && !words.isLoose(child))
        // Not the one linked to it already, nor one so near that the stick would be short
        assertEquals(far, words.newParentFor(dot))
        words.dots.removeAll(listOf(old, far, words.dots.last()))
        assertEquals(near, words.newParentFor(dot))
    }

    @Test
    fun `dots dance in the middle 70 percent`() {
        assertEquals(150f + 11f, danceX(0f, 1000f, 11f), 0.01f)
        assertEquals(500f, danceX(0.5f, 1000f, 11f), 0.01f)
        assertEquals(850f - 11f, danceX(1f, 1000f, 11f), 0.01f)
    }

    @Test
    fun `each of the first three words takes one dot from the row`() {
        assertEquals(listOf(3, 2, 1, 0, 0), (0..4).map { words -> (0 until 3).count { isInRow(it, words) } })
    }

    @Test
    fun `waiting dots hop from left to right, then rest`() {
        val cycle = List(100) { it / 100f }
        val tops = (0 until 3).map { index -> cycle.maxBy { waitingHop(index, it) } }
        assertEquals(tops.sorted().distinct(), tops)
        assertTrue(cycle.all { at -> (0 until 3).all { waitingHop(it, at) in 0f..1f } })
        assertTrue(cycle.count { at -> (0 until 3).all { waitingHop(it, at) == 0f } } >= 25)
        // Repeats without a jump
        (0 until 3).forEach { assertEquals(waitingHop(it, 0f), waitingHop(it, 0.9999f), 0.01f) }
    }

    @Test
    fun `dots start and end together, and never pass the front of the line`() {
        for (lag in listOf(0f, 0.3f, 0.6f)) {
            assertEquals(0f, flowAlong(0f, lag), 0f)
            assertEquals(1f, flowAlong(1f, lag), 0f)
            val places = (0..100).map { flowAlong(it / 100f, lag) }
            assertEquals(places.sorted(), places)
            assertTrue(places.withIndex().all { (step, place) -> place <= step / 100f })
        }
    }
}
