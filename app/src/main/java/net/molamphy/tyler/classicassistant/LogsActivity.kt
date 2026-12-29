package net.molamphy.tyler.classicassistant

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import net.molamphy.tyler.classicassistant.ui.LogsScreen
import net.molamphy.tyler.classicassistant.ui.theme.ClassicAssistantTheme

/** What was heard and shared lately, opened from the settings. */
class LogsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { ClassicAssistantTheme { LogsScreen(onBack = ::finish) } }
    }
}
