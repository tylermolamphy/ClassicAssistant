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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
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
    /** Grows from 0 as it pops up, and shrinks to it again once it [isLeaving]. */
    val scale = Animatable(0f)
    var isLeaving by mutableStateOf(false)
}

/** The dots for the words heard so far. */
internal class WordDots(private val random: Random = Random.Default) {
    private val detector = WordDetector()
    private var nextId = 0
    val dots = mutableStateListOf<WordDot>()
    var count by mutableIntStateOf(0)
        private set

    fun heard(level: Float, atMs: Long) {
        if (!detector.heard(level, atMs)) return
        count++
        repeat(DOTS_PER_WORD) {
            // The free-est of a few random places, so that they don't pile up
            val (x, y) = List(8) { random.nextFloat() to random.nextFloat() }.maxBy { (x, y) ->
                dots.minOfOrNull { dot ->
                    val across = (dot.x - x) * 4 // The space is wide and low
                    across * across + (dot.y - y) * (dot.y - y)
                } ?: 0f
            }
            dots += WordDot(nextId++, x, y, random)
        }
        dots.filterNot { it.isLeaving }.dropLast(MAX_DOTS).forEach { it.isLeaving = true }
    }

    companion object {
        const val DOTS_PER_WORD = 2
        /** Not counting those that are leaving. */
        const val MAX_DOTS = 24
    }
}

/** Where a dot dances, for [x] from 0 to 1. Stays [margin] inside the middle [MIDDLE] of the [width]. */
internal fun danceX(x: Float, width: Float, margin: Float): Float =
    width * (1 - MIDDLE) / 2 + margin + (width * MIDDLE - 2 * margin) * x

/** If the dot at [index] in the row is still there after [words] words. They leave from the outside in. */
internal fun isInRow(index: Int, words: Int): Boolean = ROW_LEAVING_ORDER.indexOf(index) >= words

/**
 * How far along the line a dot is, from 0 to 1, once the share [sent] has gone out. They start and
 * end together. In between, those with a higher [lag] trail further behind the front of the line.
 */
internal fun flowAlong(sent: Float, lag: Float): Float = sent * (1 - lag * (1 - sent))

/** How high the line is at [along], from -1 to 1. Flat at both ends. */
private fun waveHeight(along: Float, phase: Float): Float =
    sin(PI.toFloat() * along) * sin(2 * PI.toFloat() * (WAVES * along - phase))

/**
 * A row of dots that dances once [isListening], higher the louder the user's voice is. Each word
 * adds more dots at random places, and each of the first ones takes a dot from the row. Until then
 * the row is faint and still.
 *
 * Once [isSending], the dots gather at the left as [gathered] goes from 0 to 1. A wave appears,
 * which is filled in up to the share that was [sent], and they flow to the right along it.
 * Without [hasDots], there's only the wave.
 */
