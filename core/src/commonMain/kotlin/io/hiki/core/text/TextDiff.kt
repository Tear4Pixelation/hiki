package io.hiki.core.text

/**
 * Deterministic character diff for [BlockText.diffToDelta] (docs/rtc.md §2.4): common prefix and suffix, then
 * Myers' O((N+M)·D) algorithm on the middle. Every replica computing the diff of the same two strings gets the same
 * hunks.
 *
 * Hunks never split a surrogate pair: prefix and suffix stop before one, and Myers runs on **code points** (a
 * surrogate pair is one symbol; a lone surrogate is a symbol of its own), so a hunk boundary always falls between two
 * code points. Offsets in [Hunk] are still UTF-16 code units, like Kotlin strings and [BlockText].
 *
 * Public for the editor's own rewrites of a field (a math block's fences, docs/ui-math.md): it replaces only what the
 * rewrite changes, so the characters the user typed keep their ids and their undo steps.
 */
object TextDiff {
    /** Replace `deleteLength` characters of the old text at [start] by [insertText]. */
    class Hunk(val start: Int, val deleteLength: Int, val insertText: String)

    /**
     * Above this edit distance (in code points) the middle is replaced as one hunk instead (bounds time and the
     * trace's memory, about D² integers). Still correct, just a coarser delta.
     */
    const val MAX_EDIT_DISTANCE: Int = 1_000

    /** The hunks turning [oldText] into [newText], in ascending order of [Hunk.start], non-overlapping. */
    fun hunks(oldText: String, newText: String): List<Hunk> {
        if (oldText == newText) return emptyList()
        val shorter = minOf(oldText.length, newText.length)
        var prefix = 0
        while (prefix < shorter && oldText[prefix] == newText[prefix]) prefix++
        if (prefix > 0 && oldText[prefix - 1].isHighSurrogate()) prefix--
        var suffix = 0
        val maxSuffix = shorter - prefix
        while (suffix < maxSuffix && oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]) suffix++
        if (suffix > 0 && oldText[oldText.length - suffix].isLowSurrogate()) suffix--
        val oldMiddle = CodePoints.of(oldText.substring(prefix, oldText.length - suffix))
        val newMiddle = CodePoints.of(newText.substring(prefix, newText.length - suffix))
        val middleHunks = myers(oldMiddle, newMiddle)
            ?: listOf(Hunk(0, oldMiddle.text.length, newMiddle.text))
        return middleHunks.map { Hunk(it.start + prefix, it.deleteLength, it.insertText) }
    }

    /**
     * A string as code points: [values] per symbol (a surrogate pair combined, a lone surrogate as itself) and
     * [offsets], the UTF-16 offset where each symbol starts (one extra entry: the length).
     */
    private class CodePoints(val text: String, val values: IntArray, val offsets: IntArray) {
        val size: Int get() = values.size

        /** The UTF-16 range of symbols `from until to`. */
        fun units(from: Int, to: Int): Int = offsets[to] - offsets[from]

        companion object {
            fun of(text: String): CodePoints {
                val values = IntArray(text.length)
                val offsets = IntArray(text.length + 1)
                var count = 0
                var index = 0
                while (index < text.length) {
                    val unit = text[index]
                    offsets[count] = index
                    if (unit.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
                        values[count] = 0x10000 + ((unit.code - 0xD800) shl 10) + (text[index + 1].code - 0xDC00)
                        index += 2
                    } else {
                        values[count] = unit.code
                        index++
                    }
                    count++
                }
                offsets[count] = text.length
                return CodePoints(text, values.copyOf(count), offsets.copyOf(count + 1))
            }
        }
    }

    /** Myers diff as hunks (in UTF-16 offsets of the middles), or null when the edit distance exceeds [MAX_EDIT_DISTANCE]. */
    private fun myers(oldText: CodePoints, newText: CodePoints): List<Hunk>? {
        val oldLength = oldText.size
        val newLength = newText.size
        if (oldLength == 0 || newLength == 0) return listOf(Hunk(0, oldText.text.length, newText.text))
        val limit = minOf(oldLength + newLength, MAX_EDIT_DISTANCE)
        val offset = limit + 1
        val furthest = IntArray(2 * limit + 3)
        // trace[d] = furthest x per diagonal k in −(d−1)..(d−1) before step d.
        val trace = ArrayList<IntArray>()
        for (distance in 0..limit) {
            trace.add(
                if (distance == 0) IntArray(0)
                else furthest.copyOfRange(offset - (distance - 1), offset + distance),
            )
            var diagonal = -distance
            while (diagonal <= distance) {
                var x = when {
                    distance == 0 -> 0
                    diagonal == -distance ||
                        (diagonal != distance && furthest[offset + diagonal - 1] < furthest[offset + diagonal + 1]) ->
                        furthest[offset + diagonal + 1]
                    else -> furthest[offset + diagonal - 1] + 1
                }
                var y = x - diagonal
                while (x < oldLength && y < newLength && oldText.values[x] == newText.values[y]) {
                    x++
                    y++
                }
                furthest[offset + diagonal] = x
                if (x >= oldLength && y >= newLength) return backtrack(oldText, newText, trace, distance)
                diagonal += 2
            }
        }
        return null
    }

    private fun backtrack(oldText: CodePoints, newText: CodePoints, trace: List<IntArray>, finalDistance: Int): List<Hunk> {
        // One edit per distance step, in forward order: at (x, y) either insert new[y] or delete old[x].
        val editX = IntArray(finalDistance)
        val editY = IntArray(finalDistance)
        val editIsInsert = BooleanArray(finalDistance)
        var x = oldText.size
        var y = newText.size
        for (distance in finalDistance downTo 1) {
            val previous = trace[distance]
            val base = distance - 1
            val diagonal = x - y
            val previousDiagonal =
                if (diagonal == -distance || (diagonal != distance && previous[base + diagonal - 1] < previous[base + diagonal + 1])) {
                    diagonal + 1
                } else {
                    diagonal - 1
                }
            val previousX = previous[base + previousDiagonal]
            val previousY = previousX - previousDiagonal
            while (x > previousX && y > previousY) {
                x--
                y--
            }
            // Now one step from (previousX, previousY): an insert of new[previousY] or a delete of old[previousX].
            editX[distance - 1] = previousX
            editY[distance - 1] = previousY
            editIsInsert[distance - 1] = x == previousX
            x = previousX
            y = previousY
        }
        // Group contiguous edits into hunks, in code points, then convert to UTF-16 offsets.
        val hunks = ArrayList<Hunk>()
        var hunkStart = -1
        var hunkNewStart = -1
        var deleteCount = 0
        var insertCount = 0
        fun flush() {
            if (hunkStart >= 0) {
                hunks.add(
                    Hunk(
                        start = oldText.offsets[hunkStart],
                        deleteLength = oldText.units(hunkStart, hunkStart + deleteCount),
                        insertText = newText.text.substring(newText.offsets[hunkNewStart], newText.offsets[hunkNewStart + insertCount]),
                    ),
                )
            }
            hunkStart = -1
            deleteCount = 0
            insertCount = 0
        }
        for (i in 0 until finalDistance) {
            val atX = editX[i]
            val atY = editY[i]
            val contiguous = hunkStart >= 0 && atX == hunkStart + deleteCount && atY == hunkNewStart + insertCount
            if (!contiguous) {
                flush()
                hunkStart = atX
                hunkNewStart = atY
            }
            if (editIsInsert[i]) insertCount++ else deleteCount++
        }
        flush()
        return hunks
    }
}
