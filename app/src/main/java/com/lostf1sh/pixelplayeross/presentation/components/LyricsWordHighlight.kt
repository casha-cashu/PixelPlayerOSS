package com.lostf1sh.pixelplayeross.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.util.lerp
import com.lostf1sh.pixelplayeross.data.model.SyncedLine
import com.lostf1sh.pixelplayeross.data.model.SyncedWord
import com.lostf1sh.pixelplayeross.data.preferences.LyricsWordHighlightStyle
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One visual word: the syllables that no whitespace separates, drawn as a single text run so
 * "whis" + "per" reads as "whisper" and can only wrap at real word boundaries.
 */
@Immutable
internal class LyricClusterText(
    val words: List<SyncedWord>,
    val text: String,
    /** Offset in [text] where each syllable of [words] starts. */
    val syllableStarts: IntArray,
    val hasLeadingSpace: Boolean = true
) {
    val startTimeMs: Long get() = words.first().time.toLong()

    fun syllableEnd(index: Int): Int = syllableStarts.getOrNull(index + 1) ?: text.length
}

internal fun buildClusterText(words: List<SyncedWord>, hasLeadingSpace: Boolean = true): LyricClusterText {
    val starts = IntArray(words.size)
    val text = buildString {
        words.forEachIndexed { index, word ->
            starts[index] = length
            append(word.word)
        }
    }
    return LyricClusterText(words = words, text = text, syllableStarts = starts, hasLeadingSpace = hasLeadingSpace)
}

/** Sanitized, clustered syllables of a line or of its backing vocals; null when nothing is timed. */
internal fun buildLyricClusters(words: List<SyncedWord>?): List<LyricClusterText>? =
    words
        ?.let(::sanitizeSyncedWords)
        ?.takeIf { it.isNotEmpty() }
        ?.let(::clusterSyncedWords)
        ?.map { buildClusterText(it.words, hasLeadingSpace = it.hasLeadingSpace) }

internal enum class LyricWordPhase {
    Future,
    Active,
    Completed
}

/** Where the highlight is inside a word: the syllable being sung and how far through it. */
internal data class ClusterHighlightFrame(
    /** Index of the syllable being sung, or -1 before the word starts. */
    val syllableIndex: Int,
    /** Progress through that syllable, from 0 to 1. */
    val fraction: Float
) {
    companion object {
        val NotStarted = ClusterHighlightFrame(syllableIndex = -1, fraction = 0f)
    }
}

/** How long the last syllable of a line sweeps when the file gives no end for it. */
internal const val MAX_TRAILING_SYLLABLE_SWEEP_MS = 1_200L
private const val ACTIVE_WORD_SWELL_EDGE_MS = 150L
private const val ACTIVE_WORD_SCALE_DELTA = 0.045f
private const val ACTIVE_WORD_MIN_SCALE_DELTA = 0.018f
private const val ACTIVE_WORD_LIFT_DP = 1.5f

/** Width of the soft sweep edge, relative to the font size. */
private const val SWEEP_FEATHER_EM = 0.5f

/** Singer numbers from this value up sing together (Apple Music's `v1000`) and stay centered. */
internal const val GROUP_VOICE = 1_000

/**
 * Index of the word being sung: the last one that has started, or -1 outside
 * [rangeStartMs]..<[rangeEndMs]. Completed words are those before it.
 */
internal fun resolveActiveClusterIndex(
    clusterStartTimes: List<Long>,
    positionMs: Long,
    rangeStartMs: Long,
    rangeEndMs: Long
): Int {
    if (positionMs < rangeStartMs || positionMs >= rangeEndMs) return -1
    return clusterStartTimes.indexOfLast { it <= positionMs }
}

internal fun resolveSyllableEndMs(
    words: List<SyncedWord>,
    index: Int,
    nextClusterStartMs: Long?,
    lineEndMs: Long
): Long {
    val word = words[index]
    val startMs = word.time.toLong()
    val endMs = word.endTime?.toLong()?.takeIf { it > startMs }
        ?: words.getOrNull(index + 1)?.time?.toLong()
        ?: nextClusterStartMs
        ?: (startMs + MAX_TRAILING_SYLLABLE_SWEEP_MS)
    return normalizeWordEndTime(
        currentWordTimeMs = startMs,
        nextWordTimeMs = endMs,
        lineEndTimeMs = lineEndMs
    )
}

