package io.hiki.app.platform

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Width of the pointer scrollbar (thumb and track); it sits flush against the rail's trailing edge. */
internal val PointerScrollbarThickness: Dp = 6.dp

/**
 * A draggable vertical scrollbar for a sidebar list, [PointerScrollbarThickness] wide, with no padding of
 * its own. Desktop and web use Compose's `VerticalScrollbar`; Android has none and never uses pointer
 * metrics, so it draws the touch indicator instead. Drags of the thumb are reported to [interactionSource].
 */
@Composable
internal expect fun PointerScrollbar(listState: LazyListState, interactionSource: MutableInteractionSource, modifier: Modifier)

/**
 * Space kept free around a [PointerScrollbar]'s track. The shell's content pane provides 4 dp at the end and its
 * corner radius at the bottom (ui-sidebar.md "Content pane"), so the content's scrollbar stays clear of the pane's
 * rounded corner; elsewhere none.
 */
internal val LocalPointerScrollbarInsets = staticCompositionLocalOf { PaddingValues(0.dp) }

/** How long a scrollbar stays after scrolling stopped (and the pointer left its thumb) before it fades out. */
internal const val ScrollbarFadeOutDelayMillis = 800L

/**
 * The one visibility rule of every scrollbar in the app (overlay thumbs that never reserve space): hidden by default,
 * shown while the content scrolls ([scrollPosition] changes: any value that differs when the scroll position does,
 * so wheel and key scrolling count too), and while the pointer hovers or drags the thumb ([engaged]); it fades out
 * [ScrollbarFadeOutDelayMillis] after the last of these. The first position seen (the list appearing) shows nothing.
 */
@Composable
internal fun rememberScrollbarVisible(scrollPosition: Any?, engaged: Boolean): Boolean {
    var visible by remember { mutableStateOf(false) }
    var firstPosition by remember { mutableStateOf(true) }
    LaunchedEffect(scrollPosition, engaged) {
        val appeared = firstPosition
        firstPosition = false
        if (engaged) {
            visible = true
        } else if (!appeared) {
            visible = true
            delay(ScrollbarFadeOutDelayMillis)
            visible = false
        }
    }
    return engaged || visible
}

/** The fade of a scrollbar's [visible] (see [rememberScrollbarVisible]), 1 shown and 0 hidden. */
@Composable
internal fun scrollbarVisibleAlpha(visible: Boolean): Float =
    animateFloatAsState(if (visible) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec()).value
