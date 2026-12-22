package io.hiki.app.editor

import io.hiki.core.model.BlockId

/**
 * Undo grouping of the edits typed into one block (docs/editor.md §4), as other editors do it: one undo never takes much
 * more than expected.
 *
 * - A word typed after a space or line break starts a new step (typing is undone word by word; the pause and a caret
 *   move end a step too, [io.hiki.core.operations.UndoManager]).
 * - Deleting more than one character at once (Ctrl+Backspace, a selection deleted or cut) starts a new step, and so
 *   does typing after such a delete. Further deletes join it.
 * - One character deleted while typing (Backspace or Delete fixing a typo) stays in the typing step; deletes of one
 *   character in a row that did not follow typing are a step of their own, which typing then ends.
 *
 * [deleting]: the step this edit belongs to is a deleting one; [endsWithWhitespace]: the edit typed whitespace last.
 */
internal data class TypingStep(val blockId: BlockId, val deleting: Boolean, val endsWithWhitespace: Boolean) {
    companion object {
        /**
         * The step of the edit [before] → [after] in [blockId], and whether it starts a new undo step after [previous]
         * (the last edit's step in the current undo group, null if the group was broken).
         */
        fun of(blockId: BlockId, before: String, after: String, previous: TypingStep?): Pair<TypingStep, Boolean> {
            val prefix = before.commonPrefixWith(after).length
            val suffix = before.commonSuffixWith(after).length.coerceAtMost(minOf(before.length, after.length) - prefix)
            val inserted = after.substring(prefix, after.length - suffix)
            val deletedLength = before.length - prefix - suffix
            val endsWithWhitespace = inserted.lastOrNull()?.isWhitespace() == true
            val sameBlock = previous?.takeIf { it.blockId == blockId }
            if (inserted.isEmpty() && deletedLength > 0) {
                val bulk = deletedLength > 1
                return when {
                    sameBlock == null -> TypingStep(blockId, deleting = true, endsWithWhitespace = false) to false
                    sameBlock.deleting -> sameBlock to false
                    bulk -> TypingStep(blockId, deleting = true, endsWithWhitespace = false) to true
                    // A typo fixed while typing: still the typing step.
                    else -> sameBlock.copy(endsWithWhitespace = false) to false
                }
            }
            val step = TypingStep(blockId, deleting = false, endsWithWhitespace = endsWithWhitespace)
            val startsWithWhitespace = inserted.firstOrNull()?.isWhitespace() == true
            val newStep = when {
                sameBlock == null -> false
                sameBlock.deleting -> true
                else -> sameBlock.endsWithWhitespace && inserted.isNotEmpty() && !startsWithWhitespace
            }
            return step to newStep
        }
    }
}
