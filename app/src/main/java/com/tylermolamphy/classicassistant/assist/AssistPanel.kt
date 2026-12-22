package com.tylermolamphy.classicassistant.assist

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private const val SAVED_VISIBLE_MS = 3_000L
/** Extra reading time for each further item. */
private const val EXTRA_ITEM_VISIBLE_MS = 1_500L
private const val MESSAGE_VISIBLE_MS = 3_000L
private const val ACTION_VISIBLE_MS = 8_000L

private const val RESIZE_MS = 500

/** Room under the buttons for the toast the Clock app shows when an alarm is set, which can take two lines. */
private val ALARM_TOAST_CLEARANCE = 96.dp
private const val LISTENING_DESCRIPTION = "Listening. Tap or press volume up when you're done. Volume down cancels."

/** A result with one item: heading, title, time and buttons. */
private val RESULT_HEIGHT = 160.dp

/**
 * The assistant's bottom panel, which slides in, and out again once [visible] is false, followed
 * by [onHidden]. What's behind it isn't dimmed. Touches there do nothing: the window takes them, so a
 * stray tap can't lose a recording or reach another app.
 */
@Composable
fun AssistPanel(
    visible: Boolean,
    state: AssistState,
    level: StateFlow<Float>,
    onFinishSpeaking: () -> Unit,
    onUndo: (SavedRef) -> Unit,
    onUndoAll: () -> Unit,
    onEdit: (SavedRef) -> Unit,
    onAddToCalendar: (Rejected) -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit,
    onHidden: () -> Unit,
    /** What the button that opens a single added item says. */
    editLabel: String = "Edit"
) {
    // Don't slide in again after a rotation
    var wasShown by rememberSaveable { mutableStateOf(false) }
    val shown = remember { MutableTransitionState(wasShown) }
    shown.targetState = visible
    LaunchedEffect(visible, shown.isIdle, shown.currentState) {
        if (shown.currentState) wasShown = true
        if (!visible && shown.isIdle && !shown.currentState) onHidden()
    }

    // Touching the panel keeps it open until the user closes it
    var keepOpen by remember(state::class) { mutableStateOf(false) }
    // Shown only once the finger is lifted. It moves the other buttons, and one that moves away
    // from under the finger ignores the tap.
    var showDone by remember(state::class) { mutableStateOf(false) }
    AutoClose(state, keepOpen, onClose)

    val haptics = LocalHapticFeedback.current
    LaunchedEffect(state::class) {
        if (state is AssistState.Listening || state is AssistState.Saved) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("assistScreen"),
        contentAlignment = Alignment.BottomCenter
    ) {
        AnimatedVisibility(
            visibleState = shown,
            enter = slideInVertically(tween(300)) { it },
            exit = slideOutVertically(tween(200, easing = FastOutLinearInEasing)) { it }
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                tonalElevation = 3.dp,
                // Sets it apart from an app of the same colour
                shadowElevation = 8.dp,
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .testTag("assistPanel")
                    .pointerInput(state::class) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            keepOpen = true
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                            } while (event.changes.any { it.pressed })
                            showDone = true
                        }
                    }
                    .clickable(remember { MutableInteractionSource() }, indication = null) {
                        if (state is AssistState.Listening) onFinishSpeaking()
                    }
            ) {
                AnimatedContent(
                    targetState = state,
                    // Getting ready and listening are one screen, so that it isn't faded out and in again
                    contentKey = { if (it == AssistState.Starting) AssistState.Listening::class else it::class },
                    transitionSpec = {
                        // Takes the new size at once, as the modifier below is what animates it
                        fadeIn(tween(250, delayMillis = 100)) togetherWith fadeOut(tween(100)) using
                            SizeTransform(clip = false) { _, _ -> snap() }
                    },
                    contentAlignment = Alignment.TopCenter,
                    label = "assist",
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(24.dp)
                        // Every change of size, whatever it's from, slides the panel up or down
                        .animateContentSize(tween(RESIZE_MS))
                ) { current ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        when (current) {
                            AssistState.Starting -> ListeningContent(level, isListening = false)
                            AssistState.Listening -> ListeningContent(level, isListening = true)
                            is AssistState.Thinking -> ThinkingContent(current)
                            is AssistState.Saved -> SavedContent(
                                current, showDone, onUndo, onUndoAll, onEdit, onAddToCalendar, onRetry, onOpenSettings, onClose, editLabel
                            )
                            is AssistState.Message -> {
                                Title(current.title)
                                current.detail?.let { Detail(it) }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (current.canRetry) TextButton(onClick = onRetry) { Text("Try again") }
                                    if (current.needsSettings) {
                                        TextButton(onClick = onOpenSettings) { Text("Open settings") }
                                    }
                                    TextButton(onClick = onClose) { Text("Close") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AutoClose(state: AssistState, keepOpen: Boolean, onClose: () -> Unit) {
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(state, keepOpen) {
        val visibleMs = when {
            keepOpen -> null
            state is AssistState.Saved -> when {
                state.items.any { it.status == SavedRow.Status.REMOVING } -> null
                state.unsaved?.reason != null || state.rejected.isNotEmpty() -> ACTION_VISIBLE_MS
                else -> SAVED_VISIBLE_MS + (state.items.size - 1) * EXTRA_ITEM_VISIBLE_MS
            }
            state is AssistState.Message ->
                if (state.needsSettings || state.canRetry) ACTION_VISIBLE_MS else MESSAGE_VISIBLE_MS
            else -> null
        } ?: return@LaunchedEffect
        // Honours the system's "time to take action" accessibility setting
        delay(
            accessibility?.calculateRecommendedTimeoutMillis(
                visibleMs, containsText = true, containsControls = true
            ) ?: visibleMs
        )
        onClose()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SavedContent(
    state: AssistState.Saved,
    showDone: Boolean,
    onUndo: (SavedRef) -> Unit,
    onUndoAll: () -> Unit,
    onEdit: (SavedRef) -> Unit,
    onAddToCalendar: (Rejected) -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit,
    editLabel: String
) {
    val single = state.items.singleOrNull()
    if (state.items.isNotEmpty()) {
        Text(
            text = savedHeading(state.items),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            textAlign = TextAlign.Center
        )
    }
    if (single != null) {
        val details = single.details(showDestination = false)
        val title = single.saved.item.title
        // The heading already says that it's a timer or an alarm
        Title(title.ifBlank { details.orEmpty() })
        if (title.isNotBlank()) details?.let { Detail(it) }
        single.error?.let { ErrorText(it) }
    } else if (state.items.isNotEmpty()) {
        // The list scrolls so the buttons below it always stay reachable
        Column(
            modifier = Modifier
                .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.5f).dp)
                .verticalScroll(rememberScrollState())
                .testTag("savedItems")
        ) {
            val sameDestination = state.items.distinctBy { it.saved.destination }.size == 1
            state.items.forEachIndexed { index, row ->
                if (index > 0) HorizontalDivider()
                SavedItemRow(row, showDestination = !sameDestination, onUndo, onEdit)
            }
        }
    }
    state.unsaved?.let { unsaved ->
        val what = if (unsaved.count == 1) "1 more item" else "${unsaved.count} more items"
        Detail(
            if (unsaved.reason == null) "$what will be added when the connection works again."
            else "$what kept, but not added yet. ${unsaved.reason}"
        )
    }
    state.rejected.forEach { RejectedItem(it, onAddToCalendar) }
    val undoable = state.items.filter { it.saved.ref !is SavedRef.Clock }
    val canUndo = undoable.any { it.status == SavedRow.Status.ADDED }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        if (single != null && single.saved.ref is SavedRef.Clock) {
            TextButton(onClick = { onEdit(single.saved.ref) }) { Text("Open Clock") }
        } else if (single != null) {
            TextButton(
                onClick = { onUndo(single.saved.ref) },
                enabled = canUndo
            ) { Text(single.undoLabel()) }
            TextButton(onClick = { onEdit(single.saved.ref) }, enabled = canUndo) { Text(editLabel) }
        }
        if (single == null && undoable.isNotEmpty() || state.unsaved != null) {
            TextButton(onClick = onUndoAll, enabled = canUndo || state.unsaved != null) { Text("Undo all") }
        }
        if (state.unsaved?.reason != null) {
            TextButton(onClick = onOpenSettings) { Text("Open settings") }
        }
        if (state.items.isEmpty() && state.rejected.isNotEmpty()) {
            TextButton(onClick = onRetry) { Text("Try again") }
        }
        if (showDone) TextButton(onClick = onClose) { Text("Done") }
    }
    // The Clock app says when an alarm will ring in a toast, which would cover the buttons
    if (state.items.any { (it.saved.ref as? SavedRef.Clock)?.isTimer == false }) {
        Spacer(Modifier.height(ALARM_TOAST_CLEARANCE).testTag("alarmToastClearance"))
    }
}

/** A timer or alarm that couldn't be set, and why. */
@Composable
private fun RejectedItem(rejected: Rejected, onAddToCalendar: (Rejected) -> Unit) {
    val item = rejected.item
    val time = item.describeWhen(DateFormat.is24HourFormat(LocalContext.current))
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = item.notSetTitle(),
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center
        )
        listOfNotNull(item.title.ifBlank { null }, time).joinToString(" · ").ifEmpty { null }?.let { Detail(it) }
        ErrorText(rejected.reason, TextAlign.Center)
        val canBeEvent = item.type == SpokenItem.Type.ALARM && item.repeatDays.isEmpty() &&
            item.date != null && item.startTime != null
        if (canBeEvent) TextButton(onClick = { onAddToCalendar(rejected) }) { Text("Add to calendar") }
    }
}

internal fun SpokenItem.notSetTitle(): String =
    if (type == SpokenItem.Type.TIMER) "Timer not started" else "Alarm not set"

@Composable
private fun SavedItemRow(
    row: SavedRow,
    showDestination: Boolean,
    onUndo: (SavedRef) -> Unit,
    onEdit: (SavedRef) -> Unit
) {
    val title = row.saved.item.run { title.ifBlank { if (type == SpokenItem.Type.TIMER) "Timer" else "Alarm" } }
    val isClock = row.saved.ref is SavedRef.Clock
    val canUndo = row.status == SavedRow.Status.ADDED
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                textDecoration = if (row.status == SavedRow.Status.REMOVED) TextDecoration.LineThrough else null,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            row.details(showDestination)?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            row.error?.let { ErrorText(it) }
        }
        if (!isClock) {
            TextButton(
                onClick = { onUndo(row.saved.ref) },
                enabled = canUndo,
                modifier = Modifier.semantics { contentDescription = "${row.undoLabel()} $title" }
            ) { Text(row.undoLabel()) }
        }
        if (canUndo) {
            val label = if (isClock) "Open Clock" else "Edit"
            TextButton(
                onClick = { onEdit(row.saved.ref) },
                modifier = Modifier.semantics { contentDescription = if (isClock) "$label for $title" else "$label $title" }
            ) { Text(label) }
        }
    }
}

