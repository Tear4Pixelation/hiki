package io.hiki.app.canvas

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.hiki.app.comments.CommentTarget
import io.hiki.app.comments.CommentThread
import io.hiki.app.comments.CommentsFilter
import io.hiki.app.comments.PageComments
import io.hiki.app.comments.blockOf
import io.hiki.app.icons.CanvasSymbols
import io.hiki.core.canvas.CanvasItem
import io.hiki.core.canvas.CanvasItemType
import io.hiki.core.model.BlockId
import kotlin.math.roundToInt

/** The open threads per item: every thread on any of an item's blocks counts for the item's pin (§4.1, §4.3). */
internal fun openThreadsByItem(state: CanvasState, comments: PageComments): Map<BlockId, List<CommentThread>> {
    val byItem = LinkedHashMap<BlockId, MutableList<CommentThread>>()
    for (thread in comments.placedThreads) {
        val blockId = thread.blockOf() ?: continue
        val item = state.scene.itemOf(blockId) ?: continue
        byItem.getOrPut(item.id) { ArrayList() } += thread
    }
    return byItem
}

/** The colour of a commenter's avatar (stable per author id). */
internal fun avatarColor(authorId: String): Color {
    val palette = listOf(Color(0xFF6750A4), Color(0xFF7D5260), Color(0xFF386A20), Color(0xFF006A6A), Color(0xFF8B5000), Color(0xFF0061A4))
    return palette[(authorId.hashCode() and 0x7fffffff) % palette.size]
}

/**
 * A comment pin (§4.3, decided): a 28 dp `tertiaryContainer` speech bubble (14 dp corners, 4 dp bottom-left) at the
 * item's top-right corner with the latest commenter's avatar and the number of open threads; constant screen size.
 * Active: `tertiary` / `onTertiary`. Compact: smaller, a 💬 glyph instead of the avatar.
 */
@Composable
internal fun CommentPin(count: Int, latestAuthor: String?, latestAuthorId: String?, active: Boolean, compact: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val background = if (active) colors.tertiary else colors.tertiaryContainer
    val content = if (active) colors.onTertiary else colors.onTertiaryContainer
    Row(
        modifier
            .height(if (compact) 24.dp else 28.dp)
            .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp, bottomEnd = 14.dp, bottomStart = 4.dp))
            .background(background)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "$count open ${if (count == 1) "thread" else "threads"}" }
            .padding(start = if (compact) 8.dp else 4.dp, end = if (compact) 8.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp),
    ) {
        if (compact || latestAuthor == null) {
            Icon(CanvasSymbols.ChatBubble, contentDescription = null, tint = content, modifier = Modifier.size(14.dp))
        } else {
            Box(Modifier.size(20.dp).clip(CircleShape).background(avatarColor(latestAuthorId ?: latestAuthor)), contentAlignment = Alignment.Center) {
                Text(latestAuthor.take(1).uppercase(), style = MaterialTheme.typography.labelSmall, color = Color.White)
            }
        }
        Text("$count", style = MaterialTheme.typography.labelLarge, color = content)
    }
}

/** Where pins show at a level (§4.3): Full and Compact on items; Overview one per frame (its total) and free items' pins. */
internal fun pinnedItems(state: CanvasState, byItem: Map<BlockId, List<CommentThread>>, lod: CanvasLod): Map<BlockId, List<CommentThread>> {
    if (lod != CanvasLod.Overview) return byItem
    val result = LinkedHashMap<BlockId, MutableList<CommentThread>>()
    for ((itemId, threads) in byItem) {
        val item = state.item(itemId) ?: continue
        val frameId = item.frameId?.takeIf { state.item(it)?.type == CanvasItemType.Frame }
        result.getOrPut(frameId ?: itemId) { ArrayList() } += threads
    }
    return result
}

