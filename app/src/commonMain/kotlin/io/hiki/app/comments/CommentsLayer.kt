package io.hiki.app.comments

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.editor.EditorGeometry
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.lineRects
import io.hiki.app.icons.CommentSymbols
import io.hiki.core.model.BlockId
import kotlin.math.roundToInt

/*
 * The comments over the block editor (hiki/docs/comments.md §3): the tertiary tints of commented text (16 %, the open
 * thread 34 %; a block thread tints its block while open; a deleted range a 2 dp marker), the margin's thread cards
 * aligned to their lines ([CommentsLane.Cards]) and the count badges with their popover ([CommentsLane.Badges]); the
 * hover 💬 at a block's end is laid out by the block's row ([BlockCommentButton]). Positions come from the editor's [EditorGeometry], so only composed blocks show.
 */

/** Where a placed thread's line starts, in the layer's coordinates; null while its block isn't composed. */
internal fun anchorRects(thread: CommentThread, geometry: EditorGeometry, layer: LayoutCoordinates): List<Rect>? {
    val blockId = thread.blockOf() ?: return null
    val entry = geometry.find(blockId) ?: return null
    val row = entry.row?.takeIf { it.isAttached } ?: return null
    val text = entry.text?.takeIf { it.isAttached }
    val layout = entry.layout
    val placement = thread.placement
    if (text != null && layout != null) {
        val origin = layer.localPositionOf(text, Offset.Zero)
        when (placement) {
            is ThreadPlacement.OnText -> {
                val from = entry.layoutOffsetOf(placement.start, layout)
                val to = entry.layoutOffsetOf(placement.endExclusive, layout)
                val rects = lineRects(layout, from, to, origin)
                if (rects.isNotEmpty()) return rects
            }
            is ThreadPlacement.TextDeleted -> {
                val at = entry.layoutOffsetOf(placement.at, layout)
                val line = layout.getLineForOffset(at)
                val x = origin.x + layout.getHorizontalPosition(at, true)
                return listOf(Rect(x - 1f, origin.y + layout.getLineTop(line), x + 1f, origin.y + layout.getLineBottom(line)))
            }
            else -> Unit
        }
        // A block thread: the block's first line.
        val firstBottom = origin.y + layout.getLineBottom(0)
        return listOf(Rect(origin.x, origin.y + layout.getLineTop(0), origin.x + layout.size.width, firstBottom))
    }
    val rowOrigin = layer.localPositionOf(row, Offset.Zero)
    return listOf(Rect(rowOrigin, Size(row.size.width.toFloat(), row.size.height.toFloat())))
}

/** The whole row of [blockId] in the layer's coordinates (a block thread's tint). */
private fun rowRect(blockId: BlockId, geometry: EditorGeometry, layer: LayoutCoordinates): Rect? {
    val row = geometry.find(blockId)?.row?.takeIf { it.isAttached } ?: return null
    return Rect(layer.localPositionOf(row, Offset.Zero), Size(row.size.width.toFloat(), row.size.height.toFloat()))
}

/** Threads in document order: by block, then where their text starts. */
internal fun inDocumentOrder(threads: List<CommentThread>, editor: PageEditorState): List<CommentThread> =
    threads.sortedWith(
        compareBy<CommentThread> { thread -> thread.blockOf()?.let(editor::indexOf) ?: Int.MAX_VALUE }
            .thenBy { thread -> (thread.placement as? ThreadPlacement.OnText)?.start ?: (thread.placement as? ThreadPlacement.TextDeleted)?.at ?: -1 },
    )

