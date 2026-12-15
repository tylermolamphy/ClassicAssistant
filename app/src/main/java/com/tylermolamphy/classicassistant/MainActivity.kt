package com.tylermolamphy.classicassistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.tylermolamphy.classicassistant.ui.EventConfirmationScreen
import com.tylermolamphy.classicassistant.ui.SettingsScreen
import com.tylermolamphy.classicassistant.ui.VoiceSettingsScreen
import com.tylermolamphy.classicassistant.ui.theme.ClassicAssistantTheme

private object NavRoutes {
    const val CONFIRM = "confirm"
    const val SETTINGS = "settings"
    const val VOICE = "voice"
}

class MainActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_VOICE_SETTINGS = "voice_settings"

        /** Opens the voice assistant settings, replacing whatever the app was showing. */
        fun voiceSettingsIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra(EXTRA_VOICE_SETTINGS, true)
    }

    private var sharedText by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        sharedText = extractSharedText(intent)

        setContent {
            ClassicAssistantTheme {
                AppNavigation(
                    sharedText = sharedText,
                    openVoiceSettings = intent.getBooleanExtra(EXTRA_VOICE_SETTINGS, false),
                    onFinish = { finish() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newText = extractSharedText(intent)
        if (newText != null) {
            sharedText = newText
        }
    }

    private fun extractSharedText(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            return intent.getStringExtra(Intent.EXTRA_TEXT)?.take(10_000)
        }
        return null
    }
}

@Composable
fun AppNavigation(
    sharedText: String?,
    openVoiceSettings: Boolean,
    onFinish: () -> Unit
) {
    val navController = rememberNavController()
    val startDestination = if (sharedText != null) NavRoutes.CONFIRM else NavRoutes.SETTINGS

    // Saved so that rotating after going back doesn't open it again
    var voiceSettingsPending by rememberSaveable { mutableStateOf(openVoiceSettings) }
    LaunchedEffect(Unit) {
        if (voiceSettingsPending) {
            voiceSettingsPending = false
            navController.navigate(NavRoutes.VOICE)
        }
    }

    NavHost(navController = navController, startDestination = startDestination) {
        composable(NavRoutes.SETTINGS) {
            SettingsScreen(onOpenVoiceSettings = {
                navController.navigate(NavRoutes.VOICE) { launchSingleTop = true }
            })
        }
        composable(NavRoutes.VOICE) {
            VoiceSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(NavRoutes.CONFIRM) {
            EventConfirmationScreen(
                sharedText = sharedText ?: "",
                onDismiss = onFinish
            )
        }
    }
}
