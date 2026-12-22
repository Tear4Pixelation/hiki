package io.hiki.app.editor

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import io.hiki.app.editor.find.FindBarState
import io.hiki.core.find.FindMatch
import io.hiki.core.find.FindUnitKey
import io.hiki.core.model.BlockId

/*
 * The page editor's side of find & replace (docs/ui-find-replace.md §4): bringing the current match into view (a jump,
 * no animation, unfolding a folded callout), and the Replace all snackbar's text.
 */

/** The block of this page [match] is drawn in; null for the title. */
internal fun FindMatch.pageBlockId(): BlockId? = when (val unit = key) {
    FindUnitKey.Title -> null
    is FindUnitKey.Block -> unit.blockId
    is FindUnitKey.TableCell -> unit.blockId
    is FindUnitKey.ImageCaption -> unit.blockId
    is FindUnitKey.Embedded -> unit.embedBlockId
}

/**
 * Ctrl+F's seed (§1): the text selected in the block being edited, or null (no selection, or not in a block). The core
 * keeps it only when it is one line of at most 200 characters.
 */
fun PageEditorState.findSeed(): String? {
    if (activeBlockId == null) return null
    val selection = blockField.selection
    if (selection.collapsed) return null
    val text = blockField.text
    return text.substring(selection.min.coerceIn(0, text.length), selection.max.coerceIn(0, text.length))
}

/** Opens every folded callout around block [index] for this viewer (§3: the current match unfolds its callout). */
internal fun PageEditorState.unfoldAround(index: Int) {
    val containers = containerStructure.getOrNull(index) ?: return
    for (container in containers) {
        if (!container.isCallout || container.start == index) continue
        blocks.getOrNull(container.start)?.id?.let(::unfold)
    }
}

/**
 * When the current match is not fully inside the visible area (the list between its top and [visibleBottom], 16 dp
 * [inset]), jumps so that the match's line sits at one third of that area (§4). [visibleBottom] is the find bar's top in
 * the list's coordinates (null: the list's bottom).
 */
internal suspend fun revealFindMatch(
    findBar: FindBarState,
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: LazyListState,
    list: () -> LayoutCoordinates?,
    visibleBottom: () -> Float?,
    inset: Float,
) {
    val find = findBar.find
    val match = find.current ?: return
    val blockId = match.pageBlockId()
    if (blockId == null) {
        // The title is the list's header.
        if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) listState.scrollToItem(0)
        return
    }
    val index = editor.indexOf(blockId)
    if (index < 0) return
    editor.unfoldAround(index)
    val itemIndex = index + HEADER_ITEM_COUNT
    if (listState.layoutInfo.visibleItemsInfo.none { it.index == itemIndex }) {
        listState.scrollToItem(itemIndex)
    }
    // The block's layout of this frame (a jump or an unfold above changed it).
    withFrameNanos { }
    val listCoordinates = list()?.takeIf { it.isAttached } ?: return
    val entry = geometry.find(blockId)
    val text = entry?.text?.takeIf { it.isAttached }
    val layout = entry?.layout
    val raw = find.rawRangeOf(match)
    val (lineTop, lineBottom) = if (text != null && layout != null && raw != null && match.key is FindUnitKey.Block) {
        val line = layout.getLineForOffset(entry.layoutOffsetOf(raw.start, layout))
        listCoordinates.localPositionOf(text, Offset(0f, layout.getLineTop(line))).y to
            listCoordinates.localPositionOf(text, Offset(0f, layout.getLineBottom(line))).y
    } else {
        val row = entry?.row?.takeIf { it.isAttached } ?: return
        val bounds = listCoordinates.localBoundingBoxOf(row, clipBounds = false)
        bounds.top to bounds.bottom
    }
    val areaBottom = (visibleBottom() ?: listCoordinates.size.height.toFloat()).coerceAtMost(listCoordinates.size.height.toFloat())
    if (lineTop >= inset && lineBottom <= areaBottom - inset) return
    listState.scrollBy(lineTop - areaBottom / 3f)
}