/**
 * Timestamp-driven progress through a word, so the sweep keeps pace with the singer: a held
 * syllable sweeps slowly, a syllable with a known end finishes early, and the last syllable
 * of a line without an end sweeps for at most [MAX_TRAILING_SYLLABLE_SWEEP_MS].
 */
internal fun resolveClusterHighlightFrame(
    words: List<SyncedWord>,
    positionMs: Long,
    nextClusterStartMs: Long?,
    lineEndMs: Long
): ClusterHighlightFrame {
    val index = words.indexOfLast { it.time.toLong() <= positionMs }
    if (index < 0) return ClusterHighlightFrame.NotStarted
    val startMs = words[index].time.toLong()
    val endMs = resolveSyllableEndMs(words, index, nextClusterStartMs, lineEndMs)
    val fraction = ((positionMs - startMs).toFloat() / (endMs - startMs).toFloat()).coerceIn(0f, 1f)
    return ClusterHighlightFrame(syllableIndex = index, fraction = fraction)
}

/**
 * Soft continuous breathing intensity in `[0f, 1f]` sustained across the ENTIRE duration of the
 * sung word (`wordStartMs..wordEndMs`) — gently inhales at the start, holds a warm gentle swell
 * while the word is sung, and exhales smoothly at the end without ever dipping flat mid-word.
 */
internal fun resolveWordEmphasisSwell(
    positionMs: Long,
    wordStartMs: Long,
    wordEndMs: Long,
    motionEnabled: Boolean
): Float {
    if (!motionEnabled || positionMs < wordStartMs) return 0f
    val totalMs = (wordEndMs - wordStartMs).coerceAtLeast(1L)
    if (positionMs >= wordStartMs + totalMs) return 0f

    val elapsed = (positionMs - wordStartMs).toFloat()
    val edgeMs = (totalMs * 0.28f).coerceIn(1f, ACTIVE_WORD_SWELL_EDGE_MS.toFloat())
    val overallProgress = (elapsed / totalMs.toFloat()).coerceIn(0f, 1f)

    // Smooth entry and exit transitions, plus a continuous gentle breathing arc in between.
    val attack = ((elapsed / edgeMs).coerceIn(0f, 1f)).let { it * it * (3f - 2f * it) }
    val release = (((totalMs - elapsed) / edgeMs).coerceIn(0f, 1f)).let { it * it * (3f - 2f * it) }
    val envelope = minOf(attack, release)
    val arc = 0.72f + 0.28f * kotlin.math.sin(overallProgress * Math.PI).toFloat()
    return (envelope * arc).coerceIn(0f, 1f)
}

/**
 * Duration-adaptive word scale using [resolveWordEmphasisSwell]: fast short words breathe subtly
 * (+1.5%), held/calm notes rise up to +4.5% smoothly without feeling jumpy.
 */
internal fun resolveWordEmphasisScale(
    positionMs: Long,
    wordStartMs: Long,
    wordEndMs: Long,
    motionEnabled: Boolean
): Float {
    val swell = resolveWordEmphasisSwell(positionMs, wordStartMs, wordEndMs, motionEnabled)
    if (swell <= 0f) return 1f
    val durationFactor = (((wordEndMs - wordStartMs) - 180L).toFloat() / 260f).coerceIn(0f, 1f)
    val amplitude = lerp(ACTIVE_WORD_MIN_SCALE_DELTA, ACTIVE_WORD_SCALE_DELTA, durationFactor)
    return 1f + amplitude * swell
}

/**
 * Horizontal translation (in pixels) applied inside [Modifier.graphicsLayer] ONLY for the excess
 * overhang beyond [safeHalfGapPx] (so typical words inside a 5.dp gap never shift neighbors
 * horizontally, eliminating jarring accordion jitter).
 */
