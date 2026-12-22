package io.hiki.app.comments

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.CommentSymbols

/**
 * The comments panel (hiki/docs/comments.md §2, §3; the reference's `.panel`, an M3 standard side sheet, 360 dp,
 * `surfaceContainerLow`): "Comments" and Close, the Open / Resolved connected button group with counts, the threads
 * newest activity first, "Not on the page" for threads whose block is gone, "In embedded blocks · *Title*" for the
 * threads of embedded source pages on the blocks shown here (docs/embeds.md §6.1), and the read-only note for Can view.
 */
@Composable
fun CommentsPanel(comments: PageComments, onClose: () -> Unit, modifier: Modifier = Modifier, overlay: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val shape = if (overlay) RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp) else RoundedCornerShape(topStart = 16.dp)
    Column(
        modifier
            .width(CommentsMetrics.PanelWidth)
            .fillMaxHeight()
            .then(if (overlay) Modifier.shadow(2.dp, shape) else Modifier)
            .clip(shape)
            .background(colors.surfaceContainerLow)
            .testTag("comments-panel"),
    ) {
        PanelHead("Comments", onClose)
        FilterButtons(comments)
        val now = currentMillis()
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val draft = comments.draft
            val resolvedFilter = comments.filter == CommentsFilter.Resolved
            // Embedded source pages with threads (or a draft) on the blocks shown here.
            val embeddedGroups = comments.embedded.map { source -> source to comments.shownEmbeddedThreads(source, resolved = resolvedFilter) }
                .filter { (source, threads) -> threads.isNotEmpty() || (!resolvedFilter && source.draft != null) }
            if (draft != null && comments.filter == CommentsFilter.Open) item(key = "draft") { DraftCard(comments, CardPlace.Panel) }
            if (comments.filter == CommentsFilter.Resolved) {
                val resolved = comments.resolvedThreads
                if (resolved.isEmpty() && embeddedGroups.isEmpty()) item(key = "empty") { EmptyState(CommentSymbols.TaskAlt, "No resolved threads", "Threads you resolve move here, with a way to reopen them.") }
                items(resolved, key = { it.id.value }) { thread -> PanelCard(thread, comments, now) }
            } else {
                val open = comments.panelOpenThreads
                val orphaned = comments.orphanedThreads
                if (open.isEmpty() && orphaned.isEmpty() && draft == null && embeddedGroups.isEmpty()) {
                    item(key = "empty") {
                        EmptyState(
                            CommentSymbols.Comment,
                            "No open comments",
                            if (comments.canComment) "Select text and choose Comment, or use the comment button beside a block." else "Comments on this page show here.",
                        )
                    }
                }
                items(open, key = { it.id.value }) { thread -> PanelCard(thread, comments, now) }
                if (orphaned.isNotEmpty()) {
                    item(key = "orphaned-label") {
                        Column {
                            Text("Not on the page", style = MaterialTheme.typography.titleSmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 4.dp))
                            Text(
                                "Their blocks were deleted. Restoring a block brings its threads back.",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp).padding(bottom = 8.dp),
                            )
                        }
                    }
                    items(orphaned, key = { it.id.value }) { thread -> PanelCard(thread, comments, now) }
                }
            }
            for ((source, threads) in embeddedGroups) {
                val sourceKey = source.pageId.value
                item(key = "embedded-label-$sourceKey") {
                    Text(
                        "In embedded blocks · ${source.title}",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 4.dp).testTag("comments-embedded-group"),
                    )
                }
                if (!resolvedFilter && source.draft != null) item(key = "embedded-draft-$sourceKey") { DraftCard(source, CardPlace.Panel) }
                val ordered = if (resolvedFilter) threads else threads.sortedByDescending { it.lastActivity }
                items(ordered, key = { "$sourceKey:${it.id.value}" }) { thread -> PanelCard(thread, source, now) }
            }
        }
        val rights = comments.rights
        if (rights != null && !rights.canComment) {
            Row(Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(CommentSymbols.Lock, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                Text("You can view this page, but not comment.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun PanelCard(thread: CommentThread, comments: PageComments, now: Long) {
    ThreadCard(thread, comments, CardPlace.Panel, blockText = thread.blockOf()?.let(comments.blockText), now = now)
}

/** The panel's and the sheet's head: the title (Title Large) and Close. */
@Composable
internal fun PanelHead(title: String, onClose: () -> Unit, height: androidx.compose.ui.unit.Dp = 64.dp) {
    Row(Modifier.fillMaxWidth().height(height).padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        SmallIconButton(CommentSymbols.Close, "Close", size = 40.dp, iconSize = 24.dp, modifier = Modifier.testTag("comments-panel-close"), onClick = onClose)
    }
}

/**
 * Open / Resolved: an M3 Expressive connected button group (40 dp, 2 dp gaps, full outer corners, 8 dp inner ones; the
 * selected button `secondaryContainer` with a check and full corners).
 */
@Composable
internal fun FilterButtons(comments: PageComments) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        // Threads of embedded source pages on the blocks shown here count too (docs/embeds.md §6.1).
        val embeddedOpen = comments.embedded.sumOf { source -> comments.shownEmbeddedThreads(source).size }
        val embeddedResolved = comments.embedded.sumOf { source -> comments.shownEmbeddedThreads(source, resolved = true).size }
        val entries = listOf(
            CommentsFilter.Open to "Open · ${comments.openThreads.size + embeddedOpen}",
            CommentsFilter.Resolved to "Resolved · ${comments.resolvedThreads.size + embeddedResolved}",
        )
        entries.forEachIndexed { index, (filter, label) ->
            val selected = comments.filter == filter
            val outer = 20.dp
            val inner by animateDpAsState(if (selected) outer else 8.dp, MaterialTheme.motionScheme.fastSpatialSpec())
            val shape = if (index == 0) {
                RoundedCornerShape(topStart = outer, bottomStart = outer, topEnd = inner, bottomEnd = inner)
            } else {
                RoundedCornerShape(topStart = inner, bottomStart = inner, topEnd = outer, bottomEnd = outer)
            }
            Row(
                Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(shape)
                    .background(if (selected) colors.secondaryContainer else colors.surfaceContainerHighest)
                    .clickable(role = Role.RadioButton) { comments.filter = filter }
                    .semantics { this.selected = selected; role = Role.RadioButton }
                    .testTag("comments-filter-${filter.name.lowercase()}"),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val content = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant
                if (selected) Icon(CommentSymbols.Check, contentDescription = null, tint = content, modifier = Modifier.padding(end = 6.dp).size(18.dp))
                Text(label, style = MaterialTheme.typography.labelLarge, color = content)
            }
        }
    }
}

@Composable
private fun EmptyState(icon: ImageVector, title: String, text: String) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, contentDescription = null, tint = colors.outline, modifier = Modifier.size(40.dp))
        Text(title, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, textAlign = TextAlign.Center)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/**
 * A thread being started (the reference's draft card): you, the quote in lists, and the field ("Comment · @ to
 * mention", Ctrl+Enter posts, Esc cancels).
 */
