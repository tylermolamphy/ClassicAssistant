package net.molamphy.tyler.classicassistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import net.molamphy.tyler.classicassistant.ui.SettingsScreen
import net.molamphy.tyler.classicassistant.ui.theme.ClassicAssistantTheme

class MainActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_VOICE_SETTINGS = "voice_settings"

        /** Opens the settings at the voice assistant section, replacing whatever the app was showing. */
        fun voiceSettingsIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(EXTRA_VOICE_SETTINGS, true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            ClassicAssistantTheme {
                SettingsScreen(openAtVoice = intent.getBooleanExtra(EXTRA_VOICE_SETTINGS, false))
            }
        }
    }
}
