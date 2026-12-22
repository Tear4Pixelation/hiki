package io.hiki.core.text

/**
 * Sequence and word diffs (docs/iterations.md §6): a longest-common-subsequence diff over any tokens, and a word-level
 * text diff built on it. Pure; used by the iteration diff and by the publish review's line diff.
 *
 * Common prefixes and suffixes are trimmed first, so the quadratic table covers only the changed middle; a middle
 * larger than [MAX_CELLS] is reported as one deletion followed by one insertion (still correct, just coarse).
 */
object WordDiff {
    /** One step of a diff: a token kept, deleted (only in the old sequence) or inserted (only in the new one). */
    enum class Op { Same, Deleted, Inserted }

    data class Edit<T>(val op: Op, val token: T)

    /** Largest LCS table (old middle × new middle) computed exactly. */
    const val MAX_CELLS: Long = 4_000_000

    /** The edits turning [old] into [new], in reading order; deletions come before insertions at the same place. */
    fun <T> diff(old: List<T>, new: List<T>): List<Edit<T>> {
        var prefix = 0
        while (prefix < old.size && prefix < new.size && old[prefix] == new[prefix]) prefix++
        var suffix = 0
        while (suffix < old.size - prefix && suffix < new.size - prefix && old[old.size - 1 - suffix] == new[new.size - 1 - suffix]) suffix++
        val oldMiddle = old.subList(prefix, old.size - suffix)
        val newMiddle = new.subList(prefix, new.size - suffix)
        val result = ArrayList<Edit<T>>(old.size + new.size)
        for (i in 0 until prefix) result += Edit(Op.Same, old[i])
        result += middle(oldMiddle, newMiddle)
        for (i in old.size - suffix until old.size) result += Edit(Op.Same, old[i])
        return result
    }

    private fun <T> middle(old: List<T>, new: List<T>): List<Edit<T>> {
        if (old.isEmpty()) return new.map { Edit(Op.Inserted, it) }
        if (new.isEmpty()) return old.map { Edit(Op.Deleted, it) }
        if (old.size.toLong() * new.size.toLong() > MAX_CELLS) {
            return old.map { Edit(Op.Deleted, it) } + new.map { Edit(Op.Inserted, it) }
        }
        val rows = old.size
        val columns = new.size
        // lengths[i][j] = LCS length of old[i..] and new[j..], flattened.
        val lengths = IntArray((rows + 1) * (columns + 1))
        val width = columns + 1
        for (i in rows - 1 downTo 0) {
            for (j in columns - 1 downTo 0) {
                lengths[i * width + j] = if (old[i] == new[j]) {
                    lengths[(i + 1) * width + j + 1] + 1
                } else {
                    maxOf(lengths[(i + 1) * width + j], lengths[i * width + j + 1])
                }
            }
        }
        val edits = ArrayList<Edit<T>>(rows + columns)
        var i = 0
        var j = 0
        while (i < rows && j < columns) {
            when {
                old[i] == new[j] -> { edits += Edit(Op.Same, old[i]); i++; j++ }
                lengths[(i + 1) * width + j] >= lengths[i * width + j + 1] -> { edits += Edit(Op.Deleted, old[i]); i++ }
                else -> { edits += Edit(Op.Inserted, new[j]); j++ }
            }
        }
        while (i < rows) edits += Edit(Op.Deleted, old[i++])
        while (j < columns) edits += Edit(Op.Inserted, new[j++])
        return edits
    }

    /**
     * Splits text into words, runs of whitespace and single punctuation characters, so a diff marks whole words and
     * joining the tokens gives the text back.
     */
    fun tokenize(text: String): List<String> {
        val tokens = ArrayList<String>()
        var start = 0
        var index = 0
        fun classOf(character: Char): Int = when {
            character.isLetterOrDigit() || character == '_' || character.isSurrogate() -> 0
            character.isWhitespace() -> 1
            else -> 2
        }
        while (index < text.length) {
            val current = classOf(text[index])
            index++
            if (current == 2) {
                tokens += text.substring(start, index)
                start = index
                continue
            }
            while (index < text.length && classOf(text[index]) == current) index++
            tokens += text.substring(start, index)
            start = index
        }
        return tokens
    }

    /** One span of a word diff: consecutive tokens with the same [op], joined. */
    data class Span(val text: String, val op: Op)

    /** A word-level diff of two texts, merged into spans; joining the Same+Deleted spans gives [old], Same+Inserted [new]. */
    fun words(old: String, new: String): List<Span> {
        val raw = diff(tokenize(old), tokenize(new))
        // A lone space kept between two changes reads better as part of the change ("~~a b~~ x y", not "~~a~~x ~~b~~y").
        val edits = ArrayList<Edit<String>>(raw.size + 4)
        for ((position, edit) in raw.withIndex()) {
            val between = edit.op == Op.Same && edit.token.isNotEmpty() && edit.token.all { it.isWhitespace() } &&
                position > 0 && position < raw.size - 1 && raw[position - 1].op != Op.Same && raw[position + 1].op != Op.Same
            if (between) {
                edits += Edit(Op.Deleted, edit.token)
                edits += Edit(Op.Inserted, edit.token)
            } else {
                edits += edit
            }
        }
        val spans = ArrayList<Span>()
        // Deletions and insertions at the same place are grouped (all deleted text, then all inserted text).
        var index = 0
        while (index < edits.size) {
            val edit = edits[index]
            if (edit.op == Op.Same) {
                appendSpan(spans, edit.token, Op.Same)
                index++
                continue
            }
            val deleted = StringBuilder()
            val inserted = StringBuilder()
            while (index < edits.size && edits[index].op != Op.Same) {
                if (edits[index].op == Op.Deleted) deleted.append(edits[index].token) else inserted.append(edits[index].token)
                index++
            }
            if (deleted.isNotEmpty()) appendSpan(spans, deleted.toString(), Op.Deleted)
            if (inserted.isNotEmpty()) appendSpan(spans, inserted.toString(), Op.Inserted)
        }
        return spans
    }

    private fun appendSpan(spans: MutableList<Span>, text: String, op: Op) {
        val last = spans.lastOrNull()
        if (last != null && last.op == op) spans[spans.size - 1] = Span(last.text + text, op) else spans += Span(text, op)
    }
}
