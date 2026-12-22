package io.hiki.app.editor

import io.hiki.core.text.Surrogates

/**
 * The field's change list in whole code points (docs/rtc.md §2.3, "Surrogates"). Compose reports a user edit in UTF-16
 * code units: replacing "😀" by "😃" can come as "the low half replaced", which would delete and insert half a pair in
 * the text CRDT. Merged with someone else's concurrent edit of the same emoji (deleting it), that leaves a lone half,
 * which apply rejects (the server never stores one). So an edit whose change touches the inside of a pair is written as
 * one change over whole code points.
 */
internal object CodePointHunks {
    /**
     * [hunks] (in [original]'s offsets, ascending, as the field reports them) when none starts or ends inside a
     * surrogate pair of [original]; otherwise one hunk from the earliest start to the latest end, both moved out of
     * their pairs, replaced by what the edit put there.
     */
    fun of(original: String, hunks: List<RemoteTextPatch.Hunk>): List<RemoteTextPatch.Hunk> {
        if (hunks.none { Surrogates.splitsPair(original, it.start) || Surrogates.splitsPair(original, it.end) }) return hunks
        var result = original
        for (hunk in hunks.asReversed()) {
            if (hunk.start > hunk.end || hunk.end > result.length) return hunks
            result = result.replaceRange(hunk.start, hunk.end, hunk.text)
        }
        var start = hunks.minOf { it.start }
        var end = hunks.maxOf { it.end }
        if (Surrogates.splitsPair(original, start)) start--
        if (Surrogates.splitsPair(original, end)) end++
        val lengthChange = result.length - original.length
        return listOf(RemoteTextPatch.Hunk(start, end, result.substring(start, end + lengthChange)))
    }
}