private fun savedHeading(items: List<SavedRow>): String {
    val type = items.map { it.saved.item.type }.distinct().singleOrNull()
    if (type == SpokenItem.Type.TIMER) return if (items.size == 1) "Timer started" else "${items.size} timers started"
    if (type == SpokenItem.Type.ALARM) return if (items.size == 1) "Alarm set" else "${items.size} alarms set"
    val noun = when (type) {
        SpokenItem.Type.EVENT -> "event"
        SpokenItem.Type.TASK -> "task"
        else -> "item"
    }
    val what = if (items.size == 1) noun.replaceFirstChar(Char::uppercase) else "${items.size} ${noun}s"
    val destination = items.map { it.saved.destination }.distinct().singleOrNull()
    return if (destination != null) "$what added to $destination" else "$what added"
}

private fun SavedRow.undoLabel(): String = when (status) {
    SavedRow.Status.ADDED -> "Undo"
    SavedRow.Status.REMOVING -> "Removing…"
    SavedRow.Status.REMOVED -> "Removed"
}

@Composable
private fun SavedRow.details(showDestination: Boolean): String? {
    val item = saved.item
    val time = item.describeWhen(DateFormat.is24HourFormat(LocalContext.current))
    return listOfNotNull(
        if (time != null && item.type == SpokenItem.Type.TASK) "Due $time" else time,
        item.location.ifBlank { null },
        saved.destination.takeIf { showDestination }
    ).joinToString(" · ").ifEmpty { null }
}

