package com.tylermolamphy.classicassistant

import com.tylermolamphy.classicassistant.assist.WordDetector
import com.tylermolamphy.classicassistant.assist.WordDots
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

        repeat(200 * levels.size) { words.heard(levels[it % levels.size], 10_000 + it * 30L) }
        assertEquals(WordDots.MAX_DOTS, words.dots.size)
        assertEquals(words.dots.size, words.dots.map { it.id }.toSet().size)
        assertTrue(words.dots.all { it.x in 0f..1f && it.y in 0f..1f })
    }
}
