package io.hiki.app.editor.spelling

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.CellRef
import io.hiki.app.editor.EditorGeometry
import io.hiki.app.editor.TableBlockStates
import io.hiki.app.spelling.PageSpellEntry
import io.hiki.app.spelling.PageSpellIssue
import io.hiki.core.find.FindUnitKey
import io.hiki.core.markdown.TextRange

/** Where the texts of the page are on the screen, for the words the corrections open at. */
internal class SpellGeometry(
    private val geometry: EditorGeometry,
    private val tables: TableBlockStates,
    private val placedTexts: PlacedTexts,
    private val textOf: (FindUnitKey) -> String?,
) {
    /** A laid-out piece of a text: from the raw [start] on, whose offsets [toLayout] maps and [toRaw] maps back. */
    private class Piece(
        val coordinates: LayoutCoordinates,
        val layout: TextLayoutResult,
        val start: Int,
        val end: Int,
        val toLayout: (Int) -> Int,
        val toRaw: (Offset) -> Int,
    )

    /** The boxes of [issue] in [container]'s coordinates, one per line; none where the text isn't on the screen. */
    fun rectsOf(key: FindUnitKey, issue: PageSpellIssue, container: LayoutCoordinates, density: Density): List<Rect> {
        if (!container.isAttached) return emptyList()
        return piecesOf(key).filter { it.start < issue.end && issue.start < it.end }.flatMap { piece ->
            val origin = container.localPositionOf(piece.coordinates, Offset.Zero)
            val range = TextRange(piece.toLayout(maxOf(issue.start, piece.start)), piece.toLayout(minOf(issue.end, piece.end)))
            density.wordRects(piece.layout, range).map { it.translate(origin) }
        }
    }

    /** The mistake among [entries] whose word is at [position] in [container], with the raw offset there. */
    fun mistakeAt(position: Offset, entries: List<PageSpellEntry>, container: LayoutCoordinates, density: Density): Pair<PageSpellEntry, Int>? {
        for (entry in entries) {
            val isHit = rectsOf(entry.key, entry.issue, container, density).any { it.withReach(density).contains(position) }
            if (!isHit) continue
            val piece = piecesOf(entry.key).firstOrNull { it.start < entry.issue.end && entry.issue.start < it.end } ?: continue
            val offset = piece.toRaw(piece.coordinates.localPositionOf(container, position))
            return entry to offset.coerceIn(entry.issue.start, entry.issue.end)
        }
        return null
    }

    /** A little around the word, and its wavy line. */
    private fun Rect.withReach(density: Density): Rect = with(density) { Rect(left - 2.dp.toPx(), top - 3.dp.toPx(), right + 2.dp.toPx(), bottom + 5.dp.toPx()) }

    private fun piecesOf(key: FindUnitKey): List<Piece> = when (key) {
        is FindUnitKey.Block -> listOfNotNull(geometry.find(key.blockId)?.let(::pieceOf))
        is FindUnitKey.TableCell -> cellPiecesOf(key)
        is FindUnitKey.Title, is FindUnitKey.ImageCaption -> listOfNotNull(placedTexts.find(key)?.let(::plainPieceOf))
        is FindUnitKey.Embedded -> emptyList()
    }

    private fun plainPieceOf(text: PlacedText): Piece? {
        val coordinates = text.coordinates?.takeIf { it.isAttached } ?: return null
        val layout = text.layout ?: return null
        val length = layout.layoutInput.text.length
        return Piece(coordinates, layout, 0, Int.MAX_VALUE, { raw -> raw.coerceIn(0, length) }, layout::getOffsetForPosition)
    }

    private fun pieceOf(entry: EditorGeometry.Entry, layout: TextLayoutResult? = entry.layout): Piece? {
        val coordinates = entry.text?.takeIf { it.isAttached } ?: return null
        val laidOut = layout ?: return null
        return Piece(coordinates, laidOut, 0, Int.MAX_VALUE, { raw -> entry.layoutOffsetOf(raw, laidOut) }, entry::rawOffsetAt)
    }

    private fun cellPiecesOf(key: FindUnitKey.TableCell): List<Piece> {
        val state = tables.find(key.blockId) ?: return emptyList()
        val cell = CellRef(key.row, key.column)
        if (state.editing == cell) {
            val entry = state.fieldEntry ?: return emptyList()
            // The field's own layout: the entry gets it only when the field is drawn.
            return listOfNotNull(pieceOf(entry, Snapshot.withoutReadObservation { state.fieldLayout?.invoke() } ?: entry.layout))
        }
        val pieces = ArrayList<Piece>()
        var lineStart = 0
        textOf(key)?.split('\n')?.forEachIndexed { index, line ->
            val start = lineStart
            lineStart += line.length + 1
            val placed = state.cellLineOrNull(cell, index) ?: return@forEachIndexed
            val coordinates = placed.coordinates?.takeIf { it.isAttached } ?: return@forEachIndexed
            val layout = placed.layout ?: return@forEachIndexed
            pieces += Piece(
                coordinates, layout, start, start + line.length,
                toLayout = { raw -> placed.layoutOffsetOf(raw - start, layout) },
                toRaw = { position -> start + placed.rawOffsetOf(layout.getOffsetForPosition(position)).coerceIn(0, line.length) },
            )
        }
        return pieces
    }
}