@Composable
private fun ErrorText(text: String, textAlign: TextAlign = TextAlign.Start) = Text(
    text = text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.error,
    textAlign = textAlign
)

@Composable
private fun Title(text: String) = Text(
    text = text,
    style = MaterialTheme.typography.headlineSmall,
    textAlign = TextAlign.Center,
    maxLines = 4,
    overflow = TextOverflow.Ellipsis
)

@Composable
private fun Detail(text: String) = Text(
    text = text,
    style = MaterialTheme.typography.bodyLarge,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign = TextAlign.Center
)

/** The text appears once the microphone is on. Until then its space is kept free. */
@Composable
private fun ListeningContent(level: StateFlow<Float>, isListening: Boolean) {
    // Only the orb shows. Screen readers are told what to do once the microphone is on.
    ListeningOrb(
        level,
        Modifier.clearAndSetSemantics {
            testTag = "listeningOrb"
            if (isListening) contentDescription = LISTENING_DESCRIPTION
        }
    )
}

/** Breathes gently and grows with the user's voice. */
@Composable
private fun ListeningOrb(level: StateFlow<Float>, modifier: Modifier = Modifier) {
    val loudness by level.collectAsState()
    val voice by animateFloatAsState(loudness, tween(90), label = "voice")
    val breath by rememberInfiniteTransition(label = "breath").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_100), RepeatMode.Reverse),
        label = "breath"
    )
    val colors = listOf(
        MaterialTheme.colorScheme.tertiary.copy(alpha = 0.22f),
        MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f),
        MaterialTheme.colorScheme.primary
    )
    Canvas(modifier.size(144.dp)) {
        val full = size.minDimension / 2
        drawCircle(colors[0], full * (0.50f + 0.06f * breath + 0.44f * voice))
        drawCircle(colors[1], full * (0.42f + 0.04f * breath + 0.28f * voice))
        drawCircle(colors[2], full * (0.32f + 0.02f * breath + 0.10f * voice))
    }
}

