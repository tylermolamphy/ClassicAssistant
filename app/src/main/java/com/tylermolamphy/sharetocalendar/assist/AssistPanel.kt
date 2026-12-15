package com.tylermolamphy.sharetocalendar.assist

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private const val SAVED_VISIBLE_MS = 3_000L
private const val MESSAGE_VISIBLE_MS = 3_000L
private const val ACTION_VISIBLE_MS = 8_000L

/** The assistant's bottom panel. Tapping outside it closes the screen. */
@Composable
fun AssistPanel(
    state: AssistState,
    level: StateFlow<Float>,
    onFinishSpeaking: () -> Unit,
    onUndo: (SavedRef) -> Unit,
    onEdit: (SavedRef) -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit
) {
    // Touching the panel keeps it open until the user closes it
    var keepOpen by remember(state) { mutableStateOf(false) }
    AutoClose(state, keepOpen, onClose)

    val haptics = LocalHapticFeedback.current
    LaunchedEffect(state) {
        if (state is AssistState.Listening || state is AssistState.Saved) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.4f))
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClose),
        contentAlignment = Alignment.BottomCenter
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            tonalElevation = 3.dp,
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .testTag("assistPanel")
                .pointerInput(state) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        keepOpen = true
                    }
                }
                // Taps on the panel itself must not reach the scrim
                .clickable(remember { MutableInteractionSource() }, indication = null) {
                    if (state is AssistState.Listening) onFinishSpeaking()
                }
        ) {
            AnimatedContent(
                targetState = state,
                contentKey = { it::class },
                label = "assist",
                modifier = Modifier
                    .navigationBarsPadding()
                    .padding(24.dp)
            ) { current ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    when (current) {
                        AssistState.Starting, AssistState.Listening -> {
                            ListeningOrb(level)
                            Title("Listening…")
                            Detail("Tap when you're done")
                        }
                        is AssistState.Thinking -> {
                            ThinkingOrb()
                            Title(current.transcript?.let { "“$it”" } ?: "Thinking…")
                        }
                        is AssistState.Saved -> SavedContent(
                            current.result, keepOpen, onUndo, onEdit, onClose
                        )
                        AssistState.Undoing -> {
                            ThinkingOrb()
                            Title("Removing…")
                        }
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

@Composable
private fun AutoClose(state: AssistState, keepOpen: Boolean, onClose: () -> Unit) {
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(state, keepOpen) {
        val visibleMs = when {
            keepOpen -> null
            state is AssistState.Saved -> SAVED_VISIBLE_MS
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

@Composable
private fun SavedContent(
    result: Outcome.Saved,
    keepOpen: Boolean,
    onUndo: (SavedRef) -> Unit,
    onEdit: (SavedRef) -> Unit,
    onClose: () -> Unit
) {
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    val isEvent = result.item.type == SpokenItem.Type.EVENT
    Text(
        text = if (isEvent) "Event added to ${result.destination}" else "Task added to ${result.destination}",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        textAlign = TextAlign.Center
    )
    Title(result.item.title)
    result.item.describeWhen(is24Hour)?.let { Detail(if (isEvent) it else "Due $it") }
    result.item.location.takeIf { it.isNotBlank() }?.let { Detail(it) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onUndo(result.ref) }) { Text("Undo") }
        TextButton(onClick = { onEdit(result.ref) }) { Text("Edit") }
        if (keepOpen) TextButton(onClick = onClose) { Text("Done") }
    }
}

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

/** Breathes gently and grows with the user's voice. */
@Composable
private fun ListeningOrb(level: StateFlow<Float>) {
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
    Canvas(Modifier.size(144.dp).clearAndSetSemantics {}) {
        val full = size.minDimension / 2
        drawCircle(colors[0], full * (0.50f + 0.06f * breath + 0.44f * voice))
        drawCircle(colors[1], full * (0.42f + 0.04f * breath + 0.28f * voice))
        drawCircle(colors[2], full * (0.32f + 0.02f * breath + 0.10f * voice))
    }
}

/** Two arcs circling a still centre. */
@Composable
private fun ThinkingOrb() {
    val angle by rememberInfiniteTransition(label = "thinking").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1_200, easing = LinearEasing)),
        label = "angle"
    )
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    Canvas(Modifier.size(96.dp).clearAndSetSemantics {}) {
        val stroke = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round)
        val inset = stroke.width / 2
        val arcSize = Size(size.width - stroke.width, size.height - stroke.width)
        drawCircle(primary, size.minDimension * 0.18f)
        drawArc(primary, angle, 100f, false, Offset(inset, inset), arcSize, style = stroke)
        drawArc(tertiary, angle + 180f, 100f, false, Offset(inset, inset), arcSize, style = stroke)
    }
}
