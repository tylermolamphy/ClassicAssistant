package net.molamphy.tyler.classicassistant.assist

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private const val SAVED_VISIBLE_MS = 3_000L
/** Extra reading time for each further item. */
private const val EXTRA_ITEM_VISIBLE_MS = 1_500L
private const val MESSAGE_VISIBLE_MS = 3_000L
private const val ACTION_VISIBLE_MS = 8_000L
/** After this a notification asks instead. */
private const val QUESTION_VISIBLE_MS = 30_000L

private const val RESIZE_MS = 500

/** Room under the buttons for the toast the Clock app shows when an alarm is set, which can take two lines. */
private val ALARM_TOAST_CLEARANCE = 96.dp
private const val LISTENING_DESCRIPTION = "Listening. Tap or press volume up when you're done. Volume down cancels."

/** While listening, sending and waiting, the panel is only as tall as this and some padding. */
private val COMPACT_HEIGHT = 64.dp
private val AssistState.isCompact
    get() = this == AssistState.Starting || this == AssistState.Listening || this is AssistState.Thinking

/** How long the dots take to gather at the left, and then at least to flow to the right. */
private const val GATHER_MS = 400
private const val FLOW_MS = 800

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
    /** Whether to add the event that is asked about. */
    onAnswer: (Boolean) -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit,
    onHidden: () -> Unit,
    /** Whether the titles of events that were already there may be shown, which they mustn't on the lock screen. */
    showExistingEvents: Boolean = true,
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
        if (state is AssistState.Listening || state is AssistState.Asking || state is AssistState.Saved) {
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
                    // Listening and sending are one screen, so that the dots can move from one to the other
                    contentKey = { if (it.isCompact) AssistState.Listening::class else it::class },
                    transitionSpec = {
                        // Takes the new size at once, as the modifier below is what animates it
                        fadeIn(tween(250, delayMillis = 100)) togetherWith fadeOut(tween(100)) using
                            SizeTransform(clip = false) { _, _ -> snap() }
                    },
                    contentAlignment = Alignment.TopCenter,
                    label = "assist",
                    modifier = Modifier
                        .navigationBarsPadding()
                        // Every change of size, whatever it's from, slides the panel up or down
                        .animateContentSize(tween(RESIZE_MS))
                ) { current ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = if (current.isCompact) 12.dp else 24.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        when (current) {
                            AssistState.Starting, AssistState.Listening, is AssistState.Thinking ->
                                CompactContent(level, current)
                            is AssistState.Saved -> SavedContent(
                                current, showDone, onUndo, onUndoAll, onEdit, onAddToCalendar, onRetry, onOpenSettings, onClose, editLabel
                            )
                            is AssistState.Asking -> AskingContent(current, showExistingEvents, onAnswer)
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
            state is AssistState.Asking -> QUESTION_VISIBLE_MS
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
        Title(if (title.isBlank()) details ?: AnnotatedString("") else single.saved.item.withBoldCorrections(title))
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

/** Asks whether to add an event that overlaps with others. */
@Composable
private fun AskingContent(state: AssistState.Asking, showExistingEvents: Boolean, onAnswer: (Boolean) -> Unit) {
    val item = state.question.item
    Text(
        text = if (state.count == 1) "Add anyway?" else "Add anyway? (${state.position} of ${state.count})",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        textAlign = TextAlign.Center
    )
    Title(item.withBoldCorrections(item.title))
    item.describeWhen(DateFormat.is24HourFormat(LocalContext.current))?.let { Detail(it) }
    Text(
        text = state.question.describeOverlaps(withTitles = showExistingEvents),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.error,
        textAlign = TextAlign.Center,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onAnswer(false) }) { Text("No") }
        TextButton(onClick = { onAnswer(true) }) { Text("Yes") }
    }
    Text(
        text = "Volume up: yes · Volume down: no",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center
    )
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
        listOfNotNull(item.title.ifBlank { null }?.let(item::withBoldCorrections), time?.let(::AnnotatedString))
            .joinWithDots()?.let { Detail(it) }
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
                text = row.saved.item.withBoldCorrections(title),
                style = MaterialTheme.typography.titleMedium,
                // So that corrected words stand out
                fontWeight = FontWeight.Normal,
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
private fun SavedRow.details(showDestination: Boolean): AnnotatedString? {
    val item = saved.item
    val time = item.describeWhen(DateFormat.is24HourFormat(LocalContext.current))
    return listOfNotNull(
        time?.let { AnnotatedString(if (item.type == SpokenItem.Type.TASK) "Due $it" else it) },
        item.describeSubtasks()?.let(::AnnotatedString),
        item.location.ifBlank { null }?.let(item::withBoldCorrections),
        saved.destination.takeIf { showDestination }?.let(::AnnotatedString)
    ).joinWithDots()
}

/** Null if there's nothing to join. */
private fun List<AnnotatedString>.joinWithDots(): AnnotatedString? {
    if (isEmpty()) return null
    return buildAnnotatedString {
        this@joinWithDots.forEachIndexed { index, part ->
            if (index > 0) append(" · ")
            append(part)
        }
    }
}

/** The [text], from this item, with only the words that a [WordCorrection] put there in bold. */
internal fun SpokenItem.withBoldCorrections(text: String): AnnotatedString = buildAnnotatedString {
    append(text)
    text.placesOf(corrected).forEach { addStyle(SpanStyle(fontWeight = FontWeight.Bold), it.first, it.last + 1) }
}

@Composable
private fun ErrorText(text: String, textAlign: TextAlign = TextAlign.Start) = Text(
    text = text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.error,
    textAlign = textAlign
)

@Composable
private fun Title(text: String) = Title(AnnotatedString(text))

@Composable
private fun Title(text: AnnotatedString) = Text(
    text = text,
    style = MaterialTheme.typography.headlineSmall,
    textAlign = TextAlign.Center,
    maxLines = 4,
    overflow = TextOverflow.Ellipsis
)

@Composable
private fun Detail(text: String) = Detail(AnnotatedString(text))

@Composable
private fun Detail(text: AnnotatedString) = Text(
    text = text,
    style = MaterialTheme.typography.bodyLarge,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign = TextAlign.Center
)

/**
 * Dots while listening, which flow along a wave while the recording is being sent, then a stream of
 * digits while waiting for replies. There are no dots if nothing was recorded, as for shared text.
 */
@Composable
internal fun CompactContent(level: StateFlow<Float>, state: AssistState) {
    val thinking = state as? AssistState.Thinking
    val isListening = state == AssistState.Listening
    val hasDots = remember { thinking == null }
    val gathered = remember { Animatable(if (hasDots) 0f else 1f) }
    LaunchedEffect(thinking != null) { if (thinking != null) gathered.animateTo(1f, tween(GATHER_MS)) }
    val canFlow by remember { derivedStateOf { gathered.value >= 1f } }
    // Animated so that the wave can be seen even if sending takes no time
    val sent by animateFloatAsState(
        if (canFlow) thinking?.sent ?: 0f else 0f, tween(if (hasDots) FLOW_MS else 400), label = "sent"
    )
    Crossfade(sent >= 1f, label = "stage") { waiting ->
        if (waiting) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { ReplyStream() }
        } else {
            VoiceStage(
                level,
                isListening = isListening,
                isSending = thinking != null,
                hasDots = hasDots,
                gathered = { gathered.value },
                sent = { sent },
                // Only drawings show. Screen readers are told what to do once the microphone is on.
                modifier = Modifier.fillMaxWidth().height(COMPACT_HEIGHT).clearAndSetSemantics {
                    testTag = if (thinking != null) "sendingWave" else "listeningDots"
                    if (thinking != null) contentDescription = "Sending"
                    if (isListening) contentDescription = LISTENING_DESCRIPTION
                }
            )
        }
    }
}

private val StageModifier = Modifier.widthIn(max = STAGE_WIDTH).fillMaxWidth().height(COMPACT_HEIGHT)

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
    val style = MaterialTheme.typography.titleSmall.copy(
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

private val STREAM_ROWS = listOf("0110100110010111", "1011001011010010", "0100111010110001")