internal fun resolveClusterHorizontalShiftPx(
    index: Int,
    activeIndex: Int,
    activeWidthPx: Int,
    activeScale: Float,
    safeHalfGapPx: Float,
    lyricsAlignment: String,
    hasLeftNeighborOnRow: Boolean,
    hasRightNeighborOnRow: Boolean
): Float {
    if (activeIndex < 0 || activeScale <= 1.0001f || activeWidthPx <= 0) return 0f
    val halfOverhang = activeWidthPx * (activeScale - 1f) * 0.5f
    val excessPushPx = (halfOverhang - safeHalfGapPx).coerceAtLeast(0f)
    if (excessPushPx <= 0.1f) return 0f

    return when {
        lyricsAlignment == "left" && !hasLeftNeighborOnRow -> when {
            index == activeIndex -> excessPushPx * 0.5f
            index > activeIndex -> excessPushPx * 1.5f
            else -> 0f
        }
        lyricsAlignment == "right" && !hasRightNeighborOnRow -> when {
            index == activeIndex -> -excessPushPx * 0.5f
            index < activeIndex -> -excessPushPx * 1.5f
            else -> 0f
        }
        index < activeIndex -> -excessPushPx
        index > activeIndex -> excessPushPx
        else -> 0f
    }
}

/**
 * Side of a line in the duet layout: odd singers on the left, even singers on the right and
 * groups in the middle. Lines without a singer keep the alignment the user picked.
 */
internal fun resolveLineAlignment(
    voice: Int?,
    userAlignment: String,
    duetLayout: Boolean
): String = when {
    !duetLayout || voice == null || voice <= 0 -> userAlignment
    voice >= GROUP_VOICE -> "center"
    voice % 2 == 1 -> "left"
    else -> "right"
}

/** The duet layout only makes sense when at least two different singers are marked. */
internal fun hasMultipleVoices(lines: List<SyncedLine>): Boolean {
    val voices = HashSet<Int>()
    for (line in lines) {
        line.voice?.let(voices::add)
        if (voices.size >= 2) return true
    }
    return false
}

