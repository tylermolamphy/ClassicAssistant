package com.tylermolamphy.classicassistant.assist

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.flow.StateFlow

/** Guesses when a new word starts from how the loudness, from 0 to 1, rises and falls. */
internal class WordDetector {
    private var smooth = 0f
    private var valley = 0f
    private var peak = 0f
    private var isRising = false
    private var lastWordMs: Long? = null
    private var lastMs: Long? = null

    /** Takes the loudness at [atMs]. Returns true if a word seems to have started. */
    fun heard(level: Float, atMs: Long): Boolean {
        // A busy phone may skip some, so go by the time that passed
        val frames = lastMs?.let { (atMs - it) / FRAME_MS } ?: 1f
        lastMs = atMs
        smooth += (level - smooth) * (1 - (1 - SMOOTHING).pow(frames))
        if (isRising) {
            peak = maxOf(peak, smooth)
            if (peak - smooth >= FALL) {
                isRising = false
                valley = smooth
            }
            return false
        }
        valley = minOf(valley, smooth)
        val isTooSoon = lastWordMs?.let { atMs - it < MIN_GAP_MS } ?: false
        if (smooth < MIN_LEVEL || smooth - valley < RISE || isTooSoon) return false
        isRising = true
        peak = smooth
        lastWordMs = atMs
        return true
    }

    /** Chosen by counting the words in synthesised speech, with and without background noise. */
    private companion object {
        const val FRAME_MS = 30f
        /** How far it follows the loudness within [FRAME_MS]. */
        const val SMOOTHING = 0.4f
        const val RISE = 0.12f
        const val FALL = 0.1f
        const val MIN_LEVEL = 0.2f
        const val MIN_GAP_MS = 150L
    }
}

/** A dot that joined for a word. [x] and [y] are where it dances, from 0 to 1. */
internal class WordDot(val id: Int, val x: Float, val y: Float, random: Random) {
    val radius = 3.5f + 3f * random.nextFloat()
    val color = random.nextInt(3)
    /** Whole numbers, so that the animation repeats without a jump. */
    val bounces = random.nextInt(3, 7)
    val offset = random.nextFloat()
    /** Grows from 0 as it pops up. */
    val scale = Animatable(0f)
}

/** The dots for the words heard so far. */
internal class WordDots(private val random: Random = Random.Default) {
    private val detector = WordDetector()
    private var nextId = 0
    val dots = mutableStateListOf<WordDot>()

    fun heard(level: Float, atMs: Long) {
        if (!detector.heard(level, atMs)) return
        repeat(DOTS_PER_WORD) {
            // The free-est of a few random places, so that they don't pile up
            val (x, y) = List(8) { random.nextFloat() to random.nextFloat() }.maxBy { (x, y) ->
                dots.minOfOrNull { dot ->
                    val across = (dot.x - x) * 5 // The panel is wide and low
                    across * across + (dot.y - y) * (dot.y - y)
                } ?: 0f
            }
            dots += WordDot(nextId++, x, y, random)
        }
        while (dots.size > MAX_DOTS) dots.removeAt(0)
    }

    companion object {
        const val DOTS_PER_WORD = 2
        const val MAX_DOTS = 36
    }
}

/**
 * A row of dots that dances once [isListening], higher the louder the user's voice is. More dots
 * join in at random places with every word. Until then the row is faint and still.
 */
@Composable
internal fun ListeningDots(level: StateFlow<Float>, isListening: Boolean, modifier: Modifier = Modifier) {
    val words = remember { WordDots() }
    LaunchedEffect(level) { level.collect { words.heard(it, System.nanoTime() / 1_000_000) } }
    words.dots.forEach { dot ->
        key(dot.id) {
            LaunchedEffect(Unit) {
                dot.scale.animateTo(1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow))
            }
        }
    }

    val loudness by level.collectAsState()
    val voice by animateFloatAsState(loudness, tween(90), label = "voice")
    val awake by animateFloatAsState(if (isListening) 1f else 0f, tween(300), label = "awake")
    val phase by rememberInfiniteTransition(label = "dance").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(4_000, easing = LinearEasing)),
        label = "phase"
    )
    val colors = listOf(
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.tertiary,
        MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
    )
    Canvas(modifier) {
        fun turn(times: Int, offset: Float) = 2 * PI.toFloat() * (times * phase + offset)

        words.dots.forEach { dot ->
            val radius = dot.radius.dp.toPx() * dot.scale.value.coerceAtLeast(0f)
            val reach = (2 + 6 * voice).dp.toPx()
            val margin = 8.dp.toPx()
            val angle = turn(dot.bounces, dot.offset)
            drawCircle(
                colors[dot.color],
                radius,
                Offset(
                    margin + (size.width - 2 * margin) * dot.x + reach * 0.5f * cos(angle),
                    (margin + (size.height - 2 * margin) * dot.y + reach * sin(angle)).coerceIn(radius, size.height - radius)
                )
            )
        }
        val reach = (6 + 16 * voice).dp.toPx() * awake
        for (index in 0 until ROW_DOTS) {
            val x = center.x + (index - (ROW_DOTS - 1) / 2f) * ROW_GAP.toPx()
            val y = center.y + reach * sin(turn(times = 4, offset = -index * 0.14f))
            drawCircle(
                colors[0].copy(alpha = 0.3f + 0.7f * awake),
                (5 + 2 * voice).dp.toPx(),
                Offset(x, y)
            )
        }
    }
}

private const val ROW_DOTS = 5
private val ROW_GAP = 24.dp
