package com.tylermolamphy.classicassistant.assist

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.annotation.RawRes
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** Plays the assistant's short cues. They follow the ringer, so silent mode stays silent. */
class AssistSounds(context: Context) {
    private val context = context.applicationContext

    /** Returns when the sound has finished. Never fails: a missing cue shouldn't stop anything. */
    suspend fun play(@RawRes sound: Int) {
        withTimeoutOrNull(1_500) {
            suspendCancellableCoroutine { continuation ->
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val player: MediaPlayer? =
                    MediaPlayer.create(context, sound, attributes, AudioManager.AUDIO_SESSION_ID_GENERATE)
                if (player == null) {
                    continuation.resume(Unit)
                    return@suspendCancellableCoroutine
                }
                fun finish() {
                    player.release()
                    if (continuation.isActive) continuation.resume(Unit)
                }
                player.setOnCompletionListener { finish() }
                player.setOnErrorListener { _, _, _ -> finish(); true }
                continuation.invokeOnCancellation { player.release() }
                player.start()
            }
        }
    }
}