/**
 * A wave while the recording is being sent, then a stream of digits while waiting for replies. With
 * the digits it grows to about the size of a result, so that there's already room for the reply.
 */
@Composable
private fun ThinkingContent(state: AssistState.Thinking) {
    // Animated so that the wave can be seen even if sending takes no time
    val sent by animateFloatAsState(state.sent, tween(400), label = "sent")
    val waiting = sent >= 1f
    Column(
        modifier = Modifier.heightIn(min = if (waiting) RESULT_HEIGHT else 0.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Crossfade(waiting, label = "stage") { if (it) ReplyStream() else SendingWave { sent } }
        AnimatedVisibility(
            visible = state.transcript != null,
            enter = fadeIn(tween(300)),
            exit = ExitTransition.None
        ) { Title("“${state.transcript.orEmpty()}”") }
    }
}

private val StageModifier = Modifier.widthIn(max = 280.dp).fillMaxWidth().height(96.dp)

/** A wave travelling left to right, which is filled in up to the share that was [sent]. */
@Composable
private fun SendingWave(sent: () -> Float) {
    val phase by rememberInfiniteTransition(label = "wave").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "phase"
    )
    val primary = MaterialTheme.colorScheme.primary
    val path = remember { Path() }
    Canvas(StageModifier.clearAndSetSemantics { testTag = "sendingWave"; contentDescription = "Sending" }) {
        val stroke = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val length = size.width - stroke.width
        path.rewind()
        for (step in 0..WAVE_STEPS) {
            val along = step / WAVE_STEPS.toFloat()
            // Flat at both ends
            val height = size.height * 0.3f * sin(PI.toFloat() * along)
            val x = stroke.width / 2 + length * along
            val y = center.y + height * sin(2 * PI.toFloat() * (WAVES * along - phase))
            if (step == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, primary.copy(alpha = 0.25f), style = stroke)
        clipRect(right = size.width * sent()) { drawPath(path, primary, style = stroke) }
    }
}

/** Ones and zeros flowing right to left. */
@Composable
private fun ReplyStream() {
    val phase by rememberInfiniteTransition(label = "stream").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(4_000, easing = LinearEasing)),
        label = "phase"
    )
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.titleLarge.copy(
        fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold
    )
    val digits = remember(measurer, style) { listOf("0", "1").map { measurer.measure(it, style) } }
    val colors = listOf(
        MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.tertiary
    )
    Canvas(StageModifier.clearAndSetSemantics { testTag = "replyStream"; contentDescription = "Thinking" }) {
        val cell = digits[0].size.width * 1.5f
        val rowHeight = size.height / STREAM_ROWS.size
        STREAM_ROWS.forEachIndexed { index, row ->
            // Each row moves a whole number of its lengths, so the animation repeats without a jump
            val shift = phase * row.length * (if (index == 1) 2 else 1)
            val first = shift.toInt()
            for (column in first..first + (size.width / cell).toInt() + 1) {
                val x = (column - shift) * cell
                val digit = digits[row[column % row.length].digitToInt()]
                val middle = (x + digit.size.width / 2) / size.width
                // Fades in on the right and out on the left
                val alpha = (minOf(middle, 1 - middle) * 5).coerceIn(0f, 1f)
                drawText(digit, colors[index], Offset(x, rowHeight * (index + 0.5f) - digit.size.height / 2), alpha)
            }
        }
    }
}

private const val WAVES = 4
private const val WAVE_STEPS = 120
private val STREAM_ROWS = listOf("0110100110010111", "1011001011010010", "0100111010110001")
