package io.hiki.app.platform

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.hiki.app.sidebar.TouchScrollIndicator

/** Touch metrics, as on Android. */
@Composable
internal actual fun PointerScrollbar(listState: LazyListState, interactionSource: MutableInteractionSource, modifier: Modifier) {
    TouchScrollIndicator(listState = listState, modifier = modifier.padding(LocalPointerScrollbarInsets.current))
}
