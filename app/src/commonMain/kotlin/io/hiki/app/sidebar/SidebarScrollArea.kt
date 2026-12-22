package io.hiki.app.sidebar

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import io.hiki.app.platform.PointerScrollbar
import io.hiki.app.platform.ScrollbarFadeOutDelayMillis
import io.hiki.app.platform.PointerScrollbarThickness
import io.hiki.app.platform.rememberScrollbarVisible
import io.hiki.app.platform.scrollbarVisibleAlpha

/** Width of the touch scroll indicator's thumb (flush against the rail's edge, like the pointer scrollbar). */
private val TouchIndicatorThickness = 4.dp
private val TouchIndicatorMinThumbHeight = 24.dp

/**
 * Window-space bounds of the sidebar's scrollbars that currently take pointer input. The rail resize zone
 * (app shell) overlaps the rail's trailing edge, where the scrollbars sit; inside these bounds the
 * scrollbar wins, except on the resize pill itself.
 */
internal class ScrollbarHitRegions {
    private val boundsByArea = mutableStateMapOf<String, Rect>()

    fun update(areaKey: String, boundsInWindow: Rect?) {
        if (boundsInWindow == null) boundsByArea.remove(areaKey) else boundsByArea[areaKey] = boundsInWindow
    }

    fun contains(positionInWindow: Offset): Boolean = boundsByArea.values.any { it.contains(positionInWindow) }
}

/**
 * A scrolling part of the expanded rail (the pinned rows, or the "Pages" section). Spans the rail's full
 * width so the scrollbar sits flush against the rail's trailing edge; [content] adds its own horizontal
 * padding.
 *
 * - Pointer: a draggable scrollbar that is shown only while the list scrolls or the thumb is hovered or dragged,
 *   and fades out [ScrollbarFadeOutDelayMillis] later ([rememberScrollbarVisible]).
 * - Touch: no draggable scrollbar; a thin indicator with the same visibility rule.
 */
@Composable
internal fun SidebarScrollArea(
    listState: LazyListState,
    inputKind: InputKind,
    areaKey: String,
    scrollbarHitRegions: ScrollbarHitRegions?,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val scrollbarInteraction = remember { MutableInteractionSource() }
    val canScroll = listState.canScrollForward || listState.canScrollBackward

    Box(modifier) {
        content()
        // matchParentSize: the scrollbar follows the area's height and never makes a wrap-content area
        // (the pinned rows) grow to its maximum.
        Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
            when {
                inputKind == InputKind.Touch -> TouchScrollIndicator(
                    listState = listState,
                    modifier = Modifier.fillMaxHeight().width(TouchIndicatorThickness),
                )
                canScroll -> {
                    DisposableEffect(areaKey, scrollbarHitRegions) {
                        onDispose { scrollbarHitRegions?.update(areaKey, null) }
                    }
                    PointerScrollbar(
                        listState = listState,
                        interactionSource = scrollbarInteraction,
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(PointerScrollbarThickness)
                            .onGloballyPositioned { coordinates ->
                                scrollbarHitRegions?.update(areaKey, coordinates.boundsInWindow())
                            },
                    )
                }
            }
        }
    }
}

/**
 * Touch scroll indicator: a non-interactive thumb that appears while [listState] scrolls and fades out
 * shortly after. Lazy lists only know the sizes of visible items, so the thumb's size and position use
 * the average visible item size (rows and headers differ by a few dp, which is invisible at this scale).
 */
@Composable
internal fun TouchScrollIndicator(listState: LazyListState, modifier: Modifier = Modifier) {
    val indicatorAlpha = scrollbarVisibleAlpha(
        rememberScrollbarVisible(listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset, engaged = listState.isScrollInProgress),
    )
    val thumbColor = MaterialTheme.colorScheme.outline
    Box(
        modifier.drawBehind {
            if (indicatorAlpha == 0f) return@drawBehind
            val layoutInfo = listState.layoutInfo
            val visibleItems = layoutInfo.visibleItemsInfo
            if (visibleItems.isEmpty()) return@drawBehind
            val averageItemSize = visibleItems.sumOf { it.size + layoutInfo.mainAxisItemSpacing }.toFloat() / visibleItems.size
            val viewportHeight = size.height
            val contentHeight = averageItemSize * layoutInfo.totalItemsCount +
                layoutInfo.beforeContentPadding + layoutInfo.afterContentPadding
            if (contentHeight <= viewportHeight) return@drawBehind
            val scrolledDistance = averageItemSize * listState.firstVisibleItemIndex + listState.firstVisibleItemScrollOffset
            val thumbHeight = (viewportHeight * viewportHeight / contentHeight)
                .coerceIn(TouchIndicatorMinThumbHeight.toPx(), viewportHeight)
            val scrollFraction = (scrolledDistance / (contentHeight - viewportHeight)).coerceIn(0f, 1f)
            val thumbTop = scrollFraction * (viewportHeight - thumbHeight)
            drawRoundRect(
                color = thumbColor,
                topLeft = Offset(0f, thumbTop),
                size = Size(size.width, thumbHeight),
                cornerRadius = CornerRadius(size.width / 2),
                alpha = indicatorAlpha,
            )
        },
    )
}