/**
 * Lays out the words of a line (or of its backing vocals) and highlights them as they are
 * sung. Only the word being sung reads the playback position, and only in its layer and draw
 * blocks, so playback does not recompose the line every frame.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SyncedWordFlow(
    clusters: List<LyricClusterText>,
    positionProvider: () -> Long,
    rangeStartMs: Long,
    rangeEndMs: Long,
    style: TextStyle,
    fontWeight: FontWeight,
    reserveBoldWidth: Boolean,
    highlightedColor: Color,
    unhighlightedColor: Color,
    highlightStyle: LyricsWordHighlightStyle,
    emphasisEnabled: Boolean,
    lyricsAlignment: String,
    modifier: Modifier = Modifier
) {
    val clusterStartTimes = remember(clusters) { clusters.map { it.startTimeMs } }
    // A word wider than the row (a whole CJK line has no spaces) wraps inside its own text.
    val textAlign = when (lyricsAlignment) {
        "center" -> TextAlign.Center
        "right" -> TextAlign.Right
        else -> TextAlign.Left
    }
    val activeClusterIndex by remember(clusterStartTimes, rangeStartMs, rangeEndMs, positionProvider) {
        derivedStateOf {
            resolveActiveClusterIndex(clusterStartTimes, positionProvider(), rangeStartMs, rangeEndMs)
        }
    }

    val clusterWidthsPx = remember(clusters) { IntArray(clusters.size) }
    val clusterHeightsPx = remember(clusters) { IntArray(clusters.size) }
    val clusterRowY = remember(clusters) { IntArray(clusters.size) { Int.MIN_VALUE } }
    val hasTightUnspacedClusters = remember(clusters) {
        clusters.drop(1).any { !it.hasLeadingSpace }
    }
    val itemSpacingDp = if (hasTightUnspacedClusters) 0.dp else 5.dp
    val activeCluster = activeClusterIndex.takeIf { it in clusters.indices }?.let { clusters[it] }
    val activeNextClusterStartMs = activeClusterIndex.takeIf { it >= 0 }?.let { clusterStartTimes.getOrNull(it + 1) }

    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = when (lyricsAlignment) {
            "center" -> Arrangement.spacedBy(itemSpacingDp, Alignment.CenterHorizontally)
            "right" -> Arrangement.spacedBy(itemSpacingDp, Alignment.End)
            else -> Arrangement.spacedBy(itemSpacingDp, Alignment.Start)
        },
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        clusters.forEachIndexed { index, cluster ->
            val phase = when {
                activeClusterIndex < 0 || index > activeClusterIndex -> LyricWordPhase.Future
                index < activeClusterIndex -> LyricWordPhase.Completed
                else -> LyricWordPhase.Active
            }
            val prevCluster = clusters.getOrNull(index - 1)
            val nextCluster = clusters.getOrNull(index + 1)
            val prevEndsWithOpening = prevCluster?.text?.lastOrNull()?.isOpeningPunctuation() == true
            val startsWithClosing = cluster.text.firstOrNull()?.isClosingOrTrailingPunctuation() == true
            val nextStartsWithClosing = nextCluster?.text?.firstOrNull()?.isClosingOrTrailingPunctuation() == true
            val endsWithOpening = cluster.text.lastOrNull()?.isOpeningPunctuation() == true
            val spaceStartDp = if (
                hasTightUnspacedClusters &&
                cluster.hasLeadingSpace &&
                !prevEndsWithOpening &&
                !startsWithClosing
            ) 3.dp else 0.dp
            val spaceEndDp = if (
                hasTightUnspacedClusters &&
                nextCluster?.hasLeadingSpace == true &&
                !endsWithOpening &&
                !nextStartsWithClosing
            ) 2.dp else 0.dp
            key(index) {
                LyricWordCluster(
                    index = index,
                    clusterCount = clusters.size,
                    cluster = cluster,
                    phase = phase,
                    activeClusterIndex = activeClusterIndex,
                    activeCluster = activeCluster,
                    activeNextClusterStartMs = activeNextClusterStartMs,
                    clusterWidthsPx = clusterWidthsPx,
                    clusterHeightsPx = clusterHeightsPx,
                    clusterRowY = clusterRowY,
                    positionProvider = positionProvider,
                    nextClusterStartMs = clusterStartTimes.getOrNull(index + 1),
                    lineEndMs = rangeEndMs,
                    style = style,
                    fontWeight = fontWeight,
                    reserveBoldWidth = reserveBoldWidth,
                    highlightedColor = highlightedColor,
                    unhighlightedColor = unhighlightedColor,
                    highlightStyle = highlightStyle,
                    emphasisEnabled = emphasisEnabled,
                    lyricsAlignment = lyricsAlignment,
                    hasTightUnspacedClusters = hasTightUnspacedClusters,
                    textAlign = textAlign,
                    modifier = if (spaceStartDp > 0.dp || spaceEndDp > 0.dp) {
                        Modifier.padding(start = spaceStartDp, end = spaceEndDp)
                    } else {
                        Modifier
                    }
                )
            }
        }
    }
}

private class TextLayoutHolder {
    var layout: TextLayoutResult? = null
}

@Composable
private fun LyricWordCluster(
    index: Int,
    clusterCount: Int,
    cluster: LyricClusterText,
    phase: LyricWordPhase,
    activeClusterIndex: Int,
    activeCluster: LyricClusterText?,
    activeNextClusterStartMs: Long?,
    clusterWidthsPx: IntArray,
    clusterHeightsPx: IntArray,
    clusterRowY: IntArray,
    positionProvider: () -> Long,
    nextClusterStartMs: Long?,
    lineEndMs: Long,
    style: TextStyle,
    fontWeight: FontWeight,
    reserveBoldWidth: Boolean,
    highlightedColor: Color,
    unhighlightedColor: Color,
    highlightStyle: LyricsWordHighlightStyle,
    emphasisEnabled: Boolean,
    lyricsAlignment: String,
    hasTightUnspacedClusters: Boolean,
    textAlign: TextAlign,
    modifier: Modifier = Modifier
) {
    val isActive = phase == LyricWordPhase.Active
    val density = LocalDensity.current
    val featherPx = remember(style.fontSize, density) {
        with(density) { if (style.fontSize.isSpecified) style.fontSize.toPx() * SWEEP_FEATHER_EM else 8.dp.toPx() }
    }
    val safeHalfGapPx = remember(density, hasTightUnspacedClusters) {
        with(density) { if (hasTightUnspacedClusters) 0.5.dp.toPx() else 2.2.dp.toPx() }
    }
    val maxLiftPx = remember(density) { with(density) { ACTIVE_WORD_LIFT_DP.dp.toPx() } }
    val layoutHolder = remember { TextLayoutHolder() }

    val layoutMeasureModifier = Modifier.onPlaced { coordinates ->
        if (index in clusterWidthsPx.indices) {
            clusterWidthsPx[index] = coordinates.size.width
            clusterHeightsPx[index] = coordinates.size.height
            clusterRowY[index] = coordinates.positionInParent().y.roundToInt()
        }
    }

    val emphasisModifier = if (emphasisEnabled && activeCluster != null && activeClusterIndex >= 0) {
        Modifier.graphicsLayer {
            val posMs = positionProvider()
            val activeEndMs = activeNextClusterStartMs ?: lineEndMs
            val activeSwell = resolveWordEmphasisSwell(
                positionMs = posMs,
                wordStartMs = activeCluster.startTimeMs,
                wordEndMs = activeEndMs,
                motionEnabled = true
            )
            val activeScale = resolveWordEmphasisScale(
                positionMs = posMs,
                wordStartMs = activeCluster.startTimeMs,
                wordEndMs = activeEndMs,
                motionEnabled = true
            )
            if (isActive) {
                val appliedScale = if (hasTightUnspacedClusters) {
                    lerp(1f, activeScale, 0.55f)
                } else {
                    activeScale
                }
                scaleX = appliedScale
                scaleY = appliedScale
                translationY = if (hasTightUnspacedClusters) {
                    -maxLiftPx * 0.55f * activeSwell
                } else {
                    -maxLiftPx * activeSwell
                }
            }
            if (!hasTightUnspacedClusters) {
                val myY = clusterRowY.getOrElse(index) { Int.MIN_VALUE }
                val activeY = clusterRowY.getOrElse(activeClusterIndex) { Int.MIN_VALUE }
                val rowThreshold = (clusterHeightsPx.getOrElse(activeClusterIndex) { 24 }.coerceAtLeast(24)) / 2
                val sameRow = myY != Int.MIN_VALUE && activeY != Int.MIN_VALUE && abs(myY - activeY) <= rowThreshold
                if (sameRow && activeScale > 1.0001f) {
                    val leftY = if (activeClusterIndex > 0) clusterRowY[activeClusterIndex - 1] else Int.MIN_VALUE
                    val rightY = if (activeClusterIndex + 1 < clusterCount) clusterRowY[activeClusterIndex + 1] else Int.MIN_VALUE
                    val hasLeft = activeClusterIndex > 0 && leftY != Int.MIN_VALUE && abs(leftY - activeY) <= rowThreshold
                    val hasRight = activeClusterIndex + 1 < clusterCount && rightY != Int.MIN_VALUE && abs(rightY - activeY) <= rowThreshold
                    translationX = resolveClusterHorizontalShiftPx(
                        index = index,
                        activeIndex = activeClusterIndex,
                        activeWidthPx = clusterWidthsPx.getOrElse(activeClusterIndex) { 0 },
                        activeScale = activeScale,
                        safeHalfGapPx = safeHalfGapPx,
                        lyricsAlignment = lyricsAlignment,
                        hasLeftNeighborOnRow = hasLeft,
                        hasRightNeighborOnRow = hasRight
                    )
                }
            } else {
                translationX = 0f
            }
        }
    } else {
        Modifier
    }
    val sweepModifier = if (isActive) {
        Modifier.drawWithContent {
            drawContent()
            val layout = layoutHolder.layout ?: return@drawWithContent
            val frame = resolveClusterHighlightFrame(
                words = cluster.words,
                positionMs = positionProvider(),
                nextClusterStartMs = nextClusterStartMs,
                lineEndMs = lineEndMs
            )
            drawSungPortion(layout, cluster, frame, highlightStyle, highlightedColor, featherPx)
        }
    } else {
        Modifier
    }

    Box(modifier = modifier.then(layoutMeasureModifier).then(emphasisModifier), contentAlignment = Alignment.Center) {
        if (reserveBoldWidth) {
            // The line turns bold while it is sung; reserving the bold width keeps it from rewrapping.
            Text(
                text = cluster.text,
                style = style,
                color = Color.Transparent,
                fontWeight = FontWeight.Bold,
                textAlign = textAlign,
                modifier = Modifier.clearAndSetSemantics { }
            )
        }
        Text(
            text = cluster.text,
            style = style,
            color = if (phase == LyricWordPhase.Completed) highlightedColor else unhighlightedColor,
            fontWeight = fontWeight,
            textAlign = textAlign,
            onTextLayout = { layoutHolder.layout = it },
            modifier = sweepModifier
        )
    }
}

/**
 * Paints the sung part of a word over its dim base in [color]. Visual lines before the syllable
 * being sung are fully lit; the [style] decides how the syllable itself lights up.
 */
