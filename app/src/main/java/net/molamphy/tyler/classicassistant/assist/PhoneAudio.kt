package net.molamphy.tyler.classicassistant.assist

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * The phone's own microphone and speaker. The assistant always uses these, even when Bluetooth
 * or wired audio is connected, so that it works the same wherever the phone is.
 */
internal object PhoneAudio {
    fun microphone(context: Context): AudioDeviceInfo? =
        devices(context, AudioManager.GET_DEVICES_INPUTS, AudioDeviceInfo.TYPE_BUILTIN_MIC)
            // Phones can list a second one next to the camera
            .minByOrNull { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && it.address == "back") 1 else 0 }

    fun speaker(context: Context): AudioDeviceInfo? =
        devices(context, AudioManager.GET_DEVICES_OUTPUTS, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).firstOrNull()

    private fun devices(context: Context, direction: Int, type: Int): List<AudioDeviceInfo> =
        context.getSystemService(AudioManager::class.java).getDevices(direction).filter { it.type == type }
}
