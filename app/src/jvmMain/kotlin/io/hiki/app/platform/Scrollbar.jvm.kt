package io.hiki.app.platform

import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.v2.ScrollbarAdapter
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

// Kept identical to Scrollbar.wasmJs.kt (the app has no shared jvm+wasm source set).

@Composable
internal actual fun PointerScrollbar(listState: LazyListState, interactionSource: MutableInteractionSource, modifier: Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    // Hidden unless scrolling, hovered or dragged ([rememberScrollbarVisible]); the thumb still takes the pointer.
    val hovered by interactionSource.collectIsHoveredAsState()
    val dragged by interactionSource.collectIsDraggedAsState()
    val alpha = scrollbarVisibleAlpha(
        rememberScrollbarVisible(listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset, engaged = hovered || dragged),
    )
    VerticalScrollbar(
        adapter = remember(listState) { StableLazyListScrollbarAdapter(listState) },
        style = ScrollbarStyle(
            minimalHeight = 24.dp,
            thickness = PointerScrollbarThickness,
            shape = CircleShape,
            hoverDurationMillis = 150,
            unhoverColor = colorScheme.outlineVariant,
            hoverColor = colorScheme.outline,
        ),
        interactionSource = interactionSource,
        modifier = modifier.padding(LocalPointerScrollbarInsets.current).graphicsLayer { this.alpha = alpha },
    )
}

/** Scrollbar adapter over [listState] using [ListSizeEstimator], so the thumb does not jerk across uneven blocks. */
private class StableLazyListScrollbarAdapter(private val listState: LazyListState) : ScrollbarAdapter {
    private val estimator = ListSizeEstimator()
    private var knownWidth = -1

    private fun refresh() {
        val width = listState.layoutInfo.viewportSize.width
        if (width != knownWidth) {
            estimator.clear()
            knownWidth = width
        }
        estimator.observe(listState)
    }

    private val padding: Int get() = listState.layoutInfo.beforeContentPadding + listState.layoutInfo.afterContentPadding

    override val scrollOffset: Double
        get() {
            refresh()
            return (estimator.offsetBefore(listState.firstVisibleItemIndex) + listState.firstVisibleItemScrollOffset).toDouble()
        }

    override val contentSize: Double
        get() {
            refresh()
            return (estimator.totalSize() + padding).toDouble()
        }

    override val viewportSize: Double
        get() = (listState.layoutInfo.viewportSize.height - padding).toDouble()

    override suspend fun scrollTo(scrollOffset: Double) {
        val (index, offset) = estimator.itemAt(scrollOffset.toFloat())
        listState.scrollToItem(index, offset)
    }
}