private fun DrawScope.drawSungPortion(
    layout: TextLayoutResult,
    cluster: LyricClusterText,
    frame: ClusterHighlightFrame,
    style: LyricsWordHighlightStyle,
    color: Color,
    featherPx: Float
) {
    val syllable = frame.syllableIndex
    if (syllable < 0 || layout.layoutInput.text.text != cluster.text) return
    val syllableStart = cluster.syllableStarts[syllable]
    val syllableEnd = cluster.syllableEnd(syllable)
    if (syllableEnd <= syllableStart) return

    val span = resolveSyllableSpan(layout, syllableStart, syllableEnd)
    if (style != LyricsWordHighlightStyle.WIPE) {
        // Instant and Fade light the whole syllable together, on every line it wraps over.
        val syllableAlpha = if (style == LyricsWordHighlightStyle.FADE) frame.fraction else 1f
        forEachLitPart(span, syllableAlpha) { line, left, right, alpha ->
            clipLine(layout, line) {
                clipBetween(left, right) { drawText(layout, color = color, alpha = alpha) }
            }
        }
        return
    }

    val edge = resolveSweepEdge(layout, span, syllableStart, syllableEnd, frame.fraction, featherPx)
    for (line in 0 until edge.line) {
        clipLine(layout, line) { drawText(layout, color = color) }
    }
    val litTowardsLeft = !span.rtl
    val half = featherPx / 2f
    val brush = Brush.horizontalGradient(
        colors = listOf(color, color.copy(alpha = 0f)),
        startX = if (litTowardsLeft) edge.x - half else edge.x + half,
        endX = if (litTowardsLeft) edge.x + half else edge.x - half
    )
    clipLine(layout, edge.line) {
        // Without an explicit alpha the brush takes the dim base text's alpha.
        drawText(layout, brush = brush, alpha = 1f)
    }
}

