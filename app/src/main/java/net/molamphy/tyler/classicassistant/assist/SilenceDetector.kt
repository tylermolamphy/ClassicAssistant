package net.molamphy.tyler.classicassistant.assist

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Decides when the user has finished speaking, from the loudness of successive audio frames.
 * Adapts to background noise, so it works in a quiet room and in a car. Either of two things ends
 * it: silence compared to the background, or compared to the user's voice. The latter is for when
 * others keep talking nearby. Someone who has been speaking for [longSpeechMs] is thinking aloud, and may
 * pause for longer.
 */
class SilenceDetector(
    private val frameMs: Int,
    private val endSilenceMs: Int = 1_500,
    private val noSpeechTimeoutMs: Int = 6_000,
    private val maxDurationMs: Int = MAX_DURATION_MS,
    private val longSpeechMs: Int = 15_000,
    private val longEndSilenceMs: Int = 3_000
) {
    enum class State { LISTENING, FINISHED, NO_SPEECH }

    /** Loudness of the voice in the last frame, from 0 to 1, for showing. See [VoiceLevel]. */
    var level: Float = 0f
        private set
    var heardSpeech: Boolean = false
        private set

    private val voice = VoiceLevel(frameMs)
    private var noiseFloorDb: Double? = null
    private var elapsedMs = 0
    private var voicedMs = 0
    private var silentMs = 0

    fun process(samples: ShortArray, count: Int = samples.size): State = process(loudnessDb(samples, count))

    internal fun process(db: Double): State {
        val previousFloor = noiseFloorDb ?: db.coerceIn(MIN_FLOOR_DB, MAX_INITIAL_FLOOR_DB)
        // Drop quickly to the quiet between words; rise slowly so speech isn't taken for noise
        val floor = if (db < previousFloor) {
            max(MIN_FLOOR_DB, previousFloor + (db - previousFloor) * 0.3)
        } else {
            minOf(db, previousFloor + FLOOR_RISE_DB_PER_SECOND * frameMs / 1000)
        }
        noiseFloorDb = floor
        level = voice.heard(db)
        elapsedMs += frameMs

        if (db > floor + SPEECH_MARGIN_DB) {
            voicedMs += frameMs
            silentMs = 0
            // Ignore clicks and bumps
            if (voicedMs >= MIN_SPEECH_MS) heardSpeech = true
        } else {
            silentMs += frameMs
            if (silentMs >= MIN_SPEECH_MS) voicedMs = 0
        }
        if (voice.isSpeaking) heardSpeech = true

        val spokenForMs = elapsedMs - max(silentMs, voice.silentMs)
        val allowedMs = if (spokenForMs >= longSpeechMs) longEndSilenceMs else endSilenceMs
        val isDone = silentMs >= allowedMs || voice.silentMs >= allowedMs + VOICE_EXTRA_MS
        return when {
            heardSpeech && (isDone || elapsedMs >= maxDurationMs) -> State.FINISHED
            !heardSpeech && elapsedMs >= noSpeechTimeoutMs -> State.NO_SPEECH
            else -> State.LISTENING
        }
    }

    private fun loudnessDb(samples: ShortArray, count: Int): Double {
        if (count == 0) return MIN_FLOOR_DB
        var sum = 0.0
        for (i in 0 until count) sum += samples[i].toDouble() * samples[i]
        return 20 * log10(max(sqrt(sum / count), 1.0) / Short.MAX_VALUE)
    }

    companion object {
        const val MAX_DURATION_MS = 5 * 60_000
        private const val MIN_FLOOR_DB = -70.0
        private const val MAX_INITIAL_FLOOR_DB = -45.0
        private const val FLOOR_RISE_DB_PER_SECOND = 3.0
        private const val SPEECH_MARGIN_DB = 10.0
        private const val MIN_SPEECH_MS = 120
        /** Going by the user's voice takes longer, as it's easier to mistake a pause for the end. */
        private const val VOICE_EXTRA_MS = 500
    }
}
