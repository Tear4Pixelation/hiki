package io.hiki.server.links

import io.hiki.core.markdown.PageLinkInfo
import io.hiki.core.markdown.PageLinkSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.StateView
import io.hiki.core.text.BlockText
import io.hiki.core.text.CaretSide
import io.hiki.core.text.CharId
import io.hiki.core.text.TextDelta

/**
 * The repair of concurrent snapshot refreshes (docs/links.md "Snapshot labels"). An editor relabels a stale default
 * page link with the title it knows when it writes the block, as a text delta that deletes the old label's characters
 * and inserts the title's. When another device already did the same, the server has the title there; this delta's
 * deletes find the old characters gone and its inserts land next to the first title: the label reads it twice (or
 * interleaved).
 *
 * The repair fires only on that exact signature, read from the character ids, for one link of a block written by a
 * `block.textDelta` of the operation:
 * 1. the link is a default link and its label differs from the target's current title (a page not in the trash);
 * 2. the delta inserted characters into the label, and the label **without them** is exactly that title (what was
 *    there before the delta, untouched: the delta deleted none of its visible characters);
 * 3. the delta deleted characters **inside the label that were already deleted** before it (it was replacing an old
 *    label someone else had already replaced; a deliberate edit of the current label deletes visible characters).
 * It then removes the delta's characters from the label (a `block.editText` of the label as the title, committed right
 * after as a server operation, like the comment healing): the label the server already had. So it never writes a title
 * that wasn't there (A23, CanaryLeakTest), never touches a deleted or broken link, a moved one, a custom one, a label
 * someone edited (person, agent, undo), and a new title (a rename in between) is left to the next editor refresh.
 * The repaired label equals the title, so no client refreshes it again (no loop). An operation with a repair is not
 * relayed live (LiveRelayRule: nothing else may be appended); the feed brings both.
 */
internal object ServerLinkSnapshots {
    /** The `block.editText` changes [operation] (applied, writing [rowWrites]) calls for; empty almost always. */
    suspend fun plan(view: StateView, operation: Operation, rowWrites: List<RowWrite>): List<Change> {
        val deltas = HashMap<BlockId, MutableList<TextDelta>>()
        for (change in operation.changes) if (change is Change.BlockTextDelta) deltas.getOrPut(change.blockId) { ArrayList() } += change.delta
        if (deltas.isEmpty()) return emptyList()
        val result = ArrayList<Change>()
        val planned = HashSet<BlockId>()
        for (write in rowWrites) {
            val after = write.after as? Block ?: continue
            val before = write.before as Block? ?: continue
            val blockDeltas = deltas[after.id] ?: continue
            if (after.deleted || before.text == after.text || after.id in planned) continue
            if (!after.text.contains(PAGE_LINK_MARKER)) continue
            // A fenced block (code, math, a database) is typed as plain text there: its link syntax is no link UI.
            if (after.text.startsWith("```") || after.text.startsWith("$$")) continue
            // The block as it is now (a later change of the same operation may have rewritten it).
            val current = view.block(after.id)?.takeIf { !it.deleted && it.text == after.text } ?: continue
            val beforeState = BlockTexts.stateOf(before) ?: continue
            val afterState = BlockTexts.stateOf(current) ?: continue
            val repaired = repairedText(current.text, beforeState, afterState, blockDeltas) { target ->
                view.page(target)?.takeIf { !it.deleted }?.title
            } ?: continue
            planned += current.id
            result += Change.BlockEditText(current.id, repaired, current.textVersion)
        }
        return result
    }

    /** [text] (of [afterState]) with every link that shows the race signature (class comment) relabelled; null if none. */
    internal suspend fun repairedText(
        text: String,
        beforeState: BlockText,
        afterState: BlockText,
        deltas: List<TextDelta>,
        titleOf: suspend (io.hiki.core.model.PageId) -> String?,
    ): String? {
        val inserted = deltas.flatMap { delta -> delta.inserts.map { insert -> Triple(insert.id.replica, insert.id.clock, insert.text.length) } }
        fun insertedByDelta(id: CharId): Boolean = inserted.any { (replica, clock, length) -> id.replica == replica && id.clock >= clock && id.clock < clock + length }
        // Characters the delta deleted that were deleted before it already: where they were in the text now.
        val staleDeletePositions = deltas.flatMap { delta ->
            delta.deletes.flatMap { range ->
                (0 until range.length).mapNotNull { offset ->
                    val id = CharId(range.replica, range.clock + offset)
                    val wasDeleted = beforeState.contains(id) && beforeState.indexOf(id, CaretSide.Before) == beforeState.indexOf(id, CaretSide.After)
                    if (wasDeleted) afterState.indexOf(id, CaretSide.Before) else null
                }
            }
        }
        if (staleDeletePositions.isEmpty() || inserted.isEmpty()) return null
        val ids = afterState.visibleIds()
        if (ids.size != text.length) return null
        val repairs = ArrayList<Pair<PageLinkInfo, String>>()
        for (link in PageLinkSyntax.linksIn(text)) {
            if (link.custom) continue
            val title = titleOf(link.target) ?: continue
            if (link.label == title) continue
            val labelStart = link.raw.start + 1
            val labelEnd = text.indexOf("](", labelStart).takeIf { it in labelStart until link.raw.end } ?: continue
            val labelIndices = labelStart until labelEnd
            if (labelIndices.none { insertedByDelta(ids[it]) }) continue
            val kept = labelIndices.filterNot { insertedByDelta(ids[it]) }.map { text[it] }.joinToString("")
            if (kept != PageLinkSyntax.write(link.target, title, custom = false).substring(1).substringBefore("](")) continue
            if (staleDeletePositions.none { it in labelStart..labelEnd }) continue
            repairs += link to title
        }
        if (repairs.isEmpty()) return null
        return buildString {
            var position = 0
            for ((link, title) in repairs) {
                append(text, position, link.raw.start)
                append(PageLinkSyntax.write(link.target, title, custom = false))
                position = link.raw.end
            }
            append(text, position, text.length)
        }
    }

    private const val PAGE_LINK_MARKER = "hiki:page/"
}
