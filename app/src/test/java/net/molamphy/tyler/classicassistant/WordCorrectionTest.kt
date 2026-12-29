package net.molamphy.tyler.classicassistant

import net.molamphy.tyler.classicassistant.assist.WordCorrection
import net.molamphy.tyler.classicassistant.assist.applyTo
import net.molamphy.tyler.classicassistant.assist.placesOf
import org.junit.Assert.assertEquals
import org.junit.Test

class WordCorrectionTest {

    private fun correct(text: String, vararg pairs: Pair<String, String>) =
        pairs.map { (word, replacement) -> WordCorrection(word, replacement) }.applyTo(text)

    @Test
    fun `every occurrence is replaced, however it's written`() {
        val mazda = "mosh pit" to "Mazda"
        assertEquals("Wash the Mazda", correct("Wash the mosh pit", mazda))
        assertEquals("Mazda, Mazda. Mazda!", correct("Mosh pit, MOSH  PIT. mosh-pit!", mazda))
        assertEquals("the Mazda's oil", correct("the mosh pit's oil", mazda))
        assertEquals("Mazda", correct("mosh pit", " mosh pit " to " Mazda "))
    }

    @Test
    fun `only whole words are replaced`() {
        assertEquals("my dog in a category, concat cat2", correct("my cat in a category, concat cat2", "cat" to "dog"))
        assertEquals("caf\u00e9 and tea", correct("caf\u00e9 and caf", "caf" to "tea"))
        assertEquals("moshpit", correct("moshpit", "mosh pit" to "Mazda"))
    }

    @Test
    fun `only replacements that made a difference are reported`() {
        fun changed(text: String, vararg pairs: Pair<String, String>) = buildList {
            pairs.map { (word, replacement) -> WordCorrection(word, replacement) }.applyTo(text) { add(it) }
        }
        val pairs = arrayOf("mosh pit" to " Mazda ", "tyler" to "Tyler", "cat" to "dog")
        assertEquals(listOf("Mazda"), changed("Tyler, wash the mosh pit", *pairs))
        assertEquals(listOf("Tyler"), changed("tyler", *pairs))
        assertEquals(emptyList<String>(), changed("the Mazda", *pairs))
    }

    @Test
    fun `corrected words are found only as whole words`() {
        fun found(text: String, vararg words: String) = text.placesOf(words.toList()).map { text.substring(it) }
        assertEquals(listOf("Mazda", "mazda"), found("Mazda's oil, mazda, Mazdas", "Mazda"))
        assertEquals(listOf("new Mazda", "Mazda"), found("new Mazda or Mazda", "Mazda", "new Mazda"))
        assertEquals(listOf("C++"), found("Learn C++ (c)", "C++"))
        assertEquals(emptyList<String>(), found("Buy milk"))
        assertEquals(emptyList<String>(), found("Buy milk", " "))
    }

    @Test
    fun `corrections don't change each other's results`() {
        assertEquals("Bob met Al", correct("Al met Bob", "al" to "Bob", "bob" to "Al"))
        assertEquals("the new Mazda", correct("the Mazda", "Mazda" to "new Mazda"))
    }

    @Test
    fun `the longest match wins, then the first`() {
        val pairs = arrayOf("mosh" to "Josh", "mosh pit" to "Mazda", "mosh pit" to "Toyota")
        assertEquals("Josh drives the Mazda", correct("mosh drives the mosh pit", *pairs))
    }

    @Test
    fun `incomplete pairs do nothing`() {
        assertEquals("buy milk", correct("buy milk", "milk" to "", "" to "x", "buy" to "  ", " " to "y"))
        assertEquals("buy milk", correct("buy milk"))
        assertEquals("", correct("", "milk" to "silk"))
    }

    @Test
    fun `symbols and other alphabets are taken literally`() {
        assertEquals("pay \$1 \\0 now", correct("pay a.b now", "a.b" to "\$1 \\0"))
        assertEquals("pay axb now", correct("pay axb now", "a.b" to "no"))
        assertEquals("learn Rust", correct("learn c++", "C++" to "Rust"))
        assertEquals("a \u2013 b", correct("a - b", "-" to "\u2013"))
        assertEquals("z\u00fcrich", correct("\u00dcBER", "\u00fcber" to "z\u00fcrich"))
        assertEquals("ask Siobhan", correct("ask she\u2019s von", "she's von" to "Siobhan"))
    }
}
