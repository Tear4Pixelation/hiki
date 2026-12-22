package io.hiki.app.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult
import io.hiki.core.editing.Caret
import io.hiki.core.markdown.DisplayText
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.app.ui.menu.MenuAvoidLine

/**
 * Where each visible block is on screen and how its text is laid out, so a pointer position can become a caret
 * (mouse drag-select across blocks, Ctrl/Cmd+click on links). Plain fields, not snapshot state: blocks register
 * themselves while composed and the pointer handlers read it during gestures.
 */
internal class EditorGeometry {
    class Entry(val blockId: BlockId) {
        /** The whole block (row) and its text node. */
        var row: LayoutCoordinates? = null
        var text: LayoutCoordinates? = null
        var layout: TextLayoutResult? = null

        /** Inactive blocks: display ↔ raw mapping. Null for the active block, whose layout is of the raw text. */
        var display: DisplayText? = null

        /**
         * The shown text's chips and its map from the source: the raw text for the active block (hidden list
         * indentation, inline formula chips), the [display] text for the others (chips).
         */
        var shown: ChippedText = ChippedText.None
        var rawText: String = ""

        /** Set while the block shows rendered inline math: others' carets are then text-sized (RemoteCaretLayer). */
        var plainCaret: PlainCaret? = null

        /** The raw offset under [positionInText] (text-local coordinates). */
        fun rawOffsetAt(positionInText: Offset): Int {
            val currentLayout = layout
            if (currentLayout == null) {
                val width = text?.size?.width ?: 0
                return if (positionInText.x < width / 2f) 0 else rawText.length
            }
            val layoutOffset = currentLayout.getOffsetForPosition(positionInText)
            val source = shown.map.takeIf { it.outputLength == currentLayout.layoutInput.text.length }?.toSource(layoutOffset) ?: layoutOffset
            val currentDisplay = display
            return if (currentDisplay != null) currentDisplay.displayToRaw(source) else source.coerceAtMost(rawText.length)
        }

        /** Where raw offset [rawOffset] is in the laid-out text (clamped to it). */
        fun layoutOffsetOf(rawOffset: Int, layout: TextLayoutResult): Int {
            val source = display?.rawToDisplay(rawOffset) ?: rawOffset
            return shown.map.toOutput(source).coerceIn(0, layout.layoutInput.text.length)
        }

        /** The chip under [positionInText] (text-local), or null. */
        fun chipAt(positionInText: Offset, density: Float): PlacedChip? {
            val currentLayout = layout ?: return null
            if (shown.chips.isEmpty() || shown.map.outputLength != currentLayout.layoutInput.text.length) return null
            return shown.chipAt(currentLayout, positionInText, density)
        }
    }

    private val entries = LinkedHashMap<BlockId, Entry>()

    /**
     * A new entry for a block that is being composed. A fresh one each time: when a block becomes active, the
     * active composable registers before the inactive one is disposed, and that disposal must not remove it.
     */
    fun register(blockId: BlockId): Entry = Entry(blockId).also { entries[blockId] = it }

    /** The entry of a block that is composed right now, or null. */
    fun find(blockId: BlockId): Entry? = entries[blockId]

    fun remove(blockId: BlockId, entry: Entry) {
        if (entries[blockId] === entry) entries.remove(blockId)
    }

    /**
     * The caret under [position] (in [container]'s coordinates): the block whose row spans that height, or the
     * nearest one above or below; null if no block is laid out.
     */
    fun caretAt(position: Offset, container: LayoutCoordinates): Caret? {
        if (!container.isAttached) return null
        var best: Entry? = null
        var bestDistance = Float.MAX_VALUE
        for (entry in entries.values) {
            val row = entry.row?.takeIf { it.isAttached } ?: continue
            val bounds = container.localBoundingBoxOf(row, clipBounds = false)
            val distance = when {
                position.y < bounds.top -> bounds.top - position.y
                position.y > bounds.bottom -> position.y - bounds.bottom
                else -> 0f
            }
            if (distance < bestDistance) {
                best = entry
                bestDistance = distance
            }
        }
        val entry = best ?: return null
        val text = entry.text?.takeIf { it.isAttached } ?: return Caret(entry.blockId, 0)
        val local = text.localPositionOf(container, position)
        return Caret(entry.blockId, entry.rawOffsetAt(local))
    }

    /**
     * The text line under [position] (in [container]'s coordinates), as its top and bottom in [container]'s coordinates:
     * the line of the block [caretAt] picks, at that height (the first or last line when outside the text); the block's
     * row when its text is not laid out. Null if no block is laid out.
     */
    fun lineAt(position: Offset, container: LayoutCoordinates): MenuAvoidLine? {
        val caret = caretAt(position, container) ?: return null
        val entry = entries[caret.blockId] ?: return null
        val text = entry.text?.takeIf { it.isAttached }
        val layout = entry.layout
        if (text == null || layout == null) {
            val row = entry.row?.takeIf { it.isAttached } ?: return null
            val bounds = container.localBoundingBoxOf(row, clipBounds = false)
            return MenuAvoidLine(bounds.top, bounds.bottom)
        }
        val local = text.localPositionOf(container, position)
        val line = layout.getLineForVerticalPosition(local.y)
        val origin = container.localPositionOf(text, Offset.Zero)
        return MenuAvoidLine(origin.y + layout.getLineTop(line), origin.y + layout.getLineBottom(line))
    }

    /** The web address a web link or bare URL under [position] opens, if there is one there. */
    fun webLinkAt(position: Offset, container: LayoutCoordinates): String? {
        val caret = caretAt(position, container) ?: return null
        val entry = entries[caret.blockId] ?: return null
        return EditorLinks.of(entry.rawText).firstOrNull { link ->
            link.url != null && caret.offset >= link.raw.start && caret.offset <= link.raw.end
        }?.openUrl
    }

    /** The page a link under [position] points to, if there is a link there. */
    fun linkAt(position: Offset, container: LayoutCoordinates): PageId? {
        val caret = caretAt(position, container) ?: return null
        val entry = entries[caret.blockId] ?: return null
        val spans = InlineParser.parse(entry.rawText).spans
        return spans.firstOrNull { span ->
            // Inclusive end: a click on the right half of the last character puts the caret after the link.
            span.style == InlineStyle.PageLink && caret.offset >= span.raw.start && caret.offset <= span.raw.end
        }?.linkTarget
    }
}
