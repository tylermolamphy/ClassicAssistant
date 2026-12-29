package net.molamphy.tyler.classicassistant

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import net.molamphy.tyler.classicassistant.assist.IntentExtractor
import net.molamphy.tyler.classicassistant.assist.SpokenItem
import net.molamphy.tyler.classicassistant.data.PreferencesRepository
import net.molamphy.tyler.classicassistant.network.OpenRouterClient
import net.molamphy.tyler.classicassistant.network.defaultHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Asks the real model, so it's only part of the build if a key is set:
 * `OPENROUTER_API_KEY=... ./gradlew testDebugUnitTest --tests '*SpokenIdeaLiveTest' -i`.
 * Set OPENROUTER_MODEL to try a model other than the default.
 */
class SpokenIdeaLiveTest {

    /** [expected] has the kind of each item, in any order, as "idea+2" for an idea with subtasks. */
    private class Case(val text: String, vararg val expected: String)

    private val now = ZonedDateTime.of(2026, 12, 22, 14, 0, 0, 0, ZoneId.of("America/New_York"))

    private val cases = listOf(
        Case(
            "So I've been thinking about the garage, it's just full of junk and I never use it, and I'd really like it to be " +
                "a workshop. I'd have to clear out the old boxes first, and then get an electrician to quote for more outlets, " +
                "and, um, probably measure the back wall for a workbench. It would be so nice to have a place to build things.",
            "idea+2"
        ),
        Case(
            "I had this idea for a story where the lighthouse keeper slowly realises that the ships he's been guiding are " +
                "all from different centuries. And he can't tell anyone, because the only person he talks to is on the radio, " +
                "and that voice might not be from his time either. It should feel lonely but not scary.",
            "idea"
        ),
        Case(
            "I'm thinking about dad's seventieth birthday, maybe a weekend at the lake with everyone. I'd need to book the " +
                "cabin, and ask my sister about the food, and find those old photos for a slideshow. He'd love that. Oh, and " +
                "put dentist on my calendar for January 8th at 2:30.",
            "idea+2", "event"
        ),
        // Not ideas
        Case("Buy milk", "task"),
        Case("Do dishes and take out trash", "task", "task"),
        Case(
            "Buy milk, call the bank, return the library books, water the plants, and email Sam about the invoice",
            "task", "task", "task", "task", "task"
        ),
        Case("Dentist Tuesday at 3", "event"),
        Case("Set a timer for ten minutes", "timer")
    )

    @Test
    fun `the model tells ideas from lists`() {
        val client = OpenRouterClient(defaultHttpClient(), System.getenv("OPENROUTER_API_KEY").orEmpty())
        val model = System.getenv("OPENROUTER_MODEL") ?: PreferencesRepository.DEFAULT_TEXT_MODEL
        val wrong = mutableListOf<String>()
        for (case in cases) repeat(RUNS) {
            val got = runCatching { runBlocking { IntentExtractor.extract(client, model, case.text, now) } }
            val answer = got.fold({ items -> items.map(::describe).sorted() }, { listOf("error: ${it.message}") })
            val isRight = answer == case.expected.sorted()
            println("${if (isRight) "ok   " else "WRONG"} [${case.text.take(60)}] ${got.getOrNull()?.map { it.title to it.subtasks }}")
            if (!isRight) wrong += "[${case.text}] expected ${case.expected.sorted()}, got $answer"
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    private fun describe(item: SpokenItem): String = when {
        !item.isIdea -> item.type.name.lowercase()
        item.subtasks.isEmpty() -> "idea"
        else -> "idea+2"
    }

    private companion object {
        const val RUNS = 3
    }
}
