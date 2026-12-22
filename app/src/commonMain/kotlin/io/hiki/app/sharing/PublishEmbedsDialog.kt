package io.hiki.app.sharing

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.EmbedSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.publish.UnpublishedEmbedSource

/**
 * "Some embedded pages aren't published" (docs/embeds.md §6.3, decided; mockup Screen "Publish"): shown on every publish
 * whose site embeds pages outside it. Rows open the page in the app; pages the publisher can't open are counted, not
 * named. **Look at them first** cancels (the Publish tab stays as it was), **Publish anyway** publishes and those embeds
 * read "Not published" on the site.
 */
@Composable
internal fun UnpublishedEmbedsDialog(publish: SharePublishState, sources: List<UnpublishedEmbedSource>) {
    val named = sources.filter { it.title != null }
    val hidden = sources.size - named.size
    val pageCount = if (sources.size == 1) "1 page" else "${sources.size} pages"
    ShareSmallDialogFrame(
        title = "Some embedded pages aren't published",
        onDismiss = publish::closeDialog,
        icon = ShareSymbols.Public,
        testTag = "publish-embeds-dialog",
        actions = {
            DialogTextButton("Look at them first", publish::closeDialog, modifier = Modifier.testTag("publish-embeds-look"))
            ConfirmButton("Publish anyway", publish::publishAnyway, modifier = Modifier.testTag("publish-embeds-anyway"))
        },
    ) {
        val title = publish.pageTitle.ifBlank { "Untitled" }
        DialogLede("$title embeds blocks from $pageCount that aren't part of this publish. On the site, those embeds show “Not published”.")
        if (named.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            ConnectedList {
                named.forEachIndexed { index, source ->
                    ShareListRow(
                        index,
                        named.size,
                        source.title.orEmpty(),
                        supporting = source.path.takeIf { it.isNotEmpty() }?.let { AnnotatedString(it.joinToString(" / ")) },
                        leading = { LeadTile(EmbedSymbols.Stacks, TileTone.Warning) },
                        trailing = { Icon(ShareSymbols.OpenInNew, contentDescription = "Open", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp)) },
                        onClick = { publish.openEmbeddedPage(source) },
                        modifier = Modifier.testTag("publish-embeds-row"),
                    )
                }
            }
        }
        if (hidden > 0) {
            Spacer(Modifier.height(12.dp))
            val counted = if (hidden == 1) "1 page you can't open" else "$hidden pages you can't open"
            Text(
                if (named.isEmpty()) counted.replaceFirstChar { it.uppercase() } else "and $counted",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp).testTag("publish-embeds-hidden"),
            )
        }
    }
}
