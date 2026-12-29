package net.molamphy.tyler.classicassistant

import android.media.AudioDeviceInfo
import net.molamphy.tyler.classicassistant.assist.SpeakerMusic
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerMusicTest {

    private val speaker = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    private val external = listOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET
    )

    @Test
    fun `media routed to the speaker is paused`() {
        assertTrue(SpeakerMusic.isOnlySpeaker(listOf(speaker)))
    }

    @Test
    fun `media routed elsewhere or to an unknown place keeps playing`() {
        external.forEach {
            assertFalse("type $it", SpeakerMusic.isOnlySpeaker(listOf(it)))
            assertFalse("type $it", SpeakerMusic.isOnlySpeaker(listOf(speaker, it)))
        }
        assertFalse(SpeakerMusic.isOnlySpeaker(emptyList()))
    }

    @Test
    fun `before Android 13, connected external audio means media isn't on the speaker`() {
        val phone = listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, speaker, AudioDeviceInfo.TYPE_TELEPHONY)
        assertTrue(SpeakerMusic.hasNoExternal(phone))
        external.forEach { assertFalse("type $it", SpeakerMusic.hasNoExternal(phone + it)) }
    }
}
