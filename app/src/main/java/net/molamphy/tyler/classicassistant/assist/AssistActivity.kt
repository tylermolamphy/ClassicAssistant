package net.molamphy.tyler.classicassistant.assist

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.molamphy.tyler.classicassistant.MainActivity
import net.molamphy.tyler.classicassistant.ui.theme.ClassicAssistantTheme

/**
 * Opened by the system when the user invokes their digital assistant (e.g. holds the power
 * button) and this app holds the assistant role. Also shown over the lock screen, so it must
 * never display existing events or tasks.
 */
class AssistActivity : ComponentActivity() {

    private val viewModel: AssistViewModel by viewModels()
    private var closeJob: Job? = null
    private var startOnResume = false
    private var panelVisible by mutableStateOf(true)
    /** Whether existing events may be shown. */
    private var isUnlocked by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        enableEdgeToEdge()
        startOnResume = savedInstanceState == null
        setContent {
            ClassicAssistantTheme {
                val state by viewModel.state.collectAsState()
                BackHandler {
                    // Going back from a question means no
                    if (!viewModel.answer(add = false)) {
                        viewModel.leave()
                        slideAway()
                    }
                }
                AssistPanel(
                    visible = panelVisible,
                    state = state,
                    level = viewModel.level,
                    onFinishSpeaking = viewModel::finishSpeaking,
                    onUndo = viewModel::undo,
                    onUndoAll = viewModel::undoAll,
                    onEdit = ::edit,
                    onAddToCalendar = viewModel::addToCalendar,
                    onAnswer = { viewModel.answer(it) },
                    onRetry = viewModel::retry,
                    onOpenSettings = { openUnlocked(MainActivity.voiceSettingsIntent(this)) },
                    onClose = ::slideAway,
                    onHidden = ::close,
                    showExistingEvents = isUnlocked
                )
            }
        }
    }

    /** Invoked again while open: listen again unless busy. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startOnResume = true
        panelVisible = true
    }

    override fun onStart() {
        super.onStart()
        closeJob?.cancel()
    }

    override fun onResume() {
        super.onResume()
        isUnlocked = !getSystemService(KeyguardManager::class.java).isKeyguardLocked
        // The microphone only works once the activity is in front
        if (startOnResume) {
            startOnResume = false
            viewModel.start()
        }
    }

    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        // Turning the screen on over the lock screen can briefly stop the activity, so wait a moment
        closeJob = lifecycleScope.launch {
            delay(500)
            close()
        }
    }

    /**
     * While listening, volume up finishes and volume down cancels. If that went wrong, volume up tries
     * again and volume down closes. If an event overlaps with others, volume up adds it anyway and volume
     * down doesn't. At other times the buttons work as usual.
     */
    private val volumeKeys = VolumeKeys(
        view = { window.decorView },
        onUp = {
            viewModel.finishListening() || panelVisible && viewModel.answer(add = true) ||
                offersRetry().also { if (it) viewModel.retry() }
        },
        onDown = {
            panelVisible && viewModel.answer(add = false) ||
                (viewModel.cancelListening() || offersRetry()).also { if (it) slideAway() }
        }
    )

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        volumeKeys.onKeyDown(keyCode) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        volumeKeys.onKeyUp(keyCode) || super.onKeyUp(keyCode, event)

    private fun offersRetry(): Boolean =
        panelVisible && (viewModel.state.value as? AssistState.Message)?.canRetry == true

    /** Closes the screen once the panel has slid out. */
    private fun slideAway() {
        panelVisible = false
    }

    private fun close() = finishAndRemoveTask()

    private fun edit(ref: SavedRef) {
        when (ref) {
            is SavedRef.Event -> {
                val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, ref.eventId)
                openUnlocked(Intent(Intent.ACTION_EDIT).setData(uri), Intent(Intent.ACTION_VIEW).setData(uri))
            }
            is SavedRef.Clock -> openUnlocked(
                // Not every Clock app can open its timers
                Intent(if (ref.isTimer) AlarmClock.ACTION_SHOW_TIMERS else AlarmClock.ACTION_SHOW_ALARMS),
                Intent(AlarmClock.ACTION_SHOW_ALARMS)
            )
            is SavedRef.Task -> openUnlocked(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://ticktick.com/webapp/#p/${ref.projectId}/tasks/${ref.taskId}")
                )
            )
        }
    }

    /** Asks for the lock screen to be dismissed, then opens the first of [intents] that works. */
    private fun openUnlocked(vararg intents: Intent) {
        val open = {
            for (intent in intents) {
                try {
                    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    break
                } catch (_: ActivityNotFoundException) {
                    // Try the next one
                }
            }
            close()
        }
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (!keyguard.isKeyguardLocked) {
            open()
            return
        }
        keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() {
                open()
            }
        })
    }

    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
