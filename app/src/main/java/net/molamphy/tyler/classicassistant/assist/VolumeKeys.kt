package net.molamphy.tyler.classicassistant.assist

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View

/**
 * Lets the volume buttons work the panel, so that it can be used with gloves. [onUp] and [onDown]
 * return whether there was something for them to do. If so the volume doesn't change, and a vibration
 * confirms it.
 */
class VolumeKeys(private val view: () -> View, private val onUp: () -> Boolean, private val onDown: () -> Boolean) {
    /** Buttons that did something, which mustn't change the volume when they're let go. */
    private val held = mutableSetOf<Int>()

    /** Returns false if the button should work as usual. */
    fun onKeyDown(keyCode: Int): Boolean {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        // Held down, it repeats
        if (keyCode in held) return true
        if (!(if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) onUp() else onDown())) return false
        held += keyCode
        // Felt through gloves
        view().performHapticFeedback(
            when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> HapticFeedbackConstants.VIRTUAL_KEY
                keyCode == KeyEvent.KEYCODE_VOLUME_UP -> HapticFeedbackConstants.CONFIRM
                else -> HapticFeedbackConstants.REJECT
            }
        )
        return true
    }

    /** Returns false if the button should work as usual. */
    fun onKeyUp(keyCode: Int): Boolean = held.remove(keyCode)
}
