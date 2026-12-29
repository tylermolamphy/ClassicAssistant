package net.molamphy.tyler.classicassistant.assist

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

interface VoiceRecorder {
    /**
     * Records until the user stops speaking or [stopRequested] returns true. Returns WAV data,
     * or null if nothing was said. Throws [IOException] if the microphone can't be used.
     */
    suspend fun record(onLevel: (Float) -> Unit, stopRequested: () -> Boolean): ByteArray?
}

/** Uses the phone's own microphone. Needs the RECORD_AUDIO permission and a visible activity. */
class MicrophoneRecorder(context: Context) : VoiceRecorder {
    private val context = context.applicationContext

    @SuppressLint("MissingPermission") // Checked by AssistViewModel before recording
    override suspend fun record(
        onLevel: (Float) -> Unit,
        stopRequested: () -> Boolean
    ): ByteArray? = withContext(Dispatchers.IO) {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuffer <= 0) throw IOException("Recording format not supported")
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, CHANNEL, ENCODING,
            maxOf(minBuffer, SAMPLE_RATE) // half a second of 16-bit audio
        )
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("Microphone unavailable")
            if (!recorder.setPreferredDevice(PhoneAudio.microphone(context))) {
                Log.w("MicrophoneRecorder", "Couldn't choose the phone's microphone")
            }
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IOException("Microphone in use")
            }
            capture(recorder, onLevel, stopRequested)
        } catch (e: CancellationException) {
            // It is an IllegalStateException too, but nothing is wrong with the microphone
            throw e
        } catch (e: IllegalStateException) {
            throw IOException("Microphone unavailable", e)
        } finally {
            recorder.release()
        }
    }

    private suspend fun capture(
        recorder: AudioRecord,
        onLevel: (Float) -> Unit,
        stopRequested: () -> Boolean
    ): ByteArray? = withContext(Dispatchers.IO) {
        val frame = ShortArray(SAMPLE_RATE * FRAME_MS / 1000)
        val detector = SilenceDetector(FRAME_MS)
        val pcm = ByteArrayOutputStream()
        while (true) {
            ensureActive()
            val count = recorder.read(frame, 0, frame.size)
            if (count <= 0) throw IOException("Microphone stopped (error $count)")
            val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) bytes.putShort(frame[i])
            pcm.write(bytes.array())

            val state = detector.process(frame, count)
            onLevel(detector.level)
            if (state == SilenceDetector.State.NO_SPEECH) return@withContext null
            if (state == SilenceDetector.State.FINISHED || stopRequested()) break
        }
        // A tap to finish counts as speech even if it was too quiet to detect
        if (detector.heardSpeech || stopRequested()) wavOf(pcm.toByteArray(), SAMPLE_RATE) else null
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_MS = 30
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}

/** Wraps 16-bit mono [pcm] in a WAV header. */
internal fun wavOf(pcm: ByteArray, sampleRate: Int): ByteArray {
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
    header.put("fmt ".toByteArray()).putInt(16)
        .putShort(1) // PCM
        .putShort(1) // mono
        .putInt(sampleRate)
        .putInt(sampleRate * 2) // bytes per second
        .putShort(2) // bytes per sample
        .putShort(16) // bits per sample
    header.put("data".toByteArray()).putInt(pcm.size)
    return header.array() + pcm
}