/** Where the syllable being sung sits in its word's text, which may wrap over several lines. */
internal class SyllableSpan(
    val startLine: Int,
    val endLine: Int,
    /** Leading edge of the syllable's first character, on [startLine]. */
    val fromX: Float,
    /** Trailing edge of the syllable's last character, on [endLine]. */
    val toX: Float,
    val rtl: Boolean
)

private fun resolveSyllableSpan(layout: TextLayoutResult, syllableStart: Int, syllableEnd: Int): SyllableSpan {
    val rtl = layout.getBidiRunDirection(syllableStart) == ResolvedTextDirection.Rtl
    val first = layout.getBoundingBox(syllableStart)
    val last = layout.getBoundingBox(syllableEnd - 1)
    return SyllableSpan(
        startLine = layout.getLineForOffset(syllableStart),
        endLine = layout.getLineForOffset(syllableEnd - 1),
        fromX = if (rtl) first.right else first.left,
        toX = if (rtl) last.left else last.right,
        rtl = rtl
    )
}

/**
 * The lit parts of a word for the Instant and Fade styles, one [part] per piece of a visual line
 * with its horizontal bounds (infinite where the piece runs to the line's edge) and alpha: what
 * was sung before the syllable at full strength, and the whole syllable, on every line it wraps
 * over, at [syllableAlpha].
 */
