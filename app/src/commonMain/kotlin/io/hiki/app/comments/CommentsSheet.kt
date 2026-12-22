package io.hiki.app.comments

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.CommentSymbols
import io.hiki.core.model.BlockId

/** Phones (§3): the pill under a block with threads (32 dp, `secondaryContainer`, 💬 and the count). */
@Composable
fun BlockCommentPill(comments: PageComments, blockId: BlockId, modifier: Modifier = Modifier) {
    val count = comments.threadsOn(blockId).size
    if (count == 0) return
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .padding(top = 4.dp, bottom = 8.dp)
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.secondaryContainer)
            .clickable(role = Role.Button) { comments.sheet = CommentsSheet.Block(blockId) }
            .padding(start = 8.dp, end = 12.dp)
            .testTag("comment-pill"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(CommentSymbols.Comment, contentDescription = null, tint = colors.onSecondaryContainer, modifier = Modifier.size(18.dp))
        Text(if (count == 1) "1 comment" else "$count comments", style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer)
    }
}

/**
 * The phone's bottom sheet (§2 "Phone", the reference's `.sheet`: 28 dp top corners, `surfaceContainerLow`, the drag
 * handle): one block's threads, every thread (the top bar's 💬, with Open / Resolved), or a new comment.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommentsBottomSheet(comments: PageComments) {
    val sheet = comments.sheet ?: return
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = {
            if (sheet == CommentsSheet.Draft) comments.cancelDraft()
            comments.sheet = null
        },
        sheetState = state,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.testTag("comments-sheet"),
    ) {
        val now = currentMillis()
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.86f)) {
            when (sheet) {
                CommentsSheet.Draft -> {
                    PanelHead("New comment", onClose = { comments.cancelDraft() }, height = 56.dp)
                    Column(Modifier.padding(horizontal = 12.dp)) { DraftCard(comments, CardPlace.Sheet) }
                }
                CommentsSheet.All -> {
                    PanelHead("Comments", onClose = { comments.sheet = null }, height = 56.dp)
                    FilterButtons(comments)
                    val threads = if (comments.filter == CommentsFilter.Open) comments.panelOpenThreads + comments.orphanedThreads else comments.resolvedThreads
                    SheetList(threads, comments, now)
                }
                is CommentsSheet.Block -> {
                    PanelHead("Comments", onClose = { comments.sheet = null }, height = 56.dp)
                    SheetList(comments.threadsOn(sheet.blockId), comments, now)
                    if (comments.canComment && comments.draft == null) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.End) {
                            androidx.compose.material3.TextButton(
                                onClick = {
                                    comments.start(CommentTarget.Block(sheet.blockId))
                                    comments.sheet = CommentsSheet.Draft
                                },
                                contentPadding = PaddingValues(horizontal = 12.dp),
                            ) {
                                Icon(CommentSymbols.AddComment, contentDescription = null, modifier = Modifier.padding(end = 8.dp).size(20.dp))
                                Text("Comment on this block")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetList(threads: List<CommentThread>, comments: PageComments, now: Long) {
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp)) {
        items(threads, key = { it.id.value }) { thread ->
            Column {
                ThreadCard(thread, comments, CardPlace.Sheet, blockText = thread.blockOf()?.let(comments.blockText), now = now)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}