/** The threads popover beside its item (§4.3): its open threads (and a draft on it), following the item. */
@Composable
internal fun CanvasThreadPopover(
    comments: PageComments,
    item: CanvasItem,
    threads: List<CommentThread>,
    ui: CanvasCommentsUi,
    blockText: (BlockId) -> String?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.width(340.dp).heightIn(max = 520.dp).verticalScroll(rememberScrollState()).testTag("canvas-thread-popover"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val colors = MaterialTheme.colorScheme
        val draft = comments.draft
        val draftHere = draft != null && (draft.target as? CommentTarget.Block)?.blockId?.let { id -> item.blocks.any { it.id == id } } == true ||
            draft != null && (draft.target as? CommentTarget.Text)?.blockId?.let { id -> item.blocks.any { it.id == id } } == true
        if (draftHere) {
            Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerHigh, shadowElevation = 6.dp) {
                ui.Draft(comments, inSheet = false, modifier = Modifier.fillMaxWidth())
            }
        }
        for (thread in threads) {
            Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerHigh, shadowElevation = 6.dp) {
                ui.Thread(thread, comments, inSheet = false, blockText = thread.blockOf()?.let(blockText), modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/** A phone's bottom sheet holding the item's threads (§4.3): the item named at the top. */
@Composable
internal fun CanvasThreadSheet(
    comments: PageComments,
    item: CanvasItem,
    threads: List<CommentThread>,
    ui: CanvasCommentsUi,
    blockText: (BlockId) -> String?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth().heightIn(max = 560.dp).testTag("canvas-thread-sheet"), shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), color = colors.surfaceContainerLow, shadowElevation = 6.dp) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 16.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).padding(vertical = 4.dp).size(32.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(colors.onSurfaceVariant.copy(alpha = 0.4f)))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(itemLabel(item), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(8.dp))
                Box(Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClose), contentAlignment = Alignment.Center) {
                    Icon(CanvasSymbols.Close, contentDescription = "Close")
                }
            }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (comments.draft != null) ui.Draft(comments, inSheet = true, modifier = Modifier.fillMaxWidth())
                for (thread in threads) ui.Thread(thread, comments, inSheet = true, blockText = thread.blockOf()?.let(blockText), modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/** An item named in one line: a frame's title, a card's first line, "Image", a page card's label. */
internal fun itemLabel(item: CanvasItem): String = when (item.type) {
    CanvasItemType.Frame -> frameTitleOf(item).first.ifBlank { "Frame" }
    CanvasItemType.Image -> "Image"
    CanvasItemType.PageCard -> io.hiki.core.canvas.pageCardLabel(item.head.text) ?: "Page"
    CanvasItemType.Connector -> item.head.text.trim().lineSequence().firstOrNull()?.trim()?.take(80)?.ifBlank { null } ?: "Arrow"
    else -> io.hiki.app.editor.withFileNames(io.hiki.core.markdown.DisplayProjection.project(io.hiki.core.markdown.InlineParser.parse(item.head.text), pageTitle = { null }).text)
        .lineSequence().firstOrNull()?.trim()?.take(80)?.ifBlank { "Text" } ?: "Text"
}

/**
 * The comments panel of a canvas (§4.3): Open / Resolved; **Canvas discussion** first (page threads, "Add comment"),
 * then **On the canvas** in reading order (item, count, latest comment, **Jump to item**), then **Not on the canvas**.
 * Phone: a tall bottom sheet.
 */
@Composable
internal fun CanvasCommentsPanel(
    state: CanvasState,
    comments: PageComments,
    ui: CanvasCommentsUi,
    phone: Boolean,
    onJump: (CanvasItem) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = if (phone) RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp) else RoundedCornerShape(24.dp)
    Surface(modifier.testTag("canvas-comments-panel"), shape = shape, color = colors.surfaceContainerLow, shadowElevation = 3.dp) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(start = 20.dp, top = 8.dp, end = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Comments", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                Box(Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClose), contentAlignment = Alignment.Center) {
                    Icon(CanvasSymbols.Close, contentDescription = "Close comments")
                }
            }
            Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (filter in listOf(CommentsFilter.Open, CommentsFilter.Resolved)) {
                    val selected = comments.filter == filter
                    Box(
                        Modifier.clip(RoundedCornerShape(16.dp)).background(if (selected) colors.secondaryContainer else Color.Transparent)
                            .clickable(role = Role.Tab) { comments.filter = filter }.padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Text(if (filter == CommentsFilter.Open) "Open" else "Resolved", style = MaterialTheme.typography.labelLarge, color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant)
                    }
                }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val blockText: (BlockId) -> String? = { id -> state.blocks.firstOrNull { it.id == id }?.text }
                if (comments.filter == CommentsFilter.Resolved) {
                    val resolved = comments.resolvedThreads
                    if (resolved.isEmpty()) Note("No resolved threads")
                    for (thread in resolved) ui.Thread(thread, comments, inSheet = phone, blockText = thread.blockOf()?.let(blockText), modifier = Modifier.fillMaxWidth())
                    return@Column
                }
                SectionLabel("Canvas discussion")
                for (thread in comments.pageThreads) ui.Thread(thread, comments, inSheet = phone, blockText = null, modifier = Modifier.fillMaxWidth())
                if (comments.draft?.target == CommentTarget.Page) ui.Draft(comments, inSheet = phone, modifier = Modifier.fillMaxWidth())
                if (comments.canComment && comments.draft?.target != CommentTarget.Page) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainer).clickable(role = Role.Button) { comments.start(CommentTarget.Page) }
                            .padding(horizontal = 16.dp, vertical = 12.dp).testTag("canvas-add-discussion"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(CanvasSymbols.AddComment, contentDescription = null, tint = colors.primary)
                        Text("Add comment", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    }
                }
                val byItem = openThreadsByItem(state, comments)
                if (byItem.isNotEmpty()) {
                    SectionLabel("On the canvas")
                    // Items in reading order, then the arrows (C2: an arrow's threads are on its label block).
                    for (item in state.scene.readingOrder(state.rects) + state.connectors) {
                        val threads = byItem[item.id] ?: continue
                        CanvasPanelRow(state, item, threads, comments.linkPages, onJump = { onJump(item) })
                    }
                }
                val orphaned = comments.orphanedThreads
                if (orphaned.isNotEmpty()) {
                    SectionLabel("Not on the canvas")
                    for (thread in orphaned) ui.Thread(thread, comments, inSheet = phone, blockText = thread.orphanText, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, top = 16.dp, bottom = 8.dp))
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
}

