package io.hiki.app.comments

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.CommentSymbols
import io.hiki.app.identity.ConnectedRow
import io.hiki.app.identity.SegmentedGroup
import io.hiki.app.identity.segmentShape
import io.hiki.app.properties.PropertiesMetrics

/**
 * The title's 💬 (§2, decision 2): after the title on hover (or focus, or always on touch); with page threads it stays,
 * with their count. A click opens the page discussion with the composer focused when there is none yet.
 */
@Composable
fun TitleCommentButton(comments: PageComments, titleHovered: Boolean, touch: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val count = comments.pageThreads.size
    val canStart = comments.canComment
    if (count == 0 && !canStart) return
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val shown = count > 0 || titleHovered || hovered || touch
    val alpha by animateFloatAsState(if (shown) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec())
    val shape = RoundedCornerShape(16.dp)
    CommentsTooltip(if (count > 0) "Page comments" else "Comment on the page (${commentShortcutLabel()})") {
        Row(
            modifier
                .alpha(alpha)
                .heightIn(min = 32.dp)
                .widthIn(min = 32.dp)
                .clip(shape)
                .hoverable(hover)
                .background(if (hovered) colors.onSurface.copy(alpha = 0.08f) else colors.onSurface.copy(alpha = 0f))
                .clickable(role = Role.Button) {
                    if (count > 0) {
                        comments.discussionExpanded = true
                        if (canStart) comments.start(CommentTarget.Page)
                    } else {
                        comments.start(CommentTarget.Page)
                    }
                }
                .padding(start = if (count > 0) 8.dp else 6.dp, end = if (count > 0) 10.dp else 6.dp)
                .testTag("title-comment-button"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        ) {
            Icon(if (count > 0) CommentSymbols.Comment else CommentSymbols.AddComment, contentDescription = "Comment on the page", tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
            if (count > 0) Text(count.toString(), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
        }
    }
}

/** The page discussion's numbers (comments.md §3 "Page discussion"). */
internal object DiscussionMetrics {
    /** Above the container: a little air under the chips or the properties container. */
    val Top = 8.dp

    /** Below the container to the first block (blocks have 3 dp padding of their own). */
    val Bottom = 20.dp
}

/**
 * The page discussion (§3, decision 2): below the title, above the first block. One container in the properties'
 * colour and shape (`surfaceContainer`, 24 dp corners, 8 dp padding) holding a segmented list (2 dp gaps, 16 dp outer
 * and 4 dp inner corners, `surfaceContainerHigh` like the properties' rows): "Show N more" while collapsed to the latest
 * two threads, the threads, and last "Add comment" (or the draft) for those who can comment. Nothing without page
 * threads (the title's 💬 starts one).
 */
@Composable
fun PageDiscussion(comments: PageComments, modifier: Modifier = Modifier) {
    val threads = comments.pageThreads
    val drafting = comments.draft?.target == CommentTarget.Page
    if (threads.isEmpty() && !drafting) return
    val colors = MaterialTheme.colorScheme
    val now = currentMillis()
    val hidden = if (comments.discussionExpanded) 0 else (threads.size - 2).coerceAtLeast(0)
    val shown = threads.drop(hidden)
    val composer = drafting || comments.canComment
    val count = (if (hidden > 0) 1 else 0) + shown.size + (if (composer) 1 else 0)
    val tone = colors.surfaceContainerHigh
    Column(
        modifier
            .fillMaxWidth()
            .padding(top = DiscussionMetrics.Top, bottom = DiscussionMetrics.Bottom)
            .testTag("page-discussion")
            .background(colors.surfaceContainer, RoundedCornerShape(PropertiesMetrics.OuterCorner))
            .padding(PropertiesMetrics.SegmentPadding),
    ) {
        SegmentedGroup {
            var index = 0
            if (hidden > 0) {
                ConnectedRow(
                    index = index++,
                    count = count,
                    headline = "Show $hidden more",
                    tone = tone,
                    headlineColor = colors.primary,
                    onClick = { comments.discussionExpanded = true },
                    leading = { Icon(io.hiki.app.icons.PropertySymbols.ExpandMore, contentDescription = null, tint = colors.primary, modifier = Modifier.size(24.dp)) },
                    modifier = Modifier.testTag("discussion-show-more"),
                )
            }
            for (thread in shown) {
                ThreadCard(thread, comments, CardPlace.Discussion, Modifier.fillMaxWidth(), now = now, shape = segmentShape(index++, count))
            }
            if (drafting) {
                DraftCard(comments, CardPlace.Discussion, Modifier.fillMaxWidth(), shape = segmentShape(index, count))
            } else if (comments.canComment) {
                ConnectedRow(
                    index = index,
                    count = count,
                    headline = "Add comment",
                    tone = tone,
                    onClick = { comments.start(CommentTarget.Page) },
                    leading = { Icon(CommentSymbols.AddComment, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp)) },
                    modifier = Modifier.testTag("discussion-composer"),
                )
            }
        }
    }
}

/** The shortcut shown in tooltips and menus: Ctrl+Shift+M on the desktop, Ctrl+Alt+M in browsers (§2). */
fun commentShortcutLabel(): String = when {
    io.hiki.app.platform.isWebPlatform() -> "Ctrl+Alt+M"
    io.hiki.app.platform.isApplePlatform() -> "⌘+Shift+M"
    else -> "Ctrl+Shift+M"
}