@Composable
internal fun VoiceStage(
    level: StateFlow<Float>,
    isListening: Boolean,
    isSending: Boolean,
    hasDots: Boolean,
    gathered: () -> Float,
    sent: () -> Float,
    modifier: Modifier = Modifier
) {
    val words = remember { WordDots() }
    if (!isSending) {
        LaunchedEffect(level) { level.collect { words.heard(it, System.nanoTime() / 1_000_000) } }
    }
    words.dots.forEach { dot ->
        key(dot.id) {
            LaunchedEffect(dot.isLeaving) {
                if (dot.isLeaving) {
                    dot.scale.animateTo(0f, tween(300))
                    words.dots -= dot
                } else {
                    dot.scale.animateTo(1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow))
                }
            }
        }
    }

    val loudness by level.collectAsState()
    val voice by animateFloatAsState(if (isSending) 0f else loudness, tween(90), label = "voice")
    val awake by animateFloatAsState(if (isListening || isSending) 1f else 0f, tween(300), label = "awake")
    val row = List(ROW_DOTS) { index ->
        animateFloatAsState(if (isInRow(index, words.count)) 1f else 0f, tween(400), label = "row")
    }
    val transition = rememberInfiniteTransition(label = "dance")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(4_000, easing = LinearEasing)),
        label = "phase"
    )
    val wavePhase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "wave"
    )
    val primary = MaterialTheme.colorScheme.primary
    val colors = listOf(primary, MaterialTheme.colorScheme.tertiary, primary.copy(alpha = 0.5f))
    val path = remember { Path() }
    Canvas(modifier) {
        fun turn(times: Int, offset: Float) = 2 * PI.toFloat() * (times * phase + offset)

        val stroke = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val lineWidth = minOf(size.width, STAGE_WIDTH.toPx())
        val lineStart = center.x - lineWidth / 2 + stroke.width / 2
        val lineLength = lineWidth - stroke.width
        fun onLine(along: Float) = Offset(
            lineStart + lineLength * along,
            center.y + size.height * 0.3f * waveHeight(along, wavePhase)
        )

        if (isSending) {
            path.rewind()
            for (step in 0..WAVE_STEPS) {
                val (x, y) = onLine(step / WAVE_STEPS.toFloat())
                if (step == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, primary.copy(alpha = 0.25f * gathered()), style = stroke)
            if (sent() > 0f) {
                clipRect(right = center.x - lineWidth / 2 + lineWidth * sent()) { drawPath(path, primary, style = stroke) }
            }
        }
        if (!hasDots) return@Canvas

        /** Draws a dot that dances at [dance], or on its way to and along the line. */
        fun drawDot(color: Color, radius: Float, dance: Offset, lag: Float, angle: Float) {
            var place = dance
            if (isSending) {
                // Those on the left arrive first
                val delay = (dance.x / size.width).coerceIn(0f, 1f) * GATHER_SPREAD
                val arrived = ((gathered() - delay) / (1 - GATHER_SPREAD)).coerceIn(0f, 1f)
                val wobble = 4.dp.toPx()
                val flow = onLine(flowAlong(sent(), lag)) + Offset(wobble * cos(angle), wobble * sin(angle))
                place = lerp(dance, flow, arrived)
            }
            drawCircle(color, radius, place.copy(y = place.y.coerceIn(radius, size.height - radius)))
        }

        words.dots.forEach { dot ->
            val reach = (2 + 6 * voice).dp.toPx()
            val angle = turn(dot.bounces, dot.offset)
            drawDot(
                colors[dot.color],
                dot.radius.dp.toPx() * dot.scale.value.coerceAtLeast(0f),
                Offset(
                    danceX(dot.x, size.width, DANCE_MARGIN.toPx()) + reach * 0.5f * cos(angle),
                    8.dp.toPx() + (size.height - 16.dp.toPx()) * dot.y + reach * sin(angle)
                ),
                lag = MAX_LAG * dot.offset,
                angle
            )
        }
        val reach = (6 + 16 * voice).dp.toPx() * awake
        row.forEachIndexed { index, shown ->
            if (shown.value == 0f) return@forEachIndexed
            val angle = turn(times = 4, offset = -index * 0.14f)
            drawDot(
                primary.copy(alpha = (0.3f + 0.7f * awake) * shown.value),
                (5 + 2 * voice).dp.toPx(),
                Offset(center.x + (index - (ROW_DOTS - 1) / 2f) * ROW_GAP.toPx(), center.y + reach * sin(angle)),
                lag = MAX_LAG * (ROW_DOTS - 1 - index) / ROW_DOTS,
                angle
            )
        }
    }
}

/** The share of the width that the dots dance in. */
private const val MIDDLE = 0.7f
/** Room for the largest dot and its sideways dance. */
private val DANCE_MARGIN = 11.dp

private const val ROW_DOTS = 5
private val ROW_GAP = 24.dp
private val ROW_LEAVING_ORDER = listOf(0, 4, 1, 3, 2)

/** The wave, and the digits after it, are at most this wide. */
internal val STAGE_WIDTH = 280.dp
private const val WAVES = 4
private const val WAVE_STEPS = 120
private const val MAX_LAG = 0.6f
/** The share of the gathering by which the rightmost dots set off later. */
private const val GATHER_SPREAD = 0.3f
