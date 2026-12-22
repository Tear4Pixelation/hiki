package io.hiki.core.text

/**
 * UTF-16 surrogate pairs in block text (docs/rtc.md §2.3, "Surrogates"). A lone surrogate is not valid Unicode: the
 * server's SQLite (UTF-8) stores it as `?`, so the text the server keeps would differ from every client's. Apply rejects
 * a write that would leave more lone surrogates than the text had (`BlockTexts`), and every local writer edits whole
 * code points (the diff runs on code points, the editor widens its field changes to them), so a correct client never
 * gets there: two code-point edits merged by the CRDT can't split a pair (a pair is inserted and deleted together, and
 * no one names its high half as an origin with its low half to the right).
 */
object Surrogates {
    /** The number of surrogates in [text] that are not part of a high-low pair. */
    fun unpairedCount(text: CharSequence): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val char = text[i]
            if (char.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                i += 2
                continue
            }
            if (char.isSurrogate()) count++
            i++
        }
        return count
    }

    /** True when [index] (0..length) falls between the two halves of a surrogate pair of [text]. */
    fun splitsPair(text: CharSequence, index: Int): Boolean =
        index > 0 && index < text.length && text[index - 1].isHighSurrogate() && text[index].isLowSurrogate()
}