@Composable
internal fun BoxScope.CommentsLayer(
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: LazyListState,
    comments: PageComments,
    layout: CommentsGeometry,
) {
    var layer by remember { mutableStateOf<LayoutCoordinates?>(null) }
    SideEffect {
        comments.blockText = { blockId -> editor.blocks.firstOrNull { it.id == blockId }?.text }
        // Enter and Backspace merges re-anchor these threads in their own operation (docs/comments.md §4.2).
        editor.commentThreads = { comments.threads.map { it.stored } }
    }
    androidx.compose.runtime.DisposableEffect(editor) { onDispose { editor.commentThreads = { emptyList() } } }
    // Opened from the Inbox: scroll to the thread, comment or mention and highlight it for 2 s.
    InboxTargetEffect(editor, listState, comments, layout.lane)
    // A caret placed in commented text opens that thread (Notion).
    CaretOpensThread(editor, comments)
    // Embeds on the page (docs/embeds.md §6.1): their source's threads, kept by the source's editor as on the source.
    for (view in comments.embedViews) {
        key(view) {
            SideEffect {
                view.comments.blockText = { blockId -> view.editor.blocks.firstOrNull { it.id == blockId }?.text }
                view.editor.commentThreads = { view.comments.threads.map { it.stored } }
            }
            CaretOpensThread(view.editor, view.comments)
        }
    }
    // Clipped to the editor's viewport, as the list's rows are (roadmap bug "Comments Over UI"): a card, badge or tint
    // whose line scrolls under the top bar would otherwise draw over it and take its clicks (Share, sync). The popovers
    // and the @ menu are popups, outside this clip.
    Box(Modifier.matchParentSize().clipToBounds().onGloballyPositioned { layer = it }) {
        val coordinates = layer
        if (coordinates != null) {
            Highlights(editor, geometry, listState, comments, coordinates)
            val views = comments.embedViews.toList()
            for (view in views) key(view) { Highlights(view.editor, view.geometry, listState, view.comments, coordinates, shownBlocks = view.blockIds) }
            when (layout.lane) {
                CommentsLane.Cards -> {
                    val surfaces = listOf(CardSurface(editor, geometry, comments, comments.placedThreads, null)) +
                        views.map { view -> CardSurface(view.editor, view.geometry, view.comments, view.comments.placedThreads.filter { it.blockOf() in view.blockIds }, view.blockIds) }
                    MarginCards(surfaces, listState, layout, coordinates)
                }
                CommentsLane.Badges -> {
                    MarginBadges(editor, geometry, listState, comments, layout, coordinates)
                    for (view in views) key(view) { MarginBadges(view.editor, view.geometry, listState, view.comments, layout, coordinates, shownBlocks = view.blockIds) }
                }
                else -> Unit
            }
            if (comments.rights?.canEdit == true && !editor.readOnly) PageMentionMenu(editor, geometry, comments, coordinates)
            // The @ menu in an embed's blocks while the caret is there: people of the source page (its comments).
            val editingView = editor.embeds?.editingIn
            views.firstOrNull { it.editor === editingView?.source && it.hostBlockId == editingView?.hostBlockId }?.let { view ->
                if (view.comments.rights?.canEdit == true && !view.editor.readOnly) key(view) { PageMentionMenu(view.editor, view.geometry, view.comments, coordinates) }
            }
        }
    }
}

/** A caret placed in [comments]' commented text in [editor] opens that thread (Notion). */
@Composable
private fun CaretOpensThread(editor: PageEditorState, comments: PageComments) {
    LaunchedEffect(editor, comments) {
        snapshotFlow { editor.caret?.takeIf { editor.activeBlockId != null && editor.blockField.selection.collapsed } }.collect { caret ->
            if (caret == null) return@collect
            val hit = comments.placedThreads.firstOrNull { thread ->
                val where = thread.placement
                where is ThreadPlacement.OnText && where.blockId == caret.blockId && caret.offset > where.start && caret.offset < where.endExclusive
            }
            if (hit != null && comments.activeThreadId != hit.id) comments.activate(hit.id)
        }
    }
}