internal inline fun forEachLitPart(
    span: SyllableSpan,
    syllableAlpha: Float,
    part: (line: Int, left: Float, right: Float, alpha: Float) -> Unit
) {
    val open = Float.POSITIVE_INFINITY
    if (syllableAlpha >= 1f) {
        // A fully lit syllable joins what was sung before it: lit up to its last character.
        for (line in 0 until span.endLine) part(line, -open, open, 1f)
        if (span.rtl) part(span.endLine, span.toX, open, 1f) else part(span.endLine, -open, span.toX, 1f)
        return
    }

    for (line in 0 until span.startLine) part(line, -open, open, 1f)
    // Earlier syllables on the line where this one starts.
    if (span.rtl) part(span.startLine, span.fromX, open, 1f) else part(span.startLine, -open, span.fromX, 1f)
    if (span.startLine == span.endLine) {
        part(span.startLine, minOf(span.fromX, span.toX), maxOf(span.fromX, span.toX), syllableAlpha)
        return
    }
    if (span.rtl) {
        part(span.startLine, -open, span.fromX, syllableAlpha)
    } else {
        part(span.startLine, span.fromX, open, syllableAlpha)
    }
    for (line in span.startLine + 1 until span.endLine) part(line, -open, open, syllableAlpha)
    if (span.rtl) {
        part(span.endLine, span.toX, open, syllableAlpha)
    } else {
        part(span.endLine, -open, span.toX, syllableAlpha)
    }
}

/** Where the soft edge of the gradient sweep sits: on [line], at [x]. */
private class SweepEdge(val line: Int, val x: Float)

private fun resolveSweepEdge(
    layout: TextLayoutResult,
    span: SyllableSpan,
    syllableStart: Int,
    syllableEnd: Int,
    fraction: Float,
    featherPx: Float
): SweepEdge {
    if (span.startLine != span.endLine) {
        // A syllable broken over lines: follow it character by character.
        val position = syllableStart + fraction * (syllableEnd - syllableStart)
        val charIndex = position.toInt().coerceIn(syllableStart, syllableEnd - 1)
        val box = layout.getBoundingBox(charIndex)
        val charFraction = position - charIndex
        val x = if (span.rtl) lerp(box.right, box.left, charFraction) else lerp(box.left, box.right, charFraction)
        return SweepEdge(layout.getLineForOffset(charIndex), x)
    }

    // At the outer edges of a word the soft edge runs fully off the glyphs, so the word
    // starts fully dim and ends fully lit instead of snapping when the next word starts.
    val outward = if (span.rtl) -featherPx / 2f else featherPx / 2f
    val startsLine = syllableStart == 0 || layout.getLineForOffset(syllableStart - 1) != span.startLine
    val endsLine = syllableEnd >= layout.layoutInput.text.length ||
        layout.getLineForOffset(syllableEnd) != span.startLine
    val sweepFromX = if (startsLine) span.fromX - outward else span.fromX
    val sweepToX = if (endsLine) span.toX + outward else span.toX
    return SweepEdge(span.startLine, lerp(sweepFromX, sweepToX, fraction))
}

/** Clips to one visual line; the first and last lines stay open so tall accents are not cut. */
private inline fun DrawScope.clipLine(layout: TextLayoutResult, line: Int, block: DrawScope.() -> Unit) {
    val overflow = size.height + size.width
    clipRect(
        left = -overflow,
        top = if (line == 0) -overflow else layout.getLineTop(line),
        right = size.width + overflow,
        bottom = if (line == layout.lineCount - 1) size.height + overflow else layout.getLineBottom(line),
        block = block
    )
}

/** Clips to the strip between [left] and [right]; infinite bounds stay open past the glyphs. */
private inline fun DrawScope.clipBetween(left: Float, right: Float, block: DrawScope.() -> Unit) {
    val overflow = size.height + size.width
    clipRect(
        left = left.coerceAtLeast(-overflow),
        top = -overflow,
        right = right.coerceAtMost(size.width + overflow),
        bottom = size.height + overflow,
        block = block
    )
}