/** A row of "On the canvas": the item (kind icon, first line, frame chip), the latest comment, the count, Jump. */
@Composable
private fun CanvasPanelRow(state: CanvasState, item: CanvasItem, threads: List<CommentThread>, links: io.hiki.app.comments.CommentLinkPages, onJump: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val latest = threads.flatMap { it.comments }.maxByOrNull { it.createdAt }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainer).clickable(role = Role.Button, onClick = onJump)
            .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp).testTag("canvas-panel-row-${item.id.value}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val kindIcon = when (item.type) {
                    CanvasItemType.Frame -> CanvasSymbols.Frame
                    CanvasItemType.PageCard -> CanvasSymbols.PageCard
                    CanvasItemType.Image -> CanvasSymbols.Image
                    CanvasItemType.Embed -> CanvasSymbols.Embed
                    else -> CanvasSymbols.Text
                }
                Icon(kindIcon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                Text(itemLabel(item), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                item.frameId?.let(state::item)?.let { frame ->
                    Text(itemLabel(frame), style = MaterialTheme.typography.labelSmall, color = colors.onSecondaryContainer, maxLines = 1,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(colors.secondaryContainer).padding(horizontal = 6.dp, vertical = 2.dp))
                }
            }
            latest?.let { comment ->
                Text("${comment.author.shownName}: ${io.hiki.app.comments.CommentPageLinkSyntax.plain(comment.body, links::titleOf)}", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Text("${threads.size}", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp))
        Box(Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onJump).semantics { contentDescription = "Jump to item" }, contentAlignment = Alignment.Center) {
            Icon(CanvasSymbols.CenterFocus, contentDescription = null, tint = colors.onSurfaceVariant)
        }
    }
}

/** Places [content] at screen px ([x], [y]). */
@Composable
internal fun AtScreen(x: Float, y: Float, content: @Composable () -> Unit) {
    Box(Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }) { content() }
}

