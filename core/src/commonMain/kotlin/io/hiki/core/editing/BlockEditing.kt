package io.hiki.core.editing

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.Containers
import io.hiki.core.markdown.MarkdownBlocks
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.ordering.FractionalIndex

/** A cursor position inside a block's raw text. */
data class Caret(val blockId: BlockId, val offset: Int)

/** Blocks of one page in display order, plus where the cursor ends up. */
data class BlockEditResult(val blocks: List<Block>, val caret: Caret)

/**
 * Structural edits on the ordered block list of one page. Pure functions: the input list is never modified.
 * New blocks get fractional positions between their neighbours, so no other block is renumbered.
 *
 * Block kinds are Markdown-native ([BlockSyntax]): every edit here is a change of block texts plus created or
 * removed blocks, so it maps onto `block.editText`, `block.create` and `block.delete` (docs/operations.md §1.2).
 */
object BlockEditing {
    /** Converts Windows (`\r\n`) and classic Mac (`\r`) line breaks to `\n`. */
    private fun normalizeLineBreaks(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

    /** True if pasting [text] creates more than one block (consistent with [insertText]). */
    fun containsBlockSeparator(text: String): Boolean = pastedBlocks(text).size > 1

    /**
     * Splits pasted Markdown into block texts ([MarkdownBlocks.split]): blank lines and lines that start a block of their
     * own separate blocks, fenced code and math stay one block, pipe rows stay together, and blockquotes and callouts
     * become container blocks (docs/callouts.md §4).
     */
    fun pastedBlocks(text: String): List<String> = MarkdownBlocks.split(text)

    /**
     * Enter with the text selection `[selectionStart, selectionEnd)` in block [blockIndex]: deletes the selection, then
     * splits the block ([split]); in a code or math block it inserts a line break instead ([enterInCodeBlock]).
     */
    fun enter(blocks: List<Block>, blockIndex: Int, selectionStart: Int, selectionEnd: Int, newBlockId: BlockId): BlockEditResult {
        val block = blocks[blockIndex]
        val withoutSelection = if (selectionStart == selectionEnd) {
            blocks
        } else {
            blocks.replaceAt(blockIndex, block.copy(text = block.text.removeRange(selectionStart, selectionEnd)))
        }
        val syntax = BlockSyntax.of(withoutSelection[blockIndex].text)
        return if (syntax.kind.isFenced) {
            enterInCodeBlock(withoutSelection, blockIndex, selectionStart, newBlockId)
        } else {
            split(withoutSelection, blockIndex, selectionStart, newBlockId)
        }
    }

    /**
     * Enter: split the block at [offset]. A list item continues the list in the new block (same indentation, the
     * next number, an unchecked box). Enter in an empty list item ends the list instead: a nested item moves one
     * level out, a top-level item becomes an empty paragraph. The prefix is never cut in half: an offset inside it
     * splits after it.
     *
     * Inside a quote or callout (docs/callouts.md §3) the new block keeps the container prefix; Enter at the end of a
     * callout header starts its body. Enter in an empty quote line leaves one level, and an empty list item inside a
     * container ends the list into an empty quote line.
     */
    fun split(blocks: List<Block>, blockIndex: Int, offset: Int, newBlockId: BlockId): BlockEditResult {
        val block = blocks[blockIndex]
        val text = block.text
        val syntax = BlockSyntax.of(text)
        val container = text.substring(0, syntax.containerPrefixLength)
        if (syntax.kind.isListItem && syntax.isEmpty) {
            val endedText = if (syntax.indentLevel > 0) outdentedText(text, syntax) else container
            val updated = blocks.replaceAt(blockIndex, block.copy(text = endedText))
            return BlockEditResult(updated, Caret(block.id, BlockSyntax.of(endedText).prefixEnd))
        }
        if (syntax.kind == BlockKind.Quote && syntax.callout == null && syntax.isEmpty) {
            val endedText = Containers.prefix(syntax.containerDepth - 1)
            return BlockEditResult(blocks.replaceAt(blockIndex, block.copy(text = endedText)), Caret(block.id, endedText.length))
        }
        val splitAt = if (offset in 1 until syntax.prefixEnd) syntax.prefixEnd else offset
        val continuation = when {
            splitAt < syntax.prefixEnd -> ""
            syntax.kind.isListItem -> continuationPrefix(text, syntax)
            else -> container
        }
        val newBlock = newBlockAfter(blocks, blockIndex, newBlockId, continuation + text.substring(splitAt))
        val updated = blocks.toMutableList()
        // Splitting before the prefix leaves an empty block of the same container above.
        updated[blockIndex] = block.copy(text = if (splitAt == 0) container else text.substring(0, splitAt))
        updated.add(blockIndex + 1, newBlock)
        return BlockEditResult(updated, Caret(newBlockId, continuation.length))
    }

    /**
     * Enter inside a code or math block (docs/editor.md):
     * - at the end of a fence that has no content yet (only "```lang" or "$$"): closes the fence and puts the caret on
     *   the empty line between;
     * - in a single-line math block `$$x$$`: after its closing `$$` leaves it like Ctrl+Enter; elsewhere turns it into
     *   the fenced form with a line break at the caret;
     * - on an empty last line of the code: leaves the code block, removing that line, and continues in a new
     *   paragraph below (so "Enter, Enter" at the end of the code exits, like Notion);
     * - otherwise: inserts a line break.
     */
    fun enterInCodeBlock(blocks: List<Block>, blockIndex: Int, offset: Int, newBlockId: BlockId): BlockEditResult {
        val block = blocks[blockIndex]
        val text = block.text
        val syntax = BlockSyntax.of(text)
        if (syntax.isSingleLineMathBlock) {
            if (offset >= text.length) return exitCodeBlock(blocks, blockIndex, newBlockId)
            val source = text.substring(syntax.prefixEnd, syntax.suffixStart)
            val breakAt = offset.coerceIn(syntax.prefixEnd, syntax.suffixStart) - syntax.prefixEnd
            val opening = text.substring(0, syntax.containerPrefixLength) + BlockSyntax.MATH_FENCE + "\n"
            val expanded = opening + source.substring(0, breakAt) + "\n" + source.substring(breakAt) + "\n" + BlockSyntax.MATH_FENCE
            return BlockEditResult(blocks.replaceAt(blockIndex, block.copy(text = expanded)), Caret(block.id, opening.length + breakAt + 1))
        }
        if (!text.contains('\n') && offset == text.length) {
            val closed = text + "\n\n" + syntax.kind.fence
            return BlockEditResult(blocks.replaceAt(blockIndex, block.copy(text = closed)), Caret(block.id, text.length + 1))
        }
        val lineStart = if (offset == 0) 0 else text.lastIndexOf('\n', offset - 1) + 1
        val lineEnd = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
        val onEmptyLastLine = lineStart == lineEnd && lineStart >= syntax.prefixEnd && lineEnd == syntax.suffixStart
        if (onEmptyLastLine && lineStart > 0) {
            val withoutLine = text.removeRange(lineStart - 1, lineStart)
            return exitCodeBlock(blocks.replaceAt(blockIndex, block.copy(text = withoutLine)), blockIndex, newBlockId)
        }
        val withBreak = text.substring(0, offset) + "\n" + text.substring(offset)
        return BlockEditResult(blocks.replaceAt(blockIndex, block.copy(text = withBreak)), Caret(block.id, offset + 1))
    }

    /**
     * Ctrl+Enter in a code or math block (or the second Enter, see [enterInCodeBlock]): a new empty paragraph below it,
     * in the same container.
     */
    fun exitCodeBlock(blocks: List<Block>, blockIndex: Int, newBlockId: BlockId): BlockEditResult {
        val text = blocks[blockIndex].text
        val container = text.substring(0, BlockSyntax.of(text).containerPrefixLength)
        val updated = blocks.toMutableList()
        updated.add(blockIndex + 1, newBlockAfter(blocks, blockIndex, newBlockId, container))
        return BlockEditResult(updated, Caret(newBlockId, container.length))
    }

    /**
     * Backspace at offset 0: append this block to the previous one. The appended block loses its
     * prefix (`# `, `- `) unless the previous block is empty, in which case the block simply takes its place.
     * Special blocks ([merge]): a divider is removed, a code or math block is never joined with text. An empty code or
     * math block turns into an empty paragraph in place (inside a container, an empty line of it).
     */
    fun mergeWithPrevious(blocks: List<Block>, blockIndex: Int): BlockEditResult? {
        emptyFencedToParagraph(blocks, blockIndex)?.let { return it }
        containerBackspace(blocks, blockIndex)?.let { return it }
        if (blockIndex <= 0) return null
        return merge(blocks, blockIndex - 1, backwards = true)
    }

    private fun emptyFencedToParagraph(blocks: List<Block>, blockIndex: Int): BlockEditResult? {
        val block = blocks[blockIndex]
        val syntax = BlockSyntax.of(block.text)
        if (!syntax.kind.isFenced || !syntax.isEmpty) return null
        val container = block.text.substring(0, syntax.containerPrefixLength)
        return BlockEditResult(blocks.replaceAt(blockIndex, block.copy(text = container)), Caret(block.id, container.length))
    }

    /**
     * Backspace at the content start inside a container (docs/callouts.md §3): a callout header becomes a quote line of
     * its title; the first block of a container leaves one level. Null elsewhere (an ordinary merge).
     */
    private fun containerBackspace(blocks: List<Block>, blockIndex: Int): BlockEditResult? {
        val block = blocks[blockIndex]
        val syntax = BlockSyntax.of(block.text)
        if (syntax.containerDepth == 0) return null
        val header = syntax.callout
        if (header != null) {
            val container = block.text.substring(0, syntax.containerPrefixLength)
            val updated = blocks.replaceAt(blockIndex, block.copy(text = container + header.title(block.text)))
            return BlockEditResult(updated, Caret(block.id, container.length))
        }
        val previous = blocks.getOrNull(blockIndex - 1)?.let { BlockSyntax.of(it.text) }
        val firstInContainer = previous == null || previous.containerDepth < syntax.containerDepth ||
            (previous.callout != null && previous.containerDepth == syntax.containerDepth)
        return if (firstInContainer) ContainerEditing.leave(blocks, blockIndex) else null
    }

    /** Delete at the end: append the next block to this one (special blocks as in [mergeWithPrevious]). */
    fun mergeWithNext(blocks: List<Block>, blockIndex: Int): BlockEditResult? {
        if (blockIndex >= blocks.lastIndex) return null
        return merge(blocks, blockIndex, backwards = false)
    }

    /**
     * Joins blocks [firstIndex] and `firstIndex + 1`. An empty block or a divider on either side is simply removed. A
     * code or math block is never joined with another block (its fences would break): the blocks stay as they are and only
     * the caret moves to the other block ([backwards]: Backspace in the second block).
     */
    private fun merge(blocks: List<Block>, firstIndex: Int, backwards: Boolean): BlockEditResult {
        val first = blocks[firstIndex]
        val second = blocks[firstIndex + 1]
        val firstSyntax = BlockSyntax.of(first.text)
        val secondSyntax = BlockSyntax.of(second.text)
        fun removing(index: Int, caret: Caret) = BlockEditResult(blocks.toMutableList().also { it.removeAt(index) }, caret)
        return when {
            first.text.isEmpty() || firstSyntax.kind == BlockKind.Divider -> removing(firstIndex, Caret(second.id, 0))
            second.text.isEmpty() || secondSyntax.kind == BlockKind.Divider ->
                removing(firstIndex + 1, Caret(first.id, firstSyntax.suffixStart))
            // A table is never joined either: its kind needs `|` first and its text is rows, not a paragraph.
            firstSyntax.kind.isFenced || secondSyntax.kind.isFenced || firstSyntax.kind.isAtomic || secondSyntax.kind.isAtomic -> {
                val caret = if (backwards) Caret(first.id, firstSyntax.suffixStart) else Caret(second.id, secondSyntax.prefixEnd)
                BlockEditResult(blocks, caret)
            }
            else -> {
                val updated = blocks.toMutableList()
                updated[firstIndex] = first.copy(text = first.text + second.text.substring(secondSyntax.prefixEnd))
                updated.removeAt(firstIndex + 1)
                BlockEditResult(updated, Caret(first.id, first.text.length))
            }
        }
    }

    /**
     * Tab ([outdent] false) or Shift+Tab on the list items among [blockIndices], together with the items nested
     * below them (each moves one level, two spaces). Indenting is allowed only one level deeper than the list item
     * above the first one (Notion's rule); otherwise, or if nothing is a list item, returns null. [caret] moves with
     * its block's text. An indented numbered item is renumbered to 1, so a new nested list counts from 1.
     */
    fun indent(blocks: List<Block>, blockIndices: IntRange, outdent: Boolean, caret: Caret?): BlockEditResult? {
        val syntaxes = blocks.map { BlockSyntax.of(it.text) }
        val selectedItems = blockIndices.filter { syntaxes[it].kind.isListItem }
        if (selectedItems.isEmpty()) return null
        val firstDepth = syntaxes[selectedItems.first()].containerDepth
        if (!outdent) {
            val first = selectedItems.first()
            val above = syntaxes.getOrNull(first - 1)
            // Lists nest within one container only (docs/callouts.md §3).
            val maximumLevel = if (above != null && above.kind.isListItem && above.containerDepth == firstDepth) above.indentLevel + 1 else 0
            if (syntaxes[first].indentLevel + 1 > maximumLevel) return null
        }
        val affected = LinkedHashSet(selectedItems)
        val baseLevel = selectedItems.minOf { syntaxes[it].indentLevel }
        var next = blockIndices.last + 1
        while (next < blocks.size && syntaxes[next].kind.isListItem && syntaxes[next].containerDepth == firstDepth && syntaxes[next].indentLevel > baseLevel) {
            affected.add(next)
            next++
        }
        val updated = blocks.toMutableList()
        var caretShift = 0
        var changed = false
        for (index in affected) {
            val syntax = syntaxes[index]
            val text = blocks[index].text
            // The indentation goes after the container prefix (`> ` per level).
            val container = syntax.containerPrefixLength
            val newText = when {
                // A numbered item starts a nested run, which counts from 1 (ListNumbering takes a run's first number).
                !outdent && syntax.kind == BlockKind.NumberedItem && index in selectedItems ->
                    text.substring(0, container) + BlockSyntax.INDENT_UNIT + text.substring(container, syntax.indentationLength) + "1. " + text.substring(syntax.prefixEnd)
                !outdent -> text.substring(0, container) + BlockSyntax.INDENT_UNIT + text.substring(container)
                syntax.indentationSpaces > 0 -> outdentedText(text, syntax)
                else -> continue
            }
            updated[index] = blocks[index].copy(text = newText)
            changed = true
            if (caret != null && blocks[index].id == caret.blockId) caretShift = newText.length - text.length
        }
        if (!changed) return null
        val newCaret = caret?.let { it.copy(offset = (it.offset + caretShift).coerceAtLeast(0)) } ?: Caret(blocks[selectedItems.first()].id, 0)
        return BlockEditResult(updated, newCaret)
    }

    /** Ticks or unticks the checkbox item [blockIndex]; null if it is not a checkbox item. */
    fun toggleCheckbox(blocks: List<Block>, blockIndex: Int): List<Block>? {
        val block = blocks[blockIndex]
        val syntax = BlockSyntax.of(block.text)
        if (syntax.kind != BlockKind.Checkbox) return null
        // The marker is "- [ ] ": the box's state is its fourth character.
        val stateOffset = syntax.indentationLength + 3
        val newState = if (syntax.checked) ' ' else 'x'
        val text = block.text.substring(0, stateOffset) + newState + block.text.substring(stateOffset + 1)
        return blocks.replaceAt(blockIndex, block.copy(text = text))
    }

    /** Orders two carets by document position. */
    fun ordered(blocks: List<Block>, first: Caret, second: Caret): Pair<Caret, Caret> {
        val firstIndex = blocks.indexOfFirst { it.id == first.blockId }
        val secondIndex = blocks.indexOfFirst { it.id == second.blockId }
        val firstIsEarlier = firstIndex < secondIndex || (firstIndex == secondIndex && first.offset <= second.offset)
        return if (firstIsEarlier) first to second else second to first
    }

    /**
     * Markdown for the range between two carets ([MarkdownBlocks.join]): blocks a blank line apart, blocks in quotes and
     * callouts with `> ` on every line, so pasting it back gives the same blocks (docs/callouts.md §4).
     */
    fun copyRange(blocks: List<Block>, from: Caret, to: Caret): String {
        val (start, end) = ordered(blocks, from, to)
        val startIndex = blocks.indexOfFirst { it.id == start.blockId }
        val endIndex = blocks.indexOfFirst { it.id == end.blockId }
        if (startIndex == endIndex) return blocks[startIndex].text.substring(start.offset, end.offset)
        val parts = ArrayList<String>()
        parts.add(blocks[startIndex].text.substring(start.offset))
        for (index in startIndex + 1 until endIndex) parts.add(blocks[index].text)
        parts.add(blocks[endIndex].text.substring(0, end.offset))
        return MarkdownBlocks.join(parts, tightLists = false, skipBlank = false)
    }

    /** Deletes the range between two carets, joining the first and last block. */
    fun deleteRange(blocks: List<Block>, from: Caret, to: Caret): BlockEditResult {
        val (start, end) = ordered(blocks, from, to)
        val startIndex = blocks.indexOfFirst { it.id == start.blockId }
        val endIndex = blocks.indexOfFirst { it.id == end.blockId }
        val first = blocks[startIndex]
        val last = blocks[endIndex]
        val joined = first.text.substring(0, start.offset) + last.text.substring(end.offset)
        val updated = blocks.toMutableList()
        updated[startIndex] = first.copy(text = joined)
        for (index in endIndex downTo startIndex + 1) updated.removeAt(index)
        return BlockEditResult(updated, start)
    }

    /**
     * Inserts pasted text at [at]. Text that holds several blocks ([pastedBlocks]) becomes several blocks; otherwise
     * it is inserted as plain text into the current block. Inside a code or math block, text is always inserted as it is.
     */
    fun insertText(blocks: List<Block>, at: Caret, pasted: String, newBlockId: () -> BlockId): BlockEditResult {
        val blockIndex = blocks.indexOfFirst { it.id == at.blockId }
        val block = blocks[blockIndex]
        val head = block.text.substring(0, at.offset)
        val tail = block.text.substring(at.offset)
        val syntax = BlockSyntax.of(block.text)
        val insideCode = syntax.kind.isFenced && at.offset >= syntax.prefixEnd && at.offset <= syntax.suffixStart
        val parts = if (insideCode) listOf(normalizeLineBreaks(pasted)) else pastedBlocks(pasted)
        if (parts.size <= 1) {
            val inserted = parts.firstOrNull().orEmpty()
            val updated = blocks.replaceAt(blockIndex, block.copy(text = head + inserted + tail))
            return BlockEditResult(updated, Caret(block.id, at.offset + inserted.length))
        }
        val positions = FractionalIndex.nAfter(blocks.map { it.position }, blockIndex, parts.size - 1)
        val newBlocks = parts.drop(1).mapIndexed { partIndex, part ->
            val isLast = partIndex == parts.size - 2
            Block(
                id = newBlockId(),
                pageId = block.pageId,
                position = positions[partIndex],
                text = if (isLast) part + tail else part,
            )
        }
        val updated = blocks.toMutableList()
        updated[blockIndex] = block.copy(text = head + parts.first())
        updated.addAll(blockIndex + 1, newBlocks)
        val lastBlock = newBlocks.last()
        return BlockEditResult(updated, Caret(lastBlock.id, parts.last().length))
    }

    /** The prefix of the next item of the list [syntax] belongs to: same indentation and marker, next number, unticked. */
    private fun continuationPrefix(text: String, syntax: BlockSyntax): String {
        val indentation = text.substring(0, syntax.indentationLength)
        return indentation + when (syntax.kind) {
            BlockKind.NumberedItem -> "${syntax.writtenNumber + 1}. "
            BlockKind.Checkbox -> syntax.marker.substring(0, 2) + "[ ] "
            else -> syntax.marker
        }
    }

    /** [text] one level further out: up to two leading spaces fewer (after the container prefix). */
    private fun outdentedText(text: String, syntax: BlockSyntax): String {
        val container = syntax.containerPrefixLength
        return text.substring(0, container) + text.substring(container + minOf(BlockSyntax.INDENT_UNIT.length, syntax.indentationSpaces))
    }

    private fun newBlockAfter(blocks: List<Block>, blockIndex: Int, newBlockId: BlockId, text: String): Block {
        val block = blocks[blockIndex]
        return Block(
            id = newBlockId,
            pageId = block.pageId,
            // Not `between(block, next)`: concurrent inserts can leave the two with equal keys (docs/rtc.md §8 fuzz).
            position = FractionalIndex.after(blocks.map { it.position }, blockIndex),
            text = text,
        )
    }

    private fun List<Block>.replaceAt(index: Int, block: Block): List<Block> =
        toMutableList().also { it[index] = block }
}
