package io.hiki.app.editor

import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription

/**
 * An interaction source that tells a late collector the focus it missed.
 *
 * The editor focuses a block's field synchronously while the field is first composed (docs/editor.md: keys typed right
 * after Enter must not arrive while nothing has focus). The field's focus node then emits [FocusInteraction.Focus]
 * before BasicTextField has started collecting its interaction source (that collection starts in an effect, a frame
 * later). A plain [MutableInteractionSource] drops interactions nobody collects yet, so BasicTextField never learned it
 * was focused and drew no caret, although the field had focus and took the keys typed.
 *
 * This source remembers the focus that has not ended yet and hands it to every collector as it subscribes.
 */
internal class FocusReplayingInteractionSource : MutableInteractionSource {
    private val liveInteractions = MutableSharedFlow<Interaction>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** The focus emitted last that no [FocusInteraction.Unfocus] has ended yet. */
    private var currentFocus: FocusInteraction.Focus? = null

    override val interactions: Flow<Interaction> =
        liveInteractions.onSubscription { currentFocus?.let { focus -> emit(focus) } }

    override suspend fun emit(interaction: Interaction) {
        remember(interaction)
        liveInteractions.emit(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        remember(interaction)
        return liveInteractions.tryEmit(interaction)
    }

    private fun remember(interaction: Interaction) {
        when (interaction) {
            is FocusInteraction.Focus -> currentFocus = interaction
            is FocusInteraction.Unfocus -> if (interaction.focus === currentFocus) currentFocus = null
        }
    }
}
