package io.hiki.app.properties

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import io.hiki.app.platform.prefersReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/*
 * Expand and collapse (spec "Motion"): the preview and the body trade height in one motion, never a snap; then the
 * segments and rows enter staggered, like the Ctrl+K search results. Reduced motion switches at once.
 */

/** The system's reduced-motion setting; tests provide it. */
val LocalReducedMotion = staticCompositionLocalOf { prefersReducedMotion() }

/** The animated parts of one expand/collapse. */
@Stable
internal class ExpandMotion(expanded: Boolean) {
    /** Height fraction of the collapsed preview (1 = its full height, with its 8 dp paddings). */
    val previewFraction = Animatable(if (expanded) 0f else 1f)
    val previewAlpha = Animatable(if (expanded) 0f else 1f)

    /** Height fraction of the body (every segment below the header). */
    val bodyFraction = Animatable(if (expanded) 1f else 0f)
    val bodyAlpha = Animatable(1f)

    /** The state the animations run towards. */
    var target: Boolean by mutableStateOf(expanded)

    /** The preview is composed while collapsed or on its way out. */
    val showsPreview: Boolean get() = !target || previewFraction.value > 0f || previewFraction.isRunning

    /** The body is composed while expanded or on its way out. */
    val showsBody: Boolean get() = target || bodyFraction.value > 0f || bodyFraction.isRunning
}

@Composable
internal fun rememberExpandMotion(expanded: Boolean): ExpandMotion {
    val motion = remember { ExpandMotion(expanded) }
    val reducedMotion = LocalReducedMotion.current
    val scheme = MaterialTheme.motionScheme
    LaunchedEffect(expanded) {
        if (motion.target == expanded && (motion.bodyFraction.value == if (expanded) 1f else 0f)) return@LaunchedEffect
        motion.target = expanded
        if (reducedMotion) {
            motion.previewFraction.snapTo(if (expanded) 0f else 1f)
            motion.previewAlpha.snapTo(if (expanded) 0f else 1f)
            motion.bodyFraction.snapTo(if (expanded) 1f else 0f)
            motion.bodyAlpha.snapTo(1f)
            return@LaunchedEffect
        }
        val emphasized = tween<Float>(PropertiesMetrics.EmphasizedDurationMillis, easing = PropertiesMetrics.EmphasizedEasing)
        if (expanded) {
            motion.bodyAlpha.snapTo(1f)
            launch { motion.previewFraction.animateTo(0f, scheme.defaultSpatialSpec()) }
            launch { motion.previewAlpha.animateTo(0f, scheme.fastEffectsSpec()) }
            motion.bodyFraction.animateTo(1f, scheme.defaultSpatialSpec())
        } else {
            launch { motion.bodyAlpha.animateTo(0f, scheme.fastEffectsSpec()) }
            launch { motion.previewFraction.animateTo(1f, emphasized) }
            launch {
                delay(PropertiesMetrics.PreviewFadeInDelayMillis)
                motion.previewAlpha.animateTo(1f, scheme.fastEffectsSpec())
            }
            motion.bodyFraction.animateTo(0f, emphasized)
        }
    }
    return motion
}

/**
 * Lays its content out at its natural height but takes only [fraction] of it (an overshoot above 1 adds room below),
 * clipped: the "unroll" of the body and the shrinking of the preview.
 */
internal fun Modifier.fractionalHeight(fraction: () -> Float): Modifier = clipToBounds().layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
    val height = (placeable.height * fraction()).roundToInt().coerceAtLeast(0)
    layout(placeable.width, if (constraints.hasBoundedHeight) height.coerceAtMost(constraints.maxHeight) else height) {
        placeable.place(0, 0)
    }
}

/**
 * Whether the body composed in this expansion plays its entry: true for what is composed in the expansion's first
 * frame, false for rows that appear later (a property added while expanded appears at once).
 */
@Stable
internal class EntryWindow(val plays: Boolean) {
    var open: Boolean by mutableStateOf(plays)
}

internal val LocalEntryWindow = compositionLocalOf { EntryWindow(plays = false) }

/**
 * The staggered entry of a segment ([scaleFrom] null: fade only) or of a row (fade + scale from 0.88, origin top
 * centre), starting [delayMillis] after the expansion began.
 */
@Composable
internal fun Modifier.entryMotion(delayMillis: Long, scaleFrom: Float?): Modifier {
    val window = LocalEntryWindow.current
    val reducedMotion = LocalReducedMotion.current
    val plays = remember { window.open && !reducedMotion }
    val alpha = remember { Animatable(if (plays) 0f else 1f) }
    val scale = remember { Animatable(if (plays && scaleFrom != null) scaleFrom else 1f) }
    val scheme = MaterialTheme.motionScheme
    if (plays) {
        LaunchedEffect(Unit) {
            delay(delayMillis)
            launch { alpha.animateTo(1f, scheme.fastEffectsSpec()) }
            if (scaleFrom != null) scale.animateTo(1f, scheme.fastSpatialSpec())
        }
    }
    return graphicsLayer {
        this.alpha = alpha.value
        scaleX = scale.value
        scaleY = scale.value
        transformOrigin = TransformOrigin(0.5f, 0f)
    }
}

/** Delay of the [index]th segment (spec: 60 ms, +40 ms each). */
internal fun segmentEntryDelay(index: Int): Long = PropertiesMetrics.SegmentDelayMillis + PropertiesMetrics.SegmentStaggerMillis * index

/** Delay of the [index]th row or segment header from the top (spec: 120 ms, +30 ms each). */
internal fun rowEntryDelay(index: Int): Long = PropertiesMetrics.RowDelayMillis + PropertiesMetrics.RowStaggerMillis * index