/** [shownBlocks]: an embed's blocks (its source's threads elsewhere on the source aren't drawn); null: every block. */
@Composable
private fun Highlights(
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: LazyListState,
    comments: PageComments,
    layer: LayoutCoordinates,
    shownBlocks: Set<BlockId>? = null,
) {
    val tertiary = MaterialTheme.colorScheme.tertiary
    val dark = MaterialTheme.colorScheme.surface.luminanceBelowHalf()
    val tint = tertiary.copy(alpha = if (dark) 0.18f else 0.16f)
    val activeTint = tertiary.copy(alpha = if (dark) 0.36f else 0.34f)
    val blockTint = tertiary.copy(alpha = 0.10f)
    Canvas(Modifier.fillMaxSize().testTag("comment-highlights")) {
        // Read so the tints follow scrolling and edits.
        listState.firstVisibleItemScrollOffset
        listState.firstVisibleItemIndex
        editor.blocks
        val active = comments.activeThreadId
        for (thread in comments.placedThreads) {
            if (shownBlocks != null && thread.blockOf() !in shownBlocks) continue
            val placement = thread.placement
            val isActive = thread.id == active
            when (placement) {
                is ThreadPlacement.OnText -> anchorRects(thread, geometry, layer)?.forEach { rect ->
                    drawRoundRect(if (isActive) activeTint else tint, rect.topLeft, rect.size, CornerRadius(3.dp.toPx()))
                }
                is ThreadPlacement.TextDeleted -> anchorRects(thread, geometry, layer)?.forEach { rect ->
                    drawRoundRect(tertiary, rect.topLeft, rect.size, CornerRadius(1.dp.toPx()))
                }
                is ThreadPlacement.OnBlock -> if (isActive) {
                    rowRect(placement.blockId, geometry, layer)?.let { rect ->
                        drawRoundRect(blockTint, rect.topLeft, rect.size, CornerRadius(8.dp.toPx()))
                    }
                }
                else -> Unit
            }
        }
        // A block opened from the Inbox (a mention of you in its text) glows for 2 s.
        comments.highlight?.blockId?.let { blockId ->
            rowRect(blockId, geometry, layer)?.let { rect -> drawRoundRect(activeTint, rect.topLeft, rect.size, CornerRadius(8.dp.toPx())) }
        }
        val draft = comments.draft?.target
        if (draft is CommentTarget.Text && (shownBlocks == null || draft.blockId in shownBlocks)) {
            val entry = geometry.find(draft.blockId)
            val text = entry?.text?.takeIf { it.isAttached }
            val textLayout = entry?.layout
            if (text != null && textLayout != null) {
                val rects = lineRects(textLayout, entry.layoutOffsetOf(draft.start, textLayout), entry.layoutOffsetOf(draft.endExclusive, textLayout), layer.localPositionOf(text, Offset.Zero))
                rects.forEach { rect -> drawRoundRect(activeTint, rect.topLeft, rect.size, CornerRadius(3.dp.toPx())) }
            }
        }
    }
}

private fun androidx.compose.ui.graphics.Color.luminanceBelowHalf(): Boolean = (0.2126f * red + 0.7152f * green + 0.0722f * blue) < 0.5f

/** One card in the lane: a thread, or the draft (keyed "draft"), of [comments]. */
private class LaneItem(
    val key: String,
    val thread: CommentThread?,
    val anchorBlock: BlockId,
    val comments: PageComments,
    val anchor: (LayoutCoordinates) -> Float?,
)

/**
 * Threads beside one editor's blocks: the page's own, or an embed's (its source's editor, the geometry of the blocks it
 * shows, the source's comments; docs/embeds.md §6.1). [shownBlocks]: the embed's blocks (null: the page's).
 */
private class CardSurface(
    val editor: PageEditorState,
    val geometry: EditorGeometry,
    val comments: PageComments,
    val threads: List<CommentThread>,
    val shownBlocks: Set<BlockId>?,
)

