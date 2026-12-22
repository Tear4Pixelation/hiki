package io.hiki.app.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics

/*
 * Focus-visible semantics (CSS `:focus-visible`) for the app's own focus indicators: a click focuses a clickable on
 * desktop, but only focus that follows keyboard input shows a ring. The last input decides: a key press switches to
 * keyboard, a pointer press back to pointer.
 */

/** Which kind of input came last (one per window, see [TrackInputModality]). */
@Stable
class InputModality {
    /** True after a key press, false after a pointer press. Starts false: nothing shows a ring before the first key. */
    var keyboard: Boolean by mutableStateOf(false)
        internal set
}

/** The window's [InputModality]; without [TrackInputModality] above, one that never switches to keyboard. */
val LocalInputModality = staticCompositionLocalOf { InputModality() }

/** Whether a focus indicator is drawn (tests read it; it mirrors what [focusVisible] returns). */
val FocusIndicatorVisible = SemanticsPropertyKey<Boolean>("FocusIndicatorVisible")
var SemanticsPropertyReceiver.focusIndicatorVisible by FocusIndicatorVisible

/**
 * Provides an [InputModality] to [content] and keeps it up to date from every key and pointer press inside it. Wrap a
 * window's content (and a popup's or dialog's, which get their input separately) with it.
 */
@Composable
fun TrackInputModality(content: @Composable () -> Unit) {
    val modality = remember { InputModality() }
    CompositionLocalProvider(LocalInputModality provides modality) {
        Box(Modifier.trackInputModality(modality), propagateMinConstraints = true) { content() }
    }
}

/** Feeds this subtree's key and pointer presses into [modality] (it never consumes them). */
fun Modifier.trackInputModality(modality: InputModality): Modifier = this
    .onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown && event.key !in ModifierKeys) modality.keyboard = true
        false
    }
    .pointerInput(modality) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press) modality.keyboard = false
            }
        }
    }

/** Modifier keys alone (e.g. Ctrl before a Ctrl+click) don't switch to keyboard. */
private val ModifierKeys = setOf(
    Key.ShiftLeft, Key.ShiftRight, Key.CtrlLeft, Key.CtrlRight, Key.AltLeft, Key.AltRight, Key.MetaLeft, Key.MetaRight,
)

/** Whether [interactionSource]'s component has focus that should be shown: focused, and the last input was a key. */
@Composable
fun focusVisible(interactionSource: MutableInteractionSource): Boolean {
    val focused by interactionSource.collectIsFocusedAsState()
    return focused && LocalInputModality.current.keyboard
}

/** Records [visible] for tests ([FocusIndicatorVisible]). */
fun Modifier.focusIndicatorSemantics(visible: Boolean): Modifier = semantics { focusIndicatorVisible = visible }
