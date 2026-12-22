package com.tylermolamphy.classicassistant

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.tylermolamphy.classicassistant.ui.LogsScreen
import com.tylermolamphy.classicassistant.ui.theme.ClassicAssistantTheme

/** What was heard and shared lately, opened from the settings. */
class LogsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { ClassicAssistantTheme { LogsScreen(onBack = ::finish) } }
    }
}
