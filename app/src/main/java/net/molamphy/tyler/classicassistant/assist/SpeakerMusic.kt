package net.molamphy.tyler.classicassistant.assist

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/**
 * Pauses music and other media that plays on the phone's own speaker, where the microphone would
 * pick it up. Media on Bluetooth, wired or other external audio keeps playing.
 */
class SpeakerMusic(context: Context) {
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)

    /** Runs [block] with the media paused. Apps resume it afterwards, unless the user stopped it. */
    suspend fun <T> pausedDuring(block: suspend () -> T): T {
        if (!audio.isMusicActive || !playsOnSpeaker()) return block()
        // Asking for audio focus without allowing ducking makes other apps pause
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        audio.requestAudioFocus(focus)
        try {
            return block()
        } finally {
            audio.abandonAudioFocusRequest(focus)
        }
    }

    private fun playsOnSpeaker(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            return isOnlySpeaker(audio.getAudioDevicesForAttributes(media).map { it.type })
        }
        // Older versions don't tell where media plays, but it goes to external audio if connected
        return hasNoExternal(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type })
    }

    @SuppressLint("InlinedApi") // Device types are plain numbers that older versions never report
    internal companion object {
        private val SPEAKERS = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
        )

        private val EXTERNAL = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_AUX_LINE,
            AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_HDMI_ARC,
            AudioDeviceInfo.TYPE_HDMI_EARC,
            AudioDeviceInfo.TYPE_DOCK
        )

        /** Whether media routed to devices of these [types] plays on the phone's speaker and nowhere else. */
        fun isOnlySpeaker(types: List<Int>): Boolean = types.isNotEmpty() && types.all { it in SPEAKERS }

        /** Whether none of the connected devices' [types] would take media away from the phone's speaker. */
        fun hasNoExternal(types: List<Int>): Boolean = types.none { it in EXTERNAL }
    }
}
