package io.hiki.core.editing

import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.CalloutFold
import io.hiki.core.markdown.CalloutType
import io.hiki.core.markdown.Callouts
import io.hiki.core.markdown.Containers
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.ordering.FractionalIndex

/**
 * Edits of quote and callout containers (docs/callouts.md §3, callouts-api.md). Containers are `> ` prefixes on the
 * blocks' texts, so every edit here is a change of block texts plus created or removed blocks, like [BlockEditing].
 */
object ContainerEditing {
    private val marker = BlockSyntax.CONTAINER_MARKER

    /**
     * Block [blockIndex] one container level out (Backspace at its content start, Shift+Tab on a block that is not a
     * nested list item, Enter in an empty quote line). Null at depth 0. [caret] in that block keeps its place in the text.
     */
    fun leave(blocks: List<Block>, blockIndex: Int, caret: Caret? = null): BlockEditResult? {
        val block = blocks[blockIndex]
        val depth = BlockSyntax.of(block.text).containerDepth
        if (depth == 0) return null
        val newText = block.text.substring(marker.length)
        val updated = blocks.toMutableList().also { it[blockIndex] = block.copy(text = newText) }
        val newCaret = if (caret != null && caret.blockId == block.id) caret.copy(offset = (caret.offset - marker.length).coerceAtLeast(0)) else Caret(block.id, BlockSyntax.of(newText).prefixEnd)
        return BlockEditResult(updated, newCaret)
    }

    /**
     * Wraps the blocks [indices] in one more container level. With [callout], also inserts a header block
     * `> [!TYPE]` above the first of them (as id [newHeaderId]) and puts the caret on its title. Each wrapped block keeps
     * its relative depth, so a selection that already holds containers nests them.
     */
    fun wrap(blocks: List<Block>, indices: IntRange, callout: CalloutType? = null, newHeaderId: BlockId? = null): BlockEditResult {
        require(!indices.isEmpty()) { "Nothing to wrap" }
        val updated = blocks.toMutableList()
        // Wrapped blocks share the depth of the shallowest one, plus one.
        val baseDepth = indices.minOf { BlockSyntax.of(blocks[it].text).containerDepth }
        for (index in indices) updated[index] = blocks[index].copy(text = insertLevel(blocks[index].text, baseDepth))
        if (callout == null) {
            val first = updated[indices.first]
            return BlockEditResult(updated, Caret(first.id, BlockSyntax.of(first.text).prefixEnd))
        }
        val headerId = requireNotNull(newHeaderId) { "A callout needs a header id" }
        val first = blocks[indices.first]
        val headerText = Callouts.headerText(baseDepth + 1, callout)
        val header = Block(
            id = headerId,
            pageId = first.pageId,
            // Not `between(…)` of the neighbours: concurrent inserts can leave equal keys (FractionalIndex.nAfter).
            position = FractionalIndex.at(blocks.map { it.position }, indices.first),
            text = headerText,
        )
        updated.add(indices.first, header)
        return BlockEditResult(updated, Caret(headerId, headerText.length))
    }

    /** `> ` added at the container level [depth] of [text] (after its first [depth] levels). */
    private fun insertLevel(text: String, depth: Int): String {
        val at = depth * marker.length
        return text.substring(0, at) + marker + text.substring(at)
    }

    /**
     * Removes the container that starts at block [containerStart] at level [level] (the innermost one starting there by
     * default): its blocks lose that level. A callout's header becomes a paragraph of its title, or disappears if it
     * has none. Null if no such container.
     */
    fun unwrap(blocks: List<Block>, containerStart: Int, level: Int? = null): BlockEditResult? {
        val structure = Containers.structure(blocks.map { it.text })
        val container = structure.getOrNull(containerStart)?.lastOrNull { it.start == containerStart && (level == null || it.level == level) } ?: return null
        val removeAt = (container.level - 1) * marker.length
        val updated = blocks.toMutableList()
        var headerRemoved = false
        for (index in container.start until container.end) {
            val text = blocks[index].text
            val newText = if (index == container.start && container.callout != null) {
                val title = container.callout.title(text)
                if (title.isBlank()) {
                    headerRemoved = true
                    continue
                }
                text.substring(0, removeAt) + title
            } else {
                text.substring(0, removeAt) + text.substring(removeAt + marker.length)
            }
            updated[index] = blocks[index].copy(text = newText)
        }
        if (headerRemoved) updated.removeAt(container.start)
        val caretBlock = updated.getOrNull(container.start) ?: updated.getOrNull(container.start - 1) ?: return BlockEditResult(updated, Caret(blocks[container.start].id, 0))
        return BlockEditResult(updated, Caret(caretBlock.id, BlockSyntax.of(caretBlock.text).prefixEnd))
    }

    /** The callout header [blockIndex] with type [type] (the icon menu); null if it is not a header. */
    fun setCalloutType(blocks: List<Block>, blockIndex: Int, type: CalloutType): List<Block>? {
        val block = blocks[blockIndex]
        val text = Callouts.withType(block.text, type) ?: return null
        return blocks.toMutableList().also { it[blockIndex] = block.copy(text = text) }
    }

    /** The callout header [blockIndex] with default fold [fold] ("Starts collapsed"); null if it is not a header. */
    fun setCalloutFold(blocks: List<Block>, blockIndex: Int, fold: CalloutFold): List<Block>? {
        val block = blocks[blockIndex]
        val text = Callouts.withFold(block.text, fold) ?: return null
        return blocks.toMutableList().also { it[blockIndex] = block.copy(text = text) }
    }

