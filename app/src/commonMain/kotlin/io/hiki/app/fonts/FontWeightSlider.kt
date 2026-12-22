package io.hiki.app.fonts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.focusRing

// The Weights dialog's slider (ui-settings.md §2.1.1 "Weights"; §1 "Rows": the M3 Expressive slider): a 16 dp track
// with an active part in `primary` and the rest in `secondaryContainer`, a 4 × 44 dp handle with 6 dp gaps, and 4 dp
// stop dots for static fonts. Variable fonts slide continuously, static ones snap to their stops, a single-weight font is
// drawn at 38 % and doesn't move.

internal object WeightSliderMetrics {
    val Height = 44.dp
    val Track = 16.dp
    val Handle = 4.dp
    val Gap = 6.dp
    val Stop = 4.dp
}

@Composable
internal fun FontWeightSlider(
    label: String,
    weight: Int,
    options: FontWeightOptions,
    onSet: (Float) -> Unit,
    onStep: (direction: Int, large: Boolean) -> Unit,
    onEnd: (max: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    testTag: String? = null,
    description: String = "$label weight",
) {
    val colors = MaterialTheme.colorScheme
    val enabled = options !is FontWeightOptions.Single
    val min = options.min.toFloat()
    val max = options.max.toFloat()
    val fraction = if (max > min) ((weight - min) / (max - min)).coerceIn(0f, 1f) else 0f
    val currentOnSet by rememberUpdatedState(onSet)
    val interactionSource = remember { MutableInteractionSource() }
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp)
    fun fromX(x: Float, width: Float) = currentOnSet(min + (x / width).coerceIn(0f, 1f) * (max - min))
    Canvas(
        modifier
            .fillMaxWidth()
            .height(WeightSliderMetrics.Height)
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(weight.toFloat(), min..max.coerceAtLeast(min))
                if (enabled) {
                    setProgress { target ->
                        onSet(target)
                        true
                    }
                } else {
                    disabled()
                }
            }
            .then(
                if (enabled) {
                    Modifier
                        .focusRing(interactionSource, shape)
                        .focusable(interactionSource = interactionSource)
                        .onKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                            when (event.key) {
                                Key.DirectionRight, Key.DirectionUp -> onStep(1, false)
                                Key.DirectionLeft, Key.DirectionDown -> onStep(-1, false)
                                Key.PageUp -> onStep(1, true)
                                Key.PageDown -> onStep(-1, true)
                                Key.MoveHome -> onEnd(false)
                                Key.MoveEnd -> onEnd(true)
                                else -> return@onKeyEvent false
                            }
                            true
                        }
                        .pointerInput(min, max) { detectTapGestures { offset -> fromX(offset.x, size.width.toFloat()) } }
                        .pointerInput(min, max) { detectDragGestures { change, _ -> fromX(change.position.x, size.width.toFloat()) } }
                } else {
                    Modifier
                },
            )
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
    ) {
        val alpha = if (enabled) 1f else 0.38f
        val trackTop = (size.height - WeightSliderMetrics.Track.toPx()) / 2
        val trackHeight = WeightSliderMetrics.Track.toPx()
        val handleX = fraction * size.width
        val gap = WeightSliderMetrics.Gap.toPx() + WeightSliderMetrics.Handle.toPx() / 2
        val outer = CornerRadius(trackHeight / 2)
        val inner = CornerRadius(2.dp.toPx())
        val activeEnd = handleX - gap
        if (activeEnd > 0f) {
            drawPath(
                Path().apply { addRoundRect(RoundRect(0f, trackTop, activeEnd, trackTop + trackHeight, outer, inner, inner, outer)) },
                colors.primary.copy(alpha = alpha),
            )
        }
        val inactiveStart = handleX + gap
        if (inactiveStart < size.width) {
            drawPath(
                Path().apply { addRoundRect(RoundRect(inactiveStart, trackTop, size.width, trackTop + trackHeight, inner, outer, outer, inner)) },
                colors.secondaryContainer.copy(alpha = alpha),
            )
        }
        if (options is FontWeightOptions.Stops && max > min) {
            val radius = WeightSliderMetrics.Stop.toPx() / 2
            options.weights.forEach { stop ->
                val x = (stop - min) / (max - min) * size.width
                if (kotlin.math.abs(x - handleX) < gap) return@forEach
                val color = if (stop < weight) colors.onPrimary else colors.onSecondaryContainer
                drawCircle(color.copy(alpha = alpha), radius, Offset(x.coerceIn(radius * 2, size.width - radius * 2), size.height / 2))
            }
        }
        val handleWidth = WeightSliderMetrics.Handle.toPx()
        drawRoundRect(
            colors.primary.copy(alpha = alpha),
            topLeft = Offset(handleX - handleWidth / 2, 0f),
            size = Size(handleWidth, size.height),
            cornerRadius = CornerRadius(handleWidth / 2),
        )
    }
}
