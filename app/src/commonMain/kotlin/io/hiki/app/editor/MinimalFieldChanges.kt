package io.hiki.app.editor

/**
 * A user edit of the block field narrowed to what it really changed (docs/rtc.md §4.3, "Platform input").
 *
 * Compose's text input sessions on skiko apply every batch of platform edit commands as one whole-text replace:
 * `TextInputSession.skiko.kt` (`platformSpecificTextInputSession`, `onEditCommand`) runs the commands on a copy and
 * then calls `replace(0, length, newValue.text)`, and `TextFieldBuffer.replace` records that as one change over the
 * whole text (`ChangeTracker.trackChange` keeps the range it is given). On the web every keystroke takes this path
 * (`NativeInputEventsProcessor`: `insertText` → `CommitTextCommand`, `deleteContentBackward` → `BackspaceCommand`);
 * on desktop every AWT input-method event does (`DesktopPlatformInput.replaceInputMethodText`: IME, dead keys, and on
 * Linux any typing routed through an input method). Taken as it is, one typed character would delete every character
 * of the block and insert the whole text again under new ids: someone else's caret anchored to an old id jumps,
 * concurrent typing of two people duplicates the block, and their edits stop merging.
 *
 * So each change is trimmed to the part that differs. Where an insertion or deletion could sit at several places
 * (typing "a" next to an "a"), the caret after the edit tells which: the inserted text ends at the caret, a deletion
 * leaves the caret where the text was.
 */
internal object MinimalFieldChanges {
    /**
     * [hunk] of an edit of [original] (in [original]'s offsets) without the characters it kept at its start and end.
     * [caretAfter]: the collapsed caret right after the edit, in the edited text's offsets, when this hunk is the
     * edit's only change; null when unknown.
     */
    fun narrow(original: CharSequence, hunk: RemoteTextPatch.Hunk, caretAfter: Int?): RemoteTextPatch.Hunk {
        if (hunk.start < 0 || hunk.start > hunk.end || hunk.end > original.length) return hunk
        val removedLength = hunk.end - hunk.start
        val inserted = hunk.text
        val shorter = minOf(removedLength, inserted.length)
        if (shorter == 0) return hunk
        var prefix = 0
        while (prefix < shorter && original[hunk.start + prefix] == inserted[prefix]) prefix++
        var suffix = 0
        while (suffix < shorter && original[hunk.end - 1 - suffix] == inserted[inserted.length - 1 - suffix]) suffix++
        val kept = if (prefix + suffix >= shorter) {
            // A pure insertion or deletion: it can sit anywhere from `shorter - suffix` to `prefix` characters in.
            val earliest = shorter - suffix
            val insertedMiddle = inserted.length - shorter
            val fromCaret = caretAfter?.let { caret -> caret - hunk.start - insertedMiddle }
            (fromCaret ?: prefix).coerceIn(earliest, prefix)
        } else {
            prefix
        }
        val keptAtEnd = if (prefix + suffix >= shorter) shorter - kept else suffix
        return RemoteTextPatch.Hunk(hunk.start + kept, hunk.end - keptAtEnd, inserted.substring(kept, inserted.length - keptAtEnd))
    }
}
