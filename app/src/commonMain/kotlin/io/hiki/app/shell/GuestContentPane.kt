package io.hiki.app.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import io.hiki.app.theme.ContentPaneMetrics
import io.hiki.app.theme.ContentPaneTheme

/**
 * The wide shell's raised content pane for a screen without a workspace (guest-accounts.md §4, "No access yet"): the
 * same margins, corners and pane tone as [AppShell]'s, so the guest's empty state sits where a page would.
 */
@Composable
internal fun GuestContentPane(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(ContentPaneMetrics.Corner)
    ContentPaneTheme {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(top = ContentPaneMetrics.Margin, end = ContentPaneMetrics.Margin, bottom = ContentPaneMetrics.Margin)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surface),
            content = content,
        )
    }
}
