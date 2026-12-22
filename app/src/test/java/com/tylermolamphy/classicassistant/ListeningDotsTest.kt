package com.tylermolamphy.classicassistant

import com.tylermolamphy.classicassistant.assist.WordDetector
import com.tylermolamphy.classicassistant.assist.WordDots
import com.tylermolamphy.classicassistant.assist.danceX
import com.tylermolamphy.classicassistant.assist.flowAlong
import com.tylermolamphy.classicassistant.assist.isInRow
import kotlin.random.Random
import org.junit.Assert.assertEquals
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
    fun `dots dance in the middle 70 percent`() {
        assertEquals(150f + 11f, danceX(0f, 1000f, 11f), 0.01f)
        assertEquals(500f, danceX(0.5f, 1000f, 11f), 0.01f)
        assertEquals(850f - 11f, danceX(1f, 1000f, 11f), 0.01f)
    }

    @Test
    fun `each of the first five words takes one dot from the row`() {
        assertEquals(listOf(5, 4, 3, 2, 1, 0, 0), (0..6).map { words -> (0 until 5).count { isInRow(it, words) } })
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
