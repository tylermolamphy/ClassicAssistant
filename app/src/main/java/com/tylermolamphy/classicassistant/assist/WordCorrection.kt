package com.tylermolamphy.classicassistant.assist

import kotlinx.serialization.Serializable

/** A [word] that speech recognition gets wrong, and the [replacement] that was really said. */
@Serializable
data class WordCorrection(val word: String = "", val replacement: String = "") {
    /** One that's only half filled in does nothing: it would remove the word from everything that's said. */
    val isComplete: Boolean get() = word.isNotBlank() && replacement.isNotBlank()
}

/**
 * Replaces each whole word or phrase, however it's capitalised. It's done in one pass, so the result
 * of one correction is never changed by another. Where several fit, the longest is used.
 */
fun List<WordCorrection>.applyTo(text: String): String {
    val usable = filter { it.isComplete }.sortedByDescending { it.word.trim().length }
    if (usable.isEmpty()) return text
    // One group for each correction tells which of them matched
    val pattern = usable.joinToString("|", "(?<!$IN_WORD)(?:", ")(?!$IN_WORD)") { "(${it.word.toPattern()})" }
    return Regex(pattern, RegexOption.IGNORE_CASE).replace(text) { match ->
        usable[(1..usable.size).first { match.groups[it] != null } - 1].replacement.trim()
    }
}

private const val IN_WORD = """[\p{L}\p{M}\p{N}]"""
private val WORD_BREAK = Regex("""[\s-]+""")
private val APOSTROPHE = Regex("['’]")

/** Recognition may write the same phrase with a hyphen, or with another kind of apostrophe. */
private fun String.toPattern(): String = trim().split(WORD_BREAK).filter { it.isNotEmpty() }
    .joinToString("""[\s-]+""") { part -> part.split(APOSTROPHE).joinToString("['’]") { Regex.escape(it) } }
    .ifEmpty { Regex.escape(trim()) }