    /**
     * A new callout of [type] after block [afterIndex] (`/callout`, `/note`, …), in the same container as that block:
     * a header (id [headerId]) and an empty body line (id [bodyId]) with the caret in it.
     */
    fun insertCallout(blocks: List<Block>, afterIndex: Int, type: CalloutType, headerId: BlockId, bodyId: BlockId): BlockEditResult {
        val after = blocks[afterIndex]
        val depth = BlockSyntax.of(after.text).containerDepth + 1
        val positions = FractionalIndex.nAfter(blocks.map { it.position }, afterIndex, 2)
        val header = Block(id = headerId, pageId = after.pageId, position = positions[0], text = Callouts.headerText(depth, type))
        val bodyText = Containers.prefix(depth)
        val body = Block(id = bodyId, pageId = after.pageId, position = positions[1], text = bodyText)
        val updated = blocks.toMutableList()
        updated.addAll(afterIndex + 1, listOf(header, body))
        return BlockEditResult(updated, Caret(bodyId, bodyText.length))
    }

    /**
     * The blocks that move with block [blockIndex] (its drag handle): the block and, if it starts a container (a callout's
     * header, a quote's first block), the rest of the outermost container it starts, so a callout moves with its body and
     * nested containers as one unit. Any other block moves alone.
     */
    fun movedUnit(texts: List<String>, blockIndex: Int): IntRange {
        val started = Containers.structure(texts)[blockIndex].firstOrNull { it.start == blockIndex } ?: return blockIndex..blockIndex
        return started.start until started.end
    }

    /**
     * The slot the unit [unit] ([movedUnit]) of [texts] drops into when dropped before the block at [slot] (indices
     * before the move; `texts.size`: at the end). A unit that is a container lands only where it neither swallows the
     * blocks after it (a block at its level or deeper would continue it, unless it is a callout header at its level) nor,
     * for a plain quote, joins the container before it (§2.2): a slot inside such a container snaps to the nearest slot
     * that fits (the earlier one on a tie). Any other unit lands at [slot].
     */
    fun dropSlot(texts: List<String>, unit: IntRange, slot: Int): Int {
        val container = Containers.structure(texts)[unit.first].firstOrNull { it.start == unit.first }
        if (container == null || unit.last + 1 != container.end) return slot
        val syntaxes = texts.map { BlockSyntax.of(it) }
        fun fits(candidate: Int): Boolean {
            if (candidate == unit.first || candidate == unit.last + 1) return true
            val after = syntaxes.getOrNull(candidate)
            val afterFits = after == null || after.containerDepth < container.level ||
                (after.isCalloutHeader && after.containerDepth == container.level)
            if (!afterFits) return false
            if (container.isCallout) return true
            val before = syntaxes.getOrNull(candidate - 1)
            return before == null || before.containerDepth < container.level
        }
        val candidates = (0..texts.size).filter { candidate -> candidate !in unit.first + 1..unit.last && fits(candidate) }
        return candidates.minWith(compareBy<Int> { candidate -> kotlin.math.abs(candidate - slot) }.thenBy { candidate -> candidate })
    }

    /**
     * Moves block [blockIndex] with its unit ([movedUnit]) to [slot] ([dropSlot] decides where it lands): the unit's
     * blocks keep their texts (so their nesting) and order and get new positions between their new neighbours. Null if
     * the unit stays where it is.
     */
    fun move(blocks: List<Block>, blockIndex: Int, slot: Int): List<Block>? {
        if (slot !in 0..blocks.size) return null
        val texts = blocks.map { it.text }
        val unit = movedUnit(texts, blockIndex)
        val target = dropSlot(texts, unit, slot)
        if (target in unit.first..unit.last + 1) return null
        val moved = blocks.subList(unit.first, unit.last + 1)
        val remaining = blocks.filterIndexed { index, _ -> index !in unit }.toMutableList()
        val insertAt = if (target > unit.last) target - moved.size else target
        val positions = FractionalIndex.nAt(remaining.map { it.position }, insertAt, moved.size)
        remaining.addAll(insertAt, moved.mapIndexed { index, block -> block.copy(position = positions[index]) })
        return remaining
    }

    /**
     * Duplicates block [blockIndex] with its unit ([movedUnit]: a callout or quote with its body and nested containers)
     * right below that unit: same texts (so the same nesting), new ids from [newId], positions between the unit and the
     * block after it. The caret goes to the end of the copy's first block. (A plain quote's copy directly below it reads
     * as one quote with it, §2.2.)
     */
    fun duplicate(blocks: List<Block>, blockIndex: Int, newId: () -> BlockId): BlockEditResult {
        val unit = movedUnit(blocks.map { it.text }, blockIndex)
        val originals = blocks.subList(unit.first, unit.last + 1)
        val positions = FractionalIndex.nAfter(blocks.map { it.position }, unit.last, originals.size)
        val copies = originals.mapIndexed { index, original -> Block(newId(), original.pageId, positions[index], original.text) }
        val updated = blocks.toMutableList().also { it.addAll(unit.last + 1, copies) }
        return BlockEditResult(updated, Caret(copies.first().id, copies.first().text.length))
    }
}
