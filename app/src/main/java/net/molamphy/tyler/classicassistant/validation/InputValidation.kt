package net.molamphy.tyler.classicassistant.validation

/** Limits and clean-up for what goes into an event. Free of Android classes, so plain JUnit tests can use it. */
object InputValidation {

    const val MAX_TITLE_LENGTH = 150
    const val MAX_LOCATION_LENGTH = 200
    const val MAX_DESCRIPTION_LENGTH = 1000

    /**
     * Trim leading/trailing whitespace from [raw].
     * Returns `null` when the result is blank (empty or whitespace-only).
     */
    fun sanitizeTitle(raw: String): String? = raw.trim().ifBlank { null }

    /**
     * Cut [text] to at most [maxLength] chars, marking the cut with "…".
     * Never splits a surrogate pair (emoji).
     */
    fun truncate(text: String, maxLength: Int): String {
        if (text.length <= maxLength) return text
        val cut = text.take(maxLength - 1)
        return (if (cut.last().isHighSurrogate()) cut.dropLast(1) else cut) + "…"
    }
}
