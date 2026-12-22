package io.hiki.app.search

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** The overlay scrollbar's measurements (spec "Scrollbar"). */
internal object SearchScrollbarMetrics {
    val RestWidth: Dp = 4.dp
    val ActiveWidth: Dp = 6.dp
    const val RestAlpha: Float = 0.24f
    const val HoverAlpha: Float = 0.40f
    const val DragAlpha: Float = 0.64f

    /** The thumb's right edge from the surface's right edge, in a 12 dp hit area that ends 4 dp from it (the reference). */
    val EndInset: Dp = 6.dp
    val HitWidth: Dp = 12.dp
    val HitEndInset: Dp = 4.dp
    val TrackTop: Dp = 8.dp

    /** Outer corner ÷ 2 + 4 dp = 18 dp: the thumb never meets the curve. */
    val TrackBottom: Dp = SearchMetrics.OuterCorner / 2 + 4.dp
    val MinimumThumb: Dp = 32.dp
}

/** Where the thumb is and how long, in pixels along the track; null when the list does not overflow. */
internal data class ThumbGeometry(val offset: Float, val length: Float, val scrollPerTrackPixel: Float)

/**
 * The thumb for a list showing [viewport] of [content] pixels, scrolled by [scrolled], on a [track] long track: length
 * proportional to the visible fraction, at least [minimumThumb].
 */
internal fun thumbGeometry(content: Float, viewport: Float, scrolled: Float, track: Float, minimumThumb: Float): ThumbGeometry? {
    val overflow = content - viewport
    if (overflow <= 1f || track <= 0f) return null
    val length = maxOf(minimumThumb, track * viewport / content).coerceAtMost(track)
    val travel = track - length
    val offset = if (travel <= 0f) 0f else travel * (scrolled / overflow).coerceIn(0f, 1f)
    return ThumbGeometry(offset, length, if (travel <= 0f) 0f else overflow / travel)
}

/**
 * An overlay scrollbar over the results surface ([modifier] gives it the surface's size): drawn over the rows, taking no
 * space, only when the list overflows, and only while it scrolls or the thumb is hovered or dragged
 * ([io.hiki.app.platform.rememberScrollbarVisible]). 4 dp, 6 dp on hover and while dragged; dragging scrolls proportionally.
 */
@Composable
internal fun SearchScrollbar(
    listState: LazyListState,
    modifier: Modifier = Modifier,
    /** The surface's content colour (the page properties' type dropdown: `onTertiaryContainer`). */
    thumbColor: Color = MaterialTheme.colorScheme.onSurface,
    trackTopInset: Dp = SearchScrollbarMetrics.TrackTop,
    trackBottomInset: Dp = SearchScrollbarMetrics.TrackBottom,
) {
    val density = LocalDensity.current
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    var isDragging by remember { mutableStateOf(false) }
    val width by animateDpAsState(
        if (isHovered || isDragging) SearchScrollbarMetrics.ActiveWidth else SearchScrollbarMetrics.RestWidth,
        motionScheme.fastSpatialSpec(),
    )
    val visible = io.hiki.app.platform.rememberScrollbarVisible(
        listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset,
        engaged = isHovered || isDragging,
    )
    val alpha by animateFloatAsState(
        when {
            !visible -> 0f
            isDragging -> SearchScrollbarMetrics.DragAlpha
            isHovered -> SearchScrollbarMetrics.HoverAlpha
            else -> SearchScrollbarMetrics.RestAlpha
        },
        motionScheme.fastEffectsSpec(),
    )
    BoxWithConstraints(modifier) {
        val trackTop = with(density) { trackTopInset.toPx() }
        val track = with(density) { (maxHeight - trackTopInset - trackBottomInset).toPx() }
        val minimumThumb = with(density) { SearchScrollbarMetrics.MinimumThumb.toPx() }
        val geometry by remember(track, minimumThumb) {
            derivedStateOf {
                val info = listState.layoutInfo
                val visible = info.visibleItemsInfo
                if (visible.isEmpty()) return@derivedStateOf null
                val viewport = (info.viewportEndOffset - info.viewportStartOffset).toFloat()
                // Rows differ in height (headers, one- and two-line rows): estimate from the rows laid out.
                val averageSize = visible.sumOf { it.size }.toFloat() / visible.size
                val content = if (visible.size == info.totalItemsCount) {
                    (visible.last().offset + visible.last().size - visible.first().offset).toFloat()
                } else {
                    averageSize * info.totalItemsCount
                }
                val scrolled = listState.firstVisibleItemIndex * averageSize + listState.firstVisibleItemScrollOffset
                thumbGeometry(content, viewport, scrolled, track, minimumThumb)
            }
        }
        val thumb = geometry ?: return@BoxWithConstraints
        val hitWidth = SearchScrollbarMetrics.HitWidth
        val hitEndInset = SearchScrollbarMetrics.HitEndInset
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .offset { IntOffset(-hitEndInset.roundToPx(), (trackTop + thumb.offset).roundToInt()) }
                .size(hitWidth, with(density) { thumb.length.toDp() })
                .hoverable(interactionSource)
                .pointerInput(listState, thumb.scrollPerTrackPixel) {
                    detectVerticalDragGestures(
                        onDragStart = { isDragging = true },
                        onDragEnd = { isDragging = false },
                        onDragCancel = { isDragging = false },
                    ) { change, dragAmount ->
                        change.consume()
                        listState.dispatchRawDelta(dragAmount * thumb.scrollPerTrackPixel)
                    }
                },
        ) {
            Canvas(Modifier.matchParentSize()) {
                val thumbWidth = width.toPx()
                // The thumb's right edge stays [EndInset] from the surface's edge as it widens to the left.
                val right = size.width - (SearchScrollbarMetrics.EndInset - hitEndInset).toPx()
                drawRoundRect(
                    color = thumbColor.copy(alpha = alpha),
                    topLeft = Offset(right - thumbWidth, 0f),
                    size = Size(thumbWidth, size.height),
                    cornerRadius = CornerRadius(thumbWidth / 2),
                )
            }
        }
    }
}