@Composable
fun DraftCard(comments: PageComments, place: CardPlace, modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(12.dp)) {
    val draft = comments.draft ?: return
    val colors = MaterialTheme.colorScheme
    val background = when (place) {
        CardPlace.Lane -> colors.surfaceContainerHigh
        CardPlace.Panel -> colors.surfaceContainerHighest
        CardPlace.Discussion -> colors.surfaceContainerHigh
        else -> colors.surfaceContainerHigh.copy(alpha = 0f)
    }
    Column(
        modifier
            .then(if (place == CardPlace.Lane) Modifier.shadow(3.dp, shape) else Modifier)
            .clip(shape)
            .background(background)
            .padding(start = 12.dp, top = 12.dp, end = 8.dp, bottom = 8.dp)
            .testTag("draft-card"),
    ) {
        if (place == CardPlace.Panel || place == CardPlace.Sheet) {
            if (draft.target == CommentTarget.Page) {
                Text("Comment on the page", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
            } else {
                val quote = draft.quote ?: (draft.target as? CommentTarget.Block)?.blockId?.let(comments.blockText)
                if (!quote.isNullOrBlank()) QuoteLine(MentionSyntax.plain(quote))
            }
        }
        val rights = comments.rights
        Row(Modifier.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (rights != null) CommentAvatar(CommentAuthor(rights.me.value, rights.myName), 28.dp)
            Text((rights?.myName ?: "You") + " (you)", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
        }
        CommentField(
            state = comments.draftField,
            comments = comments,
            placeholder = "Comment · @ to mention",
            submitLabel = "Comment",
            hint = "Ctrl+Enter",
            onSubmit = comments::postDraft,
            onCancel = comments::cancelDraft,
            alwaysShowActions = true,
            focusKey = comments.focusRequest,
            minLines = 2,
            modifier = Modifier.padding(top = 12.dp, end = 4.dp),
        )
    }
}
