package io.hiki.app.comments

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hiki.app.icons.CommentSymbols
import io.hiki.app.sharing.ConfirmButton
import io.hiki.app.sharing.DialogLede
import io.hiki.app.sharing.DialogTextButton
import io.hiki.app.sharing.ShareEntryHost
import io.hiki.app.sharing.ShareSmallDialogFrame
import io.hiki.app.sharing.ShareZoneEntryScope
import io.hiki.app.sharing.shareRowEntry
import io.hiki.app.sharing.shareZoneEntry

/**
 * "Share this page with Tom?" (hiki/docs/comments.md §6, user decision 2026-11-27): an M3 basic dialog with the
 * `person_add` icon; the body says why, the summary row (`surfaceContainerHighest`, 16 dp corners) shows the person's
 * 32 dp avatar, name and "Can view · this page and its subpages". **Remove mention** (TextButton, start) and **Share
 * and mention** (FilledTonal, end, default); Esc and the scrim mean Remove mention. Without Full access the body says
 * so and Remove mention is the only action. Opening: the card, then its rows staggered (ShareEntry.kt).
 */
@Composable
fun MentionShareDialog(request: MentionShareRequest) {
    val candidate = request.candidate
    val first = candidate.displayName.trim().substringBefore(' ').ifEmpty { candidate.displayName }
    val remove = { request.onDecided(false) }
    Dialog(onDismissRequest = remove, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ShareEntryHost(loaded = true) {
            ShareSmallDialogFrame(
                title = "Share this page with $first?",
                onDismiss = remove,
                icon = CommentSymbols.PersonAdd,
                testTag = "mention-share-dialog",
                modifier = Modifier
                    .shareZoneEntry(0)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                            remove()
                            true
                        } else {
                            false
                        }
                    },
                actions = {
                    // Remove mention is the dismissive action at the start; Share and mention confirms at the end.
                    DialogTextButton("Remove mention", remove)
                    Spacer(Modifier.weight(1f))
                    if (request.canShare) {
                        ConfirmButton("Share and mention", onClick = { request.onDecided(true) }, modifier = Modifier.testTag("mention-share-confirm"))
                    }
                },
            ) {
                ShareZoneEntryScope(0) {
                    DialogLede(
                        "${candidate.displayName} can’t see “${request.pageTitle}”, so the mention wouldn’t reach them.",
                        modifier = Modifier.shareRowEntry(),
                    )
                }
                if (request.canShare) {
                    ShareZoneEntryScope(1) {
                        Spacer(Modifier.height(16.dp))
                        Row(
                            Modifier
                                .shareZoneEntry(1)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            CommentAvatar(CommentAuthor(candidate.userId.value, candidate.displayName), 32.dp, Modifier.shareRowEntry())
                            Column(Modifier.weight(1f).shareRowEntry()) {
                                Text(candidate.displayName, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                                Text("Can view · this page and its subpages", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        DialogLede(
                            "They can then read the page and its comments. You can change the level later in Share.",
                            modifier = Modifier.shareRowEntry(),
                        )
                    }
                } else {
                    ShareZoneEntryScope(1) {
                        Spacer(Modifier.height(12.dp))
                        DialogLede(
                            "Only people with Full access can share this page. Ask one of them, or remove the mention.",
                            modifier = Modifier.shareRowEntry(),
                        )
                    }
                }
            }
        }
    }
}
