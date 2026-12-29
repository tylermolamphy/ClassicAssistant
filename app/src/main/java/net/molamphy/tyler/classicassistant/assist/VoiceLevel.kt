package net.molamphy.tyler.classicassistant.assist

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * How loud the user's voice is, for showing. Stays 0 until someone is clearly speaking over the
 * noise of the room, so a word or two may be missed. Only a voice about as loud as the user's, such
 * as a conversation right next to the phone, can still be mistaken for it.
 *
 * Also tells how long the user has been silent, even if others are still talking further away.
 */
internal class VoiceLevel(private val frameMs: Int) {
    private val firstFrames = mutableListOf<Double>()
    private var skippedMs = 0
    /** The usual loudness of the room, and how far it usually strays from that. */
    private var roomDb: Double? = null
    private var strayDb = 2.0
    /** How long it has been louder than the room. Goes down more slowly than up, for the gaps in speech. */
    private var louderMs = 0.0
    /** Whether someone has clearly spoken. Stays true. */
    var isSpeaking = false
        private set
    /** How loud the user is at their loudest. Goes down slowly, in case they speak more softly. */
    private var voiceDb = Double.NEGATIVE_INFINITY
    private val lastFrames = ArrayDeque<Double>()
    private var voicedMs = 0
    /** How long it has been much quieter than the user's voice, not counting bumps. 0 until [isSpeaking]. */
    var silentMs = 0
        private set

    /** Takes the loudness of the next frame. Returns how far the voice is above the room, from 0 to 1. */
    fun heard(db: Double): Float {
        val room = roomDb ?: return learn(db)
        val above = db - room
        followVoice(db, room)
        if (isSpeaking) {
            // The voice itself hardly counts as the room getting louder
            roomDb = room + if (above > 0) min(above, RISE_DB_PER_SECOND * frameMs / 1000) else above * FALL * frameMs / ADAPT_MS
        } else {
            if (above > max(MIN_MARGIN_DB, STRAY_MARGIN * strayDb)) louderMs += frameMs
            else louderMs = max(0.0, louderMs - frameMs / 3.0)
            isSpeaking = louderMs >= SPEAKING_MS
            strayDb += (min(abs(above), MAX_STRAY_DB) - strayDb) * frameMs / ADAPT_MS
            roomDb = room + above * (if (above > 0) 1 else FALL) * frameMs / ADAPT_MS
        }
        return if (isSpeaking) (above / RANGE_DB).coerceIn(0.0, 1.0).toFloat() else 0f
    }

    private fun followVoice(db: Double, room: Double) {
        lastFrames += db
        if (lastFrames.size * frameMs > SUSTAINED_MS) lastFrames.removeFirst()
        // The quietest of a few, so that something that falls doesn't count as a loud voice
        val sustained = lastFrames.min()
        voiceDb -= RISE_DB_PER_SECOND * frameMs / 1000
        if (sustained - room > MIN_MARGIN_DB) voiceDb = max(voiceDb, sustained)
        if (!isSpeaking) return

        val overRoom = room + (STRAY_MARGIN * strayDb).coerceIn(MIN_MARGIN_DB, MAX_MARGIN_DB)
        // In a quiet room, even a soft voice is far above it
        val nearVoice = min(voiceDb - VOICE_DROP_DB, room + MAX_OVER_ROOM_DB)
        voicedMs = if (db > max(overRoom, nearVoice)) voicedMs + frameMs else 0
        silentMs = if (voicedMs >= SUSTAINED_MS) 0 else silentMs + frameMs
    }

    private fun learn(db: Double): Float {
        // Microphones can start with silence, which would make any room seem loud
        if (db <= SILENT_DB) return 0f
        if (skippedMs < SKIP_MS) {
            skippedMs += frameMs
            return 0f
        }
        firstFrames += db
        // One of the quietest, as the user may be speaking already
        if (firstFrames.size * frameMs >= LEARN_MS) roomDb = firstFrames.sorted()[firstFrames.size / 10]
        return 0f
    }

    /** Chosen by simulating speech in a quiet room, and over chatter, traffic, clattering dishes and a fan. */
    private companion object {
        const val SILENT_DB = -85.0
        const val SKIP_MS = 90
        const val LEARN_MS = 300
        const val ADAPT_MS = 3_000.0
        /** How many times faster it adapts to a room that gets quieter. */
        const val FALL = 5
        const val MIN_MARGIN_DB = 6.0
        const val STRAY_MARGIN = 2.0
        const val MAX_STRAY_DB = 12.0
        const val SPEAKING_MS = 480
        const val RISE_DB_PER_SECOND = 1.0
        const val RANGE_DB = 35.0
        const val SUSTAINED_MS = 90
        const val MAX_MARGIN_DB = 9.0
        /** The user is silent when it's this much quieter than their voice. */
        const val VOICE_DROP_DB = 15.0
        const val MAX_OVER_ROOM_DB = 20.0
    }
}
