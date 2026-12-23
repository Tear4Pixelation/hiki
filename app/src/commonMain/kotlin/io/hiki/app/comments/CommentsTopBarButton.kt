package io.hiki.app.comments

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.CommentSymbols

/**
 * The top bar's 💬 with the open-thread count (§2; the reference's `.text-button.neutral`): opens and closes the
 * comments panel (phones: every thread in the sheet). `secondaryContainer` while the panel is open; [compact] an icon
 * button. [fallbackCount]: shown (with that count) while no page has registered its comments yet, so the button
 * stays in place across a workspace switch and only its number changes; null: no button until then.
 */
@Composable
fun CommentsTopBarButton(shell: ShellComments, compact: Boolean, modifier: Modifier = Modifier, fallbackCount: Int? = null) {
    val comments = shell.current
    val count = comments?.openThreads?.size ?: fallbackCount ?: return
    val colors = MaterialTheme.colorScheme
    val on = shell.panelOpen || comments?.sheet == CommentsSheet.All
    val label = "Comments · $count open"
    val toggle = shell::toggleAllThreads
    CommentsTooltip(label) {
        if (compact) {
            IconButton(
                onClick = toggle,
                modifier = modifier.testTag("comments-top-bar-button"),
                colors = if (on) IconButtonDefaults.iconButtonColors(containerColor = colors.secondaryContainer, contentColor = colors.onSecondaryContainer) else IconButtonDefaults.iconButtonColors(contentColor = colors.onSurfaceVariant),
            ) { Icon(CommentSymbols.Comment, contentDescription = label) }
        } else {
            TextButton(
                onClick = toggle,
                modifier = modifier.padding(end = 4.dp).height(40.dp).testTag("comments-top-bar-button"),
                contentPadding = PaddingValues(horizontal = 12.dp),
                colors = ButtonDefaults.textButtonColors(
                    containerColor = if (on) colors.secondaryContainer else Color.Transparent,
                    contentColor = if (on) colors.onSecondaryContainer else colors.onSurfaceVariant,
                ),
            ) {
                Icon(CommentSymbols.Comment, contentDescription = label, modifier = Modifier.padding(end = 8.dp).size(20.dp))
                Text(count.toString(), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** Opens the panel (phones: every thread in the sheet), or closes it. */
internal fun ShellComments.toggleAllThreads() {
    val comments = current
    if (panelOpen || comments?.sheet == CommentsSheet.All) {
        panelOpen = false
        if (comments?.sheet == CommentsSheet.All) comments.sheet = null
    } else {
        panelOpen = true
    }
}
