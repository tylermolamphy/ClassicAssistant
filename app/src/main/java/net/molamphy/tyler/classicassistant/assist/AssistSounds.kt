package net.molamphy.tyler.classicassistant.assist

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.util.Log
import androidx.annotation.RawRes
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Plays the assistant's short cues on the phone's own speaker. They follow the ringer, so silent
 * mode stays silent.
 */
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
                // Android 8 can't choose the speaker for a MediaPlayer
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    !player.setPreferredDevice(PhoneAudio.speaker(context))
                ) {
                    Log.w("AssistSounds", "Couldn't choose the phone's speaker")
                }
                fun finish() {
                    player.release()
                    if (continuation.isActive) continuation.resume(Unit)
                }
                player.setOnCompletionListener { finish() }
                player.setOnErrorListener { _, _, _ -> finish(); true }
                continuation.invokeOnCancellation { player.release() }
                try {
                    player.start()
                } catch (e: IllegalStateException) {
                    // Already released if the screen was closed in the meantime
                    Log.w("AssistSounds", "Couldn't play a sound", e)
                    finish()
                }
            }
        }
    }
}
