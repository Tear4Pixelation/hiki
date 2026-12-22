package io.hiki.app.editor

import io.hiki.core.model.DeviceId
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextClocks
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextDeltaResult
import androidx.compose.ui.text.TextRange as FieldRange

/**
 * The inline title's in-memory text CRDT replica (docs/rtc-r5.md §6), the title's counterpart of the active block's
 * replica (docs/rtc.md §4.3): typing becomes ops of this device at once, the debounce only decides when [unemitted] is
 * written as one `page.titleDelta`; remote title edits are integrated and patched into the field.
 *
 * The field shows the stored title exactly ([fieldTextOf]: only "Untitled" shows as the empty field with its
 * placeholder), so field offsets are title offsets. Spaces at the ends are trimmed as an ordinary edit when the title
 * loses focus, not hidden while typing (before live titles the field showed "Hello " and stored "Hello").
 */
internal class TitleReplica(
    /** Exactly what the title field shows ([fieldTextOf]), with character ids. */
    var shown: BlockText,
    /** [shown] plus remote edits held back while an IME composition lasts; null when nothing is held back. */
    var heldBack: BlockText?,
    /** The stored title [unemitted] was made on (to redo it as a diff if its ids can't be integrated). */
    var confirmedTitle: String,
    /** Local edits not emitted yet, in order. Always part of [shown] (and [heldBack]). */
    var unemitted: TextDelta,
) {
    /**
     * The field changed from what [shown] shows to [newFieldText] (caret [caretAfter], collapsed, or null): the edit
     * as minimal ops of [deviceId] with ids from [clocks], also when the platform reported it as a replace of the whole
     * text (the web, desktop input methods: docs/rtc.md §4.3, [MinimalFieldChanges]). False when [shown] doesn't match
     * the field any more (nothing recorded; the caller drops the replica).
     */
    fun recordTyping(newFieldText: String, caretAfter: Int?, deviceId: DeviceId, clocks: TextClocks): Boolean {
        val before = shown.text
        val after = storedTextOf(newFieldText)
        if (before == after) return true
        // Field offsets are title offsets, except for "Untitled" (an empty field): then there is no caret to go by.
        val caret = caretAfter?.takeIf { fieldTextOf(before).length == before.length && newFieldText.length == after.length }
        val hunk = MinimalFieldChanges.narrow(before, RemoteTextPatch.Hunk(0, before.length, after), caret)
        var delta = TextDelta(shown.seedVersion)
        for (whole in CodePointHunks.of(before, listOf(hunk)).asReversed()) {
            if (whole.end > whole.start) delta += shown.delete(whole.start, whole.end - whole.start)
            if (whole.text.isNotEmpty()) delta += shown.insert(deviceId, whole.start, whole.text, clocks)
        }
        if (shown.text != after) return false
        val held = heldBack
        if (held != null && held.applyDelta(delta) !is TextDeltaResult.Applied) heldBack = null
        unemitted += delta
        return true
    }

    companion object {
        /** What the title field shows for the stored [title]: the title itself, empty (the placeholder) for "Untitled". */
        fun fieldTextOf(title: String): String = PageTitleText.displayed(title)

        /** What the field's [fieldText] stores while live titles are typed: the text itself, "Untitled" when empty. */
        fun storedTextOf(fieldText: String): String = fieldText.ifEmpty { PageTitleText.UNTITLED }

        /** True when the field showing [fieldText] means the stored [title]. */
        fun shows(fieldText: String, title: String): Boolean = fieldTextOf(title) == fieldText || storedTextOf(fieldText) == title

        /**
         * [selection] of a field showing [from] mapped to [to] by character ids ([RemoteTextPatch.mapSelection]); a
         * side that shows as the empty field ("Untitled") has no characters to map: the caret goes to the end.
         */
        fun mapSelection(from: BlockText, to: BlockText, selection: FieldRange): FieldRange {
            val toField = fieldTextOf(to.text)
            if (fieldTextOf(from.text).length != from.length || toField.length != to.length) return FieldRange(toField.length)
            return RemoteTextPatch.mapSelection(from, to, selection)
        }

        /** The replaces that turn the field showing [from] into one showing [to] (back to front), by ids where possible. */
        fun hunks(from: BlockText, to: BlockText, fieldText: String): List<RemoteTextPatch.Hunk> {
            val toField = fieldTextOf(to.text)
            if (fieldText != from.text || toField != to.text) return listOf(RemoteTextPatch.Hunk(0, fieldText.length, toField))
            return RemoteTextPatch.hunks(from, to)
        }
    }
}
