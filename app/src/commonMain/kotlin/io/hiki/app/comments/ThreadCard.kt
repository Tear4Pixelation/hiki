package io.hiki.app.comments

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.CommentSymbols
import io.hiki.app.presence.FacepilePerson
import io.hiki.app.presence.PresenceAvatar
import io.hiki.app.settings.HikiDateTime
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.sync.PresenceColors

/** Where a thread card shows: it changes the colours, what the card says above the comments and when it expands. */
enum class CardPlace {
    /** The margin beside the text. */
    Lane,

    /** The side panel's list. */
    Panel,

    /** The badges' popover. */
    Popover,

    /** The phone's bottom sheet. */
    Sheet,

    /** The page discussion below the title. */
    Discussion,
}

/** The quick reactions (Notion's 🙂 menu, the reference's emoji row). */
internal val QuickReactions = listOf("👍", "❤️", "😄", "🎉", "👀", "✅")

/**
 * One thread (hiki/docs/comments.md §3; the reference's `.tcard`): above the comments the "Page" tag (lists), "Block
 * deleted", "Text deleted" or "The commented text changed" and the quote; then the comments (collapsed: the first
 * clamped to three lines and "N replies"); then the resolved line with Reopen, the reply field, or the read-only note.
 */
@Composable
fun ThreadCard(
    thread: CommentThread,
    comments: PageComments,
    place: CardPlace,
    modifier: Modifier = Modifier,
    /** The block's current text, for the quote of a block thread and a text thread's live range. */
    blockText: String? = null,
    now: Long = currentMillis(),
    /** The card's shape: 12 dp corners, or its segment's shape in the page discussion's segmented list. */
    shape: Shape = RoundedCornerShape(12.dp),
) {
    val colors = MaterialTheme.colorScheme
    val active = comments.activeThreadId == thread.id
    val expanded = active || place == CardPlace.Sheet || place == CardPlace.Popover || place == CardPlace.Panel && active
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val background = when (place) {
        CardPlace.Lane -> if (active) colors.surfaceContainerHigh else colors.surfaceContainer
        CardPlace.Panel -> if (active) colors.surfaceContainerHighest else colors.surfaceContainer
        // A segment on the discussion's `surfaceContainer` container, like the properties' rows (comments.md §3).
        CardPlace.Discussion -> colors.surfaceContainerHigh
        CardPlace.Popover, CardPlace.Sheet -> colors.surfaceContainerHigh.copy(alpha = 0f)
    }
    val elevated = active && place == CardPlace.Lane
    // Opened from the Inbox: the thread (or its comment, CommentRow) glows in `tertiaryContainer` for 2 s.
    val flashed = comments.highlight.let { it?.threadId == thread.id && it.commentId == null }
    val shownBackground by androidx.compose.animation.animateColorAsState(
        if (flashed) colors.tertiaryContainer else background,
        MaterialTheme.motionScheme.slowEffectsSpec(),
    )
    Column(
        modifier
            .then(if (elevated) Modifier.shadow(3.dp, shape) else Modifier)
            .clip(shape)
            .background(shownBackground)
            .hoverable(hover)
            .then(
                if (active) Modifier else Modifier.clickable(hover, indication = null, role = Role.Button) { comments.activate(thread.id) },
            )
            .padding(start = 12.dp, top = 12.dp, end = 8.dp, bottom = 8.dp)
            .testTag("thread-card-${thread.id.value}"),
    ) {
        ThreadHeader(thread, place, blockText)
        val shownComments = if (expanded) thread.comments else thread.comments.take(1)
        shownComments.forEachIndexed { index, comment ->
            if (index > 0) Spacer(Modifier.height(16.dp))
            CommentRow(
                thread = thread,
                comment = comment,
                comments = comments,
                root = index == 0,
                clamp = !expanded,
                actionsShown = hovered || active || expanded || place == CardPlace.Panel,
                now = now,
            )
        }
        val replies = thread.comments.size - 1
        if (!expanded && replies > 0) {
            Row(
                Modifier.padding(top = 8.dp).heightIn(min = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row {
                    thread.comments.drop(1).map { it.author }.distinctBy { it.id }.take(3).forEachIndexed { index, author ->
                        CommentAvatar(author, 20.dp, Modifier.offset(x = (-4 * index).dp))
                    }
                }
                Text(
                    if (replies == 1) "1 reply" else "$replies replies",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                )
            }
        }
        ThreadFooter(thread, comments, place, expanded, now)
    }
}

/** The tag, note and quote above a thread's comments. */
@Composable
private fun ThreadHeader(thread: CommentThread, place: CardPlace, blockText: String?) {
    val inList = place == CardPlace.Panel || place == CardPlace.Sheet
    val placement = thread.placement
    if (placement == ThreadPlacement.OnPage) {
        if (inList) CardTag(CommentSymbols.Description, "Page")
        return
    }
    val orphan = placement == ThreadPlacement.Orphaned
    val deleted = placement is ThreadPlacement.TextDeleted
    val changed = placement is ThreadPlacement.OnBlock && placement.note == BlockNote.TextChanged
    when {
        orphan -> CardTag(CommentSymbols.LinkOff, "Block deleted")
        deleted -> NoteLine(CommentSymbols.FormatStrikethrough, "Text deleted")
        changed -> NoteLine(CommentSymbols.EditNote, "The commented text changed")
    }
    if (!(inList || orphan || deleted || changed)) return
    val live = if (placement is ThreadPlacement.OnText && blockText != null) {
        blockText.substring(placement.start.coerceIn(0, blockText.length), placement.endExclusive.coerceIn(0, blockText.length))
    } else {
        null
    }
    val quote = live ?: when {
        thread.level == io.hiki.core.notifications.CommentLevel.Block && !orphan && blockText != null -> blockText
        orphan -> thread.quote ?: thread.orphanText
        else -> thread.quote
    }
    if (quote.isNullOrBlank()) return
    QuoteLine(MentionSyntax.plain(quote), lost = deleted || changed)
}

@Composable
private fun CardTag(icon: ImageVector, text: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.padding(bottom = 8.dp).height(24.dp).clip(RoundedCornerShape(8.dp)).background(colors.surfaceContainerHighest).padding(start = 6.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun NoteLine(icon: ImageVector, text: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

/** The quote: a 3 dp tertiary bar (outline variant when the text is gone, then struck through), two lines at most. */
@Composable
internal fun QuoteLine(text: String, lost: Boolean = false, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.padding(end = 4.dp, bottom = 10.dp).height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp))
                .background(if (lost) colors.outlineVariant else colors.tertiary.copy(alpha = 0.7f)),
        )
        Text(
            text,
            style = MaterialTheme.typography.bodySmall.copy(textDecoration = if (lost) TextDecoration.LineThrough else null),
            color = colors.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** One comment: avatar, name, time, hover actions, body (or its edit field), reactions. */
@Composable
private fun CommentRow(
    thread: CommentThread,
    comment: Comment,
    comments: PageComments,
    root: Boolean,
    clamp: Boolean,
    actionsShown: Boolean,
    now: Long,
) {
    val colors = MaterialTheme.colorScheme
    val editing = comments.editingCommentId == comment.id
    val canComment = comments.canComment
    var menuOpen by remember { mutableStateOf(false) }
    var reactionsOpen by remember { mutableStateOf(false) }
    val flashed = comments.highlight?.commentId == comment.id
    val flash by androidx.compose.animation.animateColorAsState(
        if (flashed) colors.tertiaryContainer else colors.tertiaryContainer.copy(alpha = 0f),
        MaterialTheme.motionScheme.slowEffectsSpec(),
    )
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(flash)
            .testTag("comment-${comment.id.value}"),
    ) {
        Row(Modifier.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CommentAvatar(comment.author, 28.dp)
            Column(Modifier.weight(1f)) {
                val own = comments.isOwn(comment)
                Text(
                    comment.author.shownName + if (own) " (you)" else "",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                CommentsTooltip(fullTime(comment.createdAt)) {
                    Text(
                        relativeTime(comment.createdAt, now) + if (comment.editedAt != null) " · edited" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            if (!comment.deleted && !editing) {
                Row(Modifier.alpha(if (actionsShown || menuOpen || reactionsOpen) 1f else 0f)) {
                    if (root && canComment && !thread.resolved) {
                        SmallIconButton(CommentSymbols.Check, "Resolve", Modifier.testTag("resolve-${thread.id.value}")) { comments.setResolved(thread.id, true) }
                    }
                    if (canComment) {
                        Box {
                            SmallIconButton(CommentSymbols.AddReaction, "Add a reaction") { reactionsOpen = true }
                            ReactionMenu(reactionsOpen, onDismiss = { reactionsOpen = false }) { emoji ->
                                reactionsOpen = false
                                comments.react(comment, emoji)
                            }
                        }
                    }
                    Box {
                        SmallIconButton(CommentSymbols.MoreVert, "More", Modifier.testTag("comment-menu-${comment.id.value}")) { menuOpen = true }
                        CommentMenu(menuOpen, thread, comment, comments, root) { menuOpen = false }
                    }
                }
            }
        }
        when {
            comment.deleted -> Text(
                "Comment deleted",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, end = 4.dp),
            )
            editing -> CommentField(
                state = comments.editField,
                comments = comments,
                placeholder = "Edit comment",
                submitLabel = "Save",
                hint = "Ctrl+Enter saves · Esc cancels",
                onSubmit = comments::saveEdit,
                onCancel = comments::cancelEdit,
                alwaysShowActions = true,
                focusKey = comments.focusRequest,
                modifier = Modifier.padding(top = 12.dp, end = 4.dp),
            )
            else -> CommentBody(
                comment.body,
                me = comments.rights?.me?.value,
                mentionNames = comment.mentionNames,
                links = comments.linkPages,
                maxLines = if (clamp) 3 else Int.MAX_VALUE,
                modifier = Modifier.padding(top = 6.dp, end = 4.dp),
            )
        }
        if (!comment.deleted && !editing && !clamp && comment.reactions.isNotEmpty()) {
            Reactions(comment, comments)
        }
    }
}

/** Reaction chips: 28 dp, 8 dp corners, outlined; your own in `secondaryContainer`; then an add button. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Reactions(comment: Comment, comments: PageComments) {
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (reaction in comment.reactions) {
            val shape = RoundedCornerShape(8.dp)
            CommentsTooltip(reaction.names.joinToString(", ")) {
                Row(
                    Modifier.height(28.dp).clip(shape)
                        .then(if (reaction.mine) Modifier.background(colors.secondaryContainer) else Modifier.border(1.dp, colors.outlineVariant, shape))
                        .clickable(enabled = comments.canComment, role = Role.Button) { comments.react(comment, reaction.emoji) }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(reaction.emoji, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        reaction.count.toString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (reaction.mine) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    )
                }
            }
        }
        if (comments.canComment) {
            Box {
                SmallIconButton(CommentSymbols.AddReaction, "Add a reaction", size = 28.dp, iconSize = 18.dp) { open = true }
                ReactionMenu(open, onDismiss = { open = false }) { emoji ->
                    open = false
                    comments.react(comment, emoji)
                }
            }
        }
    }
}

@Composable
private fun ReactionMenu(expanded: Boolean, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    HikiMenu(expanded = expanded, onDismissRequest = onDismiss) {
        group {
            custom { menuColors ->
                Row(Modifier.padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (emoji in QuickReactions) {
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button) { onPick(emoji) }.testTag("reaction-$emoji"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(emoji, style = MaterialTheme.typography.titleLarge, color = menuColors.itemText)
                        }
                    }
                }
            }
        }
    }
}

/**
 * The comment's ⋮ menu (§3): Copy link, Mute replies; your own comments Edit and Delete; for Full access on others'
 * comments Delete thread (first comment) or Delete comment, disabled with "Resolve the thread first" while open.
 */
@Composable
private fun CommentMenu(expanded: Boolean, thread: CommentThread, comment: Comment, comments: PageComments, root: Boolean, onDismiss: () -> Unit) {
    HikiMenu(expanded = expanded, onDismissRequest = onDismiss) {
        group {
            item("Copy link", onClick = { onDismiss(); comments.copyLink(thread) }, leadingIcon = menuIcon(CommentSymbols.Link))
            if (comments.rights != null) {
                item(
                    if (thread.muted) "Unmute replies" else "Mute replies",
                    onClick = { onDismiss(); comments.setMuted(thread, !thread.muted) },
                    leadingIcon = menuIcon(if (thread.muted) CommentSymbols.Notifications else CommentSymbols.NotificationsOff),
                )
            }
        }
        if (comments.isOwn(comment)) {
            group {
                item("Edit", onClick = { onDismiss(); comments.startEdit(comment) }, leadingIcon = menuIcon(CommentSymbols.Edit))
                item(
                    "Delete",
                    onClick = { onDismiss(); comments.delete(thread, comment) },
                    leadingIcon = menuIcon(CommentSymbols.Delete),
                    danger = true,
                    modifier = Modifier.testTag("comment-delete"),
                )
            }
        } else {
            val enabled = comments.othersDeleteEnabled(thread, comment)
            if (enabled != null) {
                group {
                    if (enabled) {
                        item(
                            if (root) "Delete thread" else "Delete comment",
                            onClick = { onDismiss(); if (root) comments.deleteThread(thread) else comments.delete(thread, comment) },
                            leadingIcon = menuIcon(CommentSymbols.Delete),
                            danger = true,
                            modifier = Modifier.testTag("comment-delete"),
                        )
                    } else {
                        item(
                            if (root) "Delete thread" else "Delete comment",
                            onClick = {},
                            leadingIcon = menuIcon(CommentSymbols.Delete),
                            enabled = false,
                            supportingText = "Resolve the thread first",
                            modifier = Modifier.testTag("comment-delete"),
                        )
                    }
                }
            }
        }
    }
}

private fun menuIcon(icon: ImageVector): @Composable () -> Unit = { Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp)) }

/** Below the comments: resolved (with Reopen), the reply field, or why there is none. */
@Composable
private fun ThreadFooter(thread: CommentThread, comments: PageComments, place: CardPlace, expanded: Boolean, now: Long) {
    val colors = MaterialTheme.colorScheme
    when {
        thread.resolved -> Row(Modifier.padding(top = 10.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(CommentSymbols.CheckCircle, contentDescription = null, tint = colors.primary, modifier = Modifier.size(16.dp))
            Text(
                "Resolved by ${thread.resolvedBy?.shownName ?: "someone"} · ${relativeTime(thread.resolvedAt ?: now, now)}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (comments.canComment) {
                TextButton(
                    onClick = { comments.setResolved(thread.id, false) },
                    modifier = Modifier.height(32.dp).testTag("reopen-${thread.id.value}"),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                ) { Text("Reopen") }
            }
        }
        expanded && comments.canComment -> CommentField(
            state = comments.replyField(thread.id),
            comments = comments,
            placeholder = "Reply · @ to mention",
            submitLabel = "Reply",
            hint = "Ctrl+Enter",
            onSubmit = { comments.reply(thread.id) },
            onCancel = { comments.cancelReply(thread.id) },
            alwaysShowActions = false,
            focusKey = null,
            modifier = Modifier.padding(top = 12.dp, end = 4.dp).testTag("reply-field-${thread.id.value}"),
        )
        expanded && place != CardPlace.Panel -> ReadOnlyNote(comments)
    }
}

/** "You can view, but not comment" (§5). */
@Composable
internal fun ReadOnlyNote(comments: PageComments, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.padding(top = 12.dp, bottom = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(CommentSymbols.Lock, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        Text("You can view, but not comment", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

/** A person's avatar in their presence colour with one letter (ui-presence.md), a link guest in grey. */
@Composable
internal fun CommentAvatar(author: CommentAuthor, size: Dp, modifier: Modifier = Modifier) {
    val person = remember(author) {
        FacepilePerson(
            id = author.id,
            name = author.displayName,
            letter = author.displayName.trim().take(1).uppercase(),
            colorIndex = PresenceColors.indexOf(author.id),
            guest = author.kind == AuthorKind.Link,
        )
    }
    PresenceAvatar(person, size, modifier)
}

/** A 32 dp icon button with a 20 dp glyph and its tooltip (the reference's `.icon-button.sm`). */
@Composable
internal fun SmallIconButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    size: Dp = 32.dp,
    iconSize: Dp = 20.dp,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    CommentsTooltip(label) {
        IconButton(onClick = onClick, enabled = enabled, modifier = modifier.size(size)) {
            Icon(icon, contentDescription = label, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(iconSize))
        }
    }
}

/** A plain M3 tooltip below [content]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CommentsTooltip(text: String, content: @Composable () -> Unit) {
    if (text.isEmpty()) {
        content()
        return
    }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(text) } },
        state = rememberTooltipState(),
        content = content,
    )
}

internal fun currentMillis(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

/** "Just now", "5 min ago", "2 h ago", "Yesterday", …; the date from a week on. */
internal fun relativeTime(epochMillis: Long, now: Long): String = HikiDateTime.ago(epochMillis, now).replaceFirstChar { it.uppercase() }

/** The full time for the tooltip: "27 Nov 2026, 09:30". */
internal fun fullTime(epochMillis: Long): String {
    val minutesOfDay = ((epochMillis / 60_000L) % (24 * 60)).toInt().let { if (it < 0) it + 24 * 60 else it }
    return HikiDateTime.dateTime(HikiDateTime.dayOf(epochMillis), minutesOfDay / 60, minutesOfDay % 60)
}