@Composable
private fun MarginCards(
    surfaces: List<CardSurface>,
    listState: LazyListState,
    layout: CommentsGeometry,
    layer: LayoutCoordinates,
) {
    var activeKey: String? = null
    val items = buildList {
        for ((surfaceIndex, surface) in surfaces.withIndex()) {
            val comments = surface.comments
            val geometry = surface.geometry
            // The page's own cards keep their keys; an embed's are keyed by their source page too.
            val prefix = if (surfaceIndex == 0) "" else "${comments.pageId.value}:"
            val surfaceItems = buildList {
                for (thread in inDocumentOrder(surface.threads, surface.editor)) {
                    add(LaneItem(thread.id.value, thread, thread.blockOf()!!, comments) { coordinates -> anchorRects(thread, geometry, coordinates)?.firstOrNull()?.top })
                }
                val draft = comments.draft?.target
                val draftBlock = ((draft as? CommentTarget.Block)?.blockId ?: (draft as? CommentTarget.Text)?.blockId)
                    ?.takeIf { surface.shownBlocks == null || it in surface.shownBlocks }
                if (draftBlock != null) {
                    val index = indexAfter(this, draftBlock, surface.editor)
                    add(index, LaneItem(prefix + "draft", null, draftBlock, comments) { coordinates -> rowTop(draftBlock, geometry, coordinates) })
                    if (activeKey == null) activeKey = prefix + "draft"
                }
            }
            addAll(surfaceItems)
        }
        if (activeKey == null) {
            activeKey = surfaces.firstNotNullOfOrNull { surface -> surface.comments.activeThreadId?.value?.takeIf { id -> surface.threads.any { it.id.value == id } } }
        }
    }
    val embedded = surfaces.size > 1
    val now = currentMillis()
    Layout(
        content = {
            for (item in items) {
                key(item.key) {
                    val thread = item.thread
                    if (thread == null) {
                        DraftCard(item.comments, CardPlace.Lane, Modifier.width(CommentsMetrics.CardWidth))
                    } else {
                        ThreadCard(thread, item.comments, CardPlace.Lane, Modifier.width(CommentsMetrics.CardWidth), blockText = item.comments.blockText(item.anchorBlock), now = now)
                    }
                }
            }
        },
        modifier = Modifier.fillMaxSize().testTag("comments-lane"),
    ) { measurables, constraints ->
        // Read so the cards follow scrolling.
        listState.firstVisibleItemScrollOffset
        listState.firstVisibleItemIndex
        val cardWidth = CommentsMetrics.CardWidth.roundToPx()
        val placeables = measurables.map { it.measure(Constraints(minWidth = cardWidth, maxWidth = cardWidth)) }
        val desired = items.map { item -> item.anchor(layer) }
        // With embeds on the page the cards of several editors share the lane: in the order of their lines.
        val shownIndices = desired.indices.filter { desired[it] != null }.let { indices -> if (embedded) indices.sortedBy { desired[it]!! } else indices }
        val tops = stackCards(
            shownIndices.map { desired[it]!! },
            shownIndices.map { placeables[it].height.toFloat() },
            shownIndices.indexOfFirst { items[it].key == activeKey }.takeIf { it >= 0 },
            CommentsMetrics.CardGap.toPx(),
        )
        val laneX = layout.laneStart.roundToPx()
        val shift = CommentsMetrics.ActiveShift.roundToPx()
        layout(constraints.maxWidth, constraints.maxHeight) {
            shownIndices.forEachIndexed { position, index ->
                val x = if (items[index].key == activeKey) laneX - shift else laneX
                placeables[index].place(x, tops[position].roundToInt(), zIndex = if (items[index].key == activeKey) 1f else 0f)
            }
            // Cards of blocks that are not composed stay out of sight.
            for (index in desired.indices) if (desired[index] == null) placeables[index].place(-10 * cardWidth, 0)
        }
    }
}

private fun indexAfter(items: List<LaneItem>, blockId: BlockId, editor: PageEditorState): Int {
    val blockIndex = editor.indexOf(blockId)
    val after = items.indexOfFirst { editor.indexOf(it.anchorBlock) > blockIndex }
    return if (after < 0) items.size else after
}

private fun rowTop(blockId: BlockId, geometry: EditorGeometry, layer: LayoutCoordinates): Float? {
    val entry = geometry.find(blockId) ?: return null
    val text = entry.text?.takeIf { it.isAttached }
    val layout = entry.layout
    if (text != null && layout != null) return layer.localPositionOf(text, Offset.Zero).y + layout.getLineTop(0)
    return entry.row?.takeIf { it.isAttached }?.let { layer.localPositionOf(it, Offset.Zero).y }
}

