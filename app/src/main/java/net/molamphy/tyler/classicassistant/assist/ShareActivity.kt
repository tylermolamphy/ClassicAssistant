package net.molamphy.tyler.classicassistant.assist

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.provider.CalendarContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import net.molamphy.tyler.classicassistant.MainActivity
import net.molamphy.tyler.classicassistant.ui.theme.ClassicAssistantTheme

/** Adds text shared from another app to the calendar, and briefly shows what was added over that app. */
class ShareActivity : ComponentActivity() {

    private val viewModel: ShareViewModel by viewModels()
    private var panelVisible by mutableStateOf(true)

    /** Without access the text is still kept, and the panel says what to do. */
    private val askForCalendar =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { viewModel.start(sharedText()) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (viewModel.isHandledElsewhere) {
            finishAndRemoveTask()
            return
        }
        if (hasCalendarPermission() || sharedText().isBlank()) {
            viewModel.start(sharedText())
        } else if (savedInstanceState == null) {
            // If the screen is recreated while asking, the answer still arrives
            askForCalendar.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
        }
        setContent {
            ClassicAssistantTheme {
                val state by viewModel.state.collectAsState()
                // Going back from a question means no
                BackHandler { if (!viewModel.answer(add = false)) slideAway() }
                AssistPanel(
                    visible = panelVisible,
                    state = state,
                    level = SILENT,
                    onFinishSpeaking = {},
                    onUndo = viewModel::undo,
                    onUndoAll = viewModel::undoAll,
                    onEdit = ::openEvent,
                    onAddToCalendar = viewModel::addToCalendar,
                    onAnswer = { viewModel.answer(it) },
                    onRetry = {},
                    onOpenSettings = { open(MainActivity.voiceSettingsIntent(this)) },
                    onClose = ::slideAway,
                    onHidden = ::finishAndRemoveTask,
                    editLabel = "Open in Google Calendar"
                )
            }
        }
    }

    /** If an event overlaps with others, volume up adds it anyway and volume down doesn't. */
    private val volumeKeys = VolumeKeys(
        view = { window.decorView },
        onUp = { panelVisible && viewModel.answer(add = true) },
        onDown = { panelVisible && viewModel.answer(add = false) }
    )

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        volumeKeys.onKeyDown(keyCode) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        volumeKeys.onKeyUp(keyCode) || super.onKeyUp(keyCode, event)

    /** Apps may share styled text, which getStringExtra would ignore. */
    private fun sharedText(): String =
        intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty().take(MAX_TEXT_LENGTH)

    /** Closes the screen once the panel has slid out. */
    private fun slideAway() {
        panelVisible = false
    }

    private fun openEvent(ref: SavedRef) {
        if (ref !is SavedRef.Event) return
        val view = Intent(Intent.ACTION_VIEW)
            .setData(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, ref.eventId))
        // Any other calendar app will do if Google's isn't installed
        open(Intent(view).setPackage(GOOGLE_CALENDAR), view)
    }

    /** Opens the first of [intents] that works. */
    private fun open(vararg intents: Intent) {
        for (intent in intents) {
            try {
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                break
            } catch (_: ActivityNotFoundException) {
                // Try the next one
            }
        }
        finishAndRemoveTask()
    }

    private companion object {
        const val GOOGLE_CALENDAR = "com.google.android.calendar"
        const val MAX_TEXT_LENGTH = 10_000
        val SILENT = MutableStateFlow(0f)
    }
}
