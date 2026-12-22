package io.hiki.app.editor

import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.ui.text.TextRange
import io.hiki.core.text.Surrogates

/**
 * A keystroke the web's input session placed at an outdated caret, put back at the field's own caret (docs/rtc-r5.md,
 * "Fast typing on the web").
 *
 * Compose's web text input (`DomInputStrategy`, `NativeInputEventsProcessor`, Compose Multiplatform 1.13) collects the
 * DOM's `beforeinput` events and applies them once per animation frame, each `insertText` as
 * `[SetSelectionCommand(target range), CommitTextCommand(data)]`. The target range is the hidden contenteditable's
 * caret when the browser fired the event, and that element is updated from the field's state only later
 * (`updateState`). When the field's state reaches it after the browser has already taken the next key, the next key's
 * range is an older caret: the key lands one character (two with three keys in a frame) before the caret, and every
 * key after it follows the moved caret, so the skipped characters drift to the end of the block. Seen in Chromium at
 * 30 ms per key under load (9 of 10 lines) and at 70 ms (1–2 of 5), on every release since 26.11.3.0; the editor then
 * recorded exactly what the field showed. `deleteContentBackward` takes the same range path.
 *
 * The field's own selection before the edit ([TextFieldBuffer.originalSelection]) is right (the session's commands
 * are applied to it): an edit of the platform (one replace of the whole text) that is a pure insertion, or the
 * deletion of the one character before the caret, somewhere else than at that collapsed caret is done at the caret
 * instead. A real caret move (a click, arrows) reaches the field as an edit of its own before the typing, so it is the
 * original selection by then. Second form (browser log: 21 times in 10 bursts): right after a typed key the session
 * writes the same text again with its older caret one or two characters back (its `selectionchange` path), and the next
 * key went there, unrecognisable; such an edit within [RECENT_TYPING_MILLIS] of typing keeps the field's caret. Hiding
 * the DOM's target ranges instead made it worse (10 of 10 damaged): the session's own caret is just as old. Not during
 * an IME composition, whose commands place text at the composition. Only on the web ([enabled], set by the web's main).
 */
internal object StaleWebCaret {
    var enabled = false

    /**
     * Redoes this buffer's edit at the original caret when it is a keystroke placed at an outdated one (see above).
     * [composing]: the field has a composition. True if it changed the buffer.
     */
    /** When the platform last typed into a field (a selection edit right after it may carry the session's older caret). */
    private var lastTyped: kotlin.time.TimeSource.Monotonic.ValueTimeMark? = null

    fun repair(buffer: TextFieldBuffer, composing: Boolean): Boolean {
        if (!enabled || composing || buffer.changes.changeCount != 1) return false
        val before = buffer.originalSelection
        if (!before.collapsed) return false
        val caret = before.start
        val original = buffer.originalText
        val originalRange = buffer.changes.getOriginalRange(0)
        // Only the platform's input: its commands arrive as one replace of the whole text (MinimalFieldChanges).
        if (originalRange.min != 0 || originalRange.max != original.length) return false
        val after = buffer.selection
        if (!after.collapsed) return false
        val range = buffer.changes.getRange(0)
        val reported = RemoteTextPatch.Hunk(0, original.length, buffer.asCharSequence().substring(range.min, range.max))
        val hunk = MinimalFieldChanges.narrow(original, reported, after.start)
        if (hunk.start == hunk.end && hunk.text.isEmpty()) {
            // The same text written again with a caret one or two characters back, right after typing: the session's
            // older caret (the DOM's selection), not a move of the user's (that comes as a click, an arrow, much later).
            val recent = lastTyped?.let { it.elapsedNow().inWholeMilliseconds < RECENT_TYPING_MILLIS } == true
            if (after.start < caret && caret - after.start <= 2 && recent) {
                buffer.selection = before
                return true
            }
            return false
        }
        if (hunk.start == hunk.end && hunk.text.isNotEmpty()) {
            lastTyped = kotlin.time.TimeSource.Monotonic.markNow()
            // Typed text (never a line break: Enter comes as a key event the field handles at its own caret).
            if (hunk.start == caret || hunk.text.contains('\n') || after.start != hunk.start + hunk.text.length) return false
            buffer.revertAllChanges()
            buffer.replace(caret, caret, hunk.text)
            buffer.selection = TextRange(caret + hunk.text.length)
            return true
        }
        if (hunk.text.isEmpty() && hunk.end > hunk.start) {
            // Backspace: one character (a surrogate pair is one) deleted elsewhere than right before the caret.
            val deleted = hunk.end - hunk.start
            val beforeCaret = if (caret >= 2 && Surrogates.splitsPair(original.toString(), caret - 1)) 2 else 1
            if (hunk.end == caret || caret < beforeCaret || deleted != beforeCaret || after.start != hunk.start) return false
            buffer.revertAllChanges()
            buffer.replace(caret - beforeCaret, caret, "")
            buffer.selection = TextRange(caret - beforeCaret)
            return true
        }
        return false
    }

    /** How long after a typed key a platform selection edit that moves the caret back counts as the session's older caret. */
    private const val RECENT_TYPING_MILLIS = 250L
}