/** The y of a block's first line centre (badges and the hover button sit on it). */
private fun lineCentre(blockId: BlockId, geometry: EditorGeometry, layer: LayoutCoordinates): Float? {
    val entry = geometry.find(blockId) ?: return null
    val text = entry.text?.takeIf { it.isAttached }
    val layout = entry.layout
    if (text != null && layout != null) {
        val top = layer.localPositionOf(text, Offset.Zero).y
        return top + (layout.getLineTop(0) + layout.getLineBottom(0)) / 2
    }
    return entry.row?.takeIf { it.isAttached }?.let { row -> layer.localPositionOf(row, Offset.Zero).y + 16f }
}

/** Icons only, and narrow windows: a count badge per block with threads; a click opens them in a popover. */
@Composable
private fun MarginBadges(
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: LazyListState,
    comments: PageComments,
    layout: CommentsGeometry,
    layer: LayoutCoordinates,
    /** An embed's blocks (docs/embeds.md §6.1); null: every block of [editor]. */
    shownBlocks: Set<BlockId>? = null,
) {
    val byBlock = comments.placedThreads.filter { shownBlocks == null || it.blockOf() in shownBlocks }.groupBy { it.blockOf()!! }
    val draftBlock = comments.draft?.target.let { (it as? CommentTarget.Block)?.blockId ?: (it as? CommentTarget.Text)?.blockId }
        ?.takeIf { shownBlocks == null || it in shownBlocks }
    val blocks = (byBlock.keys + listOfNotNull(draftBlock)).distinct()
    for (blockId in blocks) {
        key(blockId.value) {
            val threads = byBlock[blockId].orEmpty()
            val density = LocalDensity.current
            // Read so the badge follows scrolling.
            listState.firstVisibleItemScrollOffset
            // No `return@key` here: a return out of the inline `key` breaks the compiled class (ClassFormatError).
            val centre = lineCentre(blockId, geometry, layer)
            val badgeSize = with(density) { 32.dp.toPx() }
            if (centre != null) Box(Modifier.offsetPx(with(density) { layout.sideStart.toPx() }, centre - badgeSize / 2)) {
                if (threads.isNotEmpty()) CountBadge(threads.size, comments.popoverBlock == blockId) {
                    comments.popoverBlock = if (comments.popoverBlock == blockId) null else blockId
                }
                if (comments.popoverBlock == blockId) {
                    ThreadsPopover(blockId, threads, comments, editor)
                }
            }
        }
    }
}

private fun Modifier.offsetPx(x: Float, y: Float): Modifier = offset { IntOffset(x.roundToInt(), y.roundToInt()) }

/** The reference's `.cbadge`: 32 dp, `secondaryContainer` (`tertiaryContainer` while its popover is open), 💬 and the count. */
@Composable
internal fun CountBadge(count: Int, open: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val container = if (open) colors.tertiaryContainer else colors.secondaryContainer
    val content = if (open) colors.onTertiaryContainer else colors.onSecondaryContainer
    Row(
        Modifier
            .height(32.dp)
            .widthIn(min = 32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(container)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 8.dp, end = 10.dp)
            .testTag("comment-badge"),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(CommentSymbols.Comment, contentDescription = "$count comment threads", tint = content, modifier = Modifier.size(18.dp))
        Text(count.toString(), style = MaterialTheme.typography.labelMedium, color = content)
    }
}

/** The badge's popover (320 dp, `surfaceContainerHigh`, 16 dp corners, level 3): the block's threads and "Comment on this block". */
@Composable
private fun ThreadsPopover(blockId: BlockId, threads: List<CommentThread>, comments: PageComments, editor: PageEditorState) {
    val density = LocalDensity.current
    val popoverWidth = 320.dp
    Popup(
        offset = with(density) { IntOffset(-(popoverWidth - 32.dp).roundToPx(), 36.dp.roundToPx()) },
        onDismissRequest = { comments.popoverBlock = null },
        properties = PopupProperties(focusable = true),
    ) {
        val shape = RoundedCornerShape(16.dp)
        Column(
            Modifier
                .width(popoverWidth)
                .heightIn(max = 480.dp)
                .shadow(6.dp, shape)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .verticalScroll(rememberScrollState())
                .padding(8.dp)
                .testTag("comments-popover"),
        ) {
            val now = currentMillis()
            inDocumentOrder(threads, editor).forEachIndexed { index, thread ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ThreadCard(thread, comments, CardPlace.Popover, blockText = comments.blockText(blockId), now = now)
            }
            val draft = comments.draft?.target
            val drafting = (draft as? CommentTarget.Block)?.blockId == blockId || (draft as? CommentTarget.Text)?.blockId == blockId
            if (drafting) {
                DraftCard(comments, CardPlace.Popover)
            } else if (comments.canComment) {
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(
                        onClick = { comments.start(CommentTarget.Block(blockId)) },
                        modifier = Modifier.height(32.dp),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp),
                    ) {
                        Icon(CommentSymbols.AddComment, contentDescription = null, modifier = Modifier.padding(end = 8.dp).size(20.dp))
                        Text("Comment on this block")
                    }
                }
            }
        }
    }
}

/**
 * The @ menu in page text (§6): typing `@` at a word start in the block being edited opens it under the `@`; it takes
 * ↑ ↓ Enter Tab Esc from the editor ([PageEditorState.mentionKeys]); people without access open the share-or-remove
 * dialog. The block's own field keeps focus.
 */
@Composable
private fun PageMentionMenu(editor: PageEditorState, geometry: EditorGeometry, comments: PageComments, layer: LayoutCoordinates) {
    val menu = rememberMentionMenu(editor.blockField, comments)
    val open = menu.isOpen && editor.activeBlockId != null
    androidx.compose.runtime.DisposableEffect(editor, menu, open) {
        editor.mentionKeys = if (open) menu::handleKey else null
        onDispose { if (editor.mentionKeys != null) editor.mentionKeys = null }
    }
    if (!open) return
    val blockId = editor.activeBlockId ?: return
    val at = menu.query?.first ?: return
    val entry = geometry.find(blockId) ?: return
    val text = entry.text?.takeIf { it.isAttached } ?: return
    val textLayout = entry.layout ?: return
    val origin = layer.localPositionOf(text, Offset.Zero)
    val caret = textLayout.getCursorRect(entry.layoutOffsetOf(at, textLayout))
    val gap = with(LocalDensity.current) { 4.dp.toPx() }
    Box(Modifier.offsetPx(origin.x + caret.left, origin.y + caret.bottom + gap)) {
        MentionMenuPopup(menu, comments, offset = IntOffset.Zero)
    }
}

/** Room after a block for its hover 💬: the margin's gap and the button (the row lays it out, PageEditor). */
internal val BlockCommentButtonRoom: Dp get() = CommentsMetrics.SideGap + CommentsMetrics.SideButton

/**
 * The hover 💬 at a block's end (§2), for blocks without a thread shown beside them. The block's row places it in its
 * own end gutter ([BlockCommentButtonRoom]), right after the text, centred on [lineCentre] (the first line), so it
 * never covers the text and hovering it keeps the block hovered (no hand-over between the block and the button).
 */
@Composable
internal fun BlockCommentButton(comments: PageComments, blockId: BlockId, lineCentre: Dp, modifier: Modifier = Modifier) {
    if (!comments.canComment) return
    val hasShown = comments.threadsOn(blockId).isNotEmpty()
    val drafting = comments.draft?.target.let { (it as? CommentTarget.Block)?.blockId == blockId || (it as? CommentTarget.Text)?.blockId == blockId }
    if (hasShown || drafting) return
    Box(
        modifier.layout { measurable, constraints ->
            val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
            layout(placeable.width, placeable.height) { placeable.place(0, lineCentre.roundToPx() - placeable.height / 2) }
        },
    ) {
        SmallIconButton(
            CommentSymbols.AddComment,
            "Comment (${commentShortcutLabel()})",
            Modifier.testTag("block-comment-button"),
            size = CommentsMetrics.SideButton,
        ) {
            comments.start(CommentTarget.Block(blockId))
        }
    }
}
