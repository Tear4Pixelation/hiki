package io.hiki.app.identity

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.accounts.DirectoryEntry
import io.hiki.app.accounts.WorkspaceEntry
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.sharing.ConfirmButton
import io.hiki.app.sharing.ConnectedList
import io.hiki.app.sharing.DialogLede
import io.hiki.app.sharing.DialogTextButton
import io.hiki.app.sharing.GroupHead
import io.hiki.app.sharing.PlaceAvatar
import io.hiki.app.sharing.ShareListRow
import io.hiki.app.sharing.ShareNote
import io.hiki.app.sharing.ShareSmallDialogFrame
import io.hiki.app.sidebar.NewPill
import io.hiki.core.accounts.GroupRef
import kotlin.time.Clock

/*
 * The consent screens of ui-groups.md §5 (reference Protiki/groups/groups.html, screen "notice"): the New notice banner
 * (alternative A), Hide's ask when changes wait, Browse's "Hidden by you", and their words. The pill and the rail rows
 * live in the sidebar (`NewPill`, `SharedWithMeRail`).
 */

/** "an Ontic group" / "a Family group": the article for [word]. */
private fun articleFor(word: String): String = if (word.firstOrNull()?.lowercaseChar() in setOf('a', 'e', 'i', 'o', 'u')) "an" else "a"

/**
 * The banner's sentence (§5.1 A), `**` marking the bold names: "You can see **Research** because you’re in
 * **Engineering**, an Ontic group. It now syncs to this device." A workspace group reads "…, a group in Ontic Labs";
 * several groups "**Engineering** and **Design guild**"; none (an admin added you) "…because an admin added you."; a
 * shared (guest) workspace "**Jan’s notes** shared pages with you…".
 */
fun newWorkspaceNoticeText(workspaceName: String, reachedVia: List<GroupRef>, isGuest: Boolean): String {
    val tail = " It now syncs to this device."
    if (reachedVia.isEmpty()) {
        return if (isGuest) "**$workspaceName** shared pages with you.$tail" else "You can see **$workspaceName** because an admin added you.$tail"
    }
    val names = reachedVia.map { "**${it.name}**" }
    val joined = if (names.size == 1) names.single() else names.dropLast(1).joinToString(", ") + " and " + names.last()
    val first = reachedVia.first()
    val kind = when {
        reachedVia.size > 1 -> ""
        first.scope.kind == "org" -> ", ${articleFor(first.scope.name)} ${first.scope.name} group"
        else -> ", a group in ${first.scope.name}"
    }
    val subject = if (isGuest) "Pages of **$workspaceName** are shared with you" else "You can see **$workspaceName**"
    return "$subject because you’re in $joined$kind.$tail"
}

/**
 * The hide snackbar (§5.2): "Research is hidden on all your devices. Bring it back from Browse Ontic workspaces."
 * [browseName] is the name Browse carries (the server's, M9.1) for a shared workspace; null: "Hidden workspaces".
 */
fun hiddenWorkspaceText(workspaceName: String, browseName: String?): String =
    "$workspaceName is hidden on all your devices. Bring it back from " + if (browseName != null) "Browse $browseName workspaces." else "Hidden workspaces."

/** After Show (§5.3): "Research is back. It syncs to this device again." */
fun shownWorkspaceText(workspaceName: String): String = "$workspaceName is back. It syncs to this device again."

/** "hidden today" / "hidden yesterday" / "hidden 3 November" (§5.3), from [hiddenAt] (epoch ms); null: "hidden". */
fun hiddenWhenText(hiddenAt: Long?, now: Long = Clock.System.now().toEpochMilliseconds()): String {
    if (hiddenAt == null) return "hidden"
    // Civil days as the app's other dates count them (`civilDate`).
    val days = now.floorDiv(DAY_MILLIS) - hiddenAt.floorDiv(DAY_MILLIS)
    return when (days) {
        0L -> "hidden today"
        1L -> "hidden yesterday"
        else -> "hidden ${dayAndMonth(hiddenAt, civilDate(now).first)}"
    }
}

private const val DAY_MILLIS: Long = 86_400_000L

/** A hidden workspace's supporting line (§5.3): "Through Engineering · hidden today · not synced". */
fun hiddenSupportText(entry: WorkspaceEntry, now: Long = Clock.System.now().toEpochMilliseconds()): String =
    listOfNotNull(
        entry.reachedVia.firstOrNull()?.let { "Through ${it.name}" } ?: entry.organizationName?.takeIf { entry.isGuest },
        hiddenWhenText(entry.hiddenAt, now),
        "not synced",
    ).joinToString(" · ")

/** [text] with `**bold**` parts in SemiBold (the banner's `b`). */
private fun boldNames(text: String): AnnotatedString = buildAnnotatedString {
    text.split("**").forEachIndexed { index, part ->
        if (index % 2 == 1) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(part) } else append(part)
    }
}

/**
 * The New notice (§5.1, alternative A): the sync banner's shape (16 dp corners, 8 × 8 × 8 × 16 padding, 12 dp gaps) in
 * `tertiaryContainer` under the top bar, the 20 dp `group` icon, the New pill inline before the sentence, then **Hide**
 * and **Got it** (text buttons in the content colour, 12 dp apart). It stays until one is pressed. Narrow (phone) the
 * buttons wrap under the sentence, end-aligned, as the reference's `flex-wrap`.
 */
@Composable
internal fun NewWorkspaceBanner(text: String, onHide: () -> Unit, onGotIt: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val content = colors.onTertiaryContainer
    val sentence = buildAnnotatedString {
        appendInlineContent("new", "New")
        append(" ")
        append(boldNames(text))
    }
    val pill = mapOf(
        // The pill is 40.8 dp wide in the reference (8 dp padding each side of "New" in 11 sp semibold).
        "new" to InlineTextContent(Placeholder(41.sp, 20.sp, PlaceholderVerticalAlign.TextCenter)) { NewPill() },
    )
    val buttonColors = ButtonDefaults.textButtonColors(contentColor = content)
    val buttons: @Composable () -> Unit = {
        // 40 dp buttons as the sync banner's (no 48 dp touch-target inflation inside the 56 dp banner).
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalMinimumInteractiveComponentSize provides 0.dp) {
            TextButton(onClick = onHide, colors = buttonColors, modifier = Modifier.testTag("new-banner-hide")) { Text("Hide") }
            Spacer(Modifier.width(12.dp))
            TextButton(onClick = onGotIt, colors = buttonColors, modifier = Modifier.testTag("new-banner-got-it")) { Text("Got it") }
        }
    }
    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.tertiaryContainer)
            .testTag("new-workspace-banner"),
    ) {
        val narrow = maxWidth < 600.dp
        if (narrow) {
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(IdentitySymbols.Group, contentDescription = null, tint = content, modifier = Modifier.size(20.dp).testTag("new-banner-icon"))
                    Spacer(Modifier.width(12.dp))
                    Text(sentence, inlineContent = pill, style = MaterialTheme.typography.bodyMedium, color = content, modifier = Modifier.weight(1f).padding(end = 8.dp))
                }
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) { buttons() }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp).heightIn(min = 40.dp),
            ) {
                Icon(IdentitySymbols.Group, contentDescription = null, tint = content, modifier = Modifier.size(20.dp).testTag("new-banner-icon"))
                Spacer(Modifier.width(12.dp))
                Text(sentence, inlineContent = pill, style = MaterialTheme.typography.bodyMedium, color = content, modifier = Modifier.weight(1f).padding(vertical = 4.dp))
                Spacer(Modifier.width(12.dp))
                buttons()
            }
        }
    }
}

/**
 * Hide when changes wait (§5.2 "with unsent changes it first asks to export, as A21's lost workspace"): "Hide Research?",
 * the lede, Cancel · Export my changes · **Hide** (errorContainer: this device's copy goes with them).
 */
@Composable
internal fun HideWithChangesDialog(workspaceName: String, pendingChanges: Int, onExport: () -> Unit, onHide: () -> Unit, onDismiss: () -> Unit) {
    ShareSmallDialogFrame(
        title = "Hide $workspaceName?",
        onDismiss = onDismiss,
        testTag = "hide-with-changes",
        actions = {
            DialogTextButton("Cancel", onDismiss)
            DialogTextButton("Export my changes", onExport, modifier = Modifier.testTag("hide-export"))
            ConfirmButton("Hide", onHide, destructive = true, modifier = Modifier.testTag("hide-confirm"))
        },
    ) {
        val changes = if (pendingChanges == 1) "**1 change**" else "**$pendingChanges changes**"
        DialogLede("$changes to **$workspaceName** haven't synced yet. Hiding it deletes this device's copy, so they'd be lost. Export them first, or wait until it's synced.")
    }
}

/**
 * "<Organization> workspaces" (§5.3, replacing M8.6's TEMPORARY Browse dialog): **Hidden by you** with **Show**
 * (tonal) and its note, **Open to join** with **Join**, **Closed** (disabled rows), then **Done**. Without an
 * organization ([title] "Hidden workspaces") only the hidden ones.
 */
@Composable
internal fun WorkspacesBrowseDialog(
    title: String,
    organizationName: String?,
    hidden: List<WorkspaceEntry>,
    joinable: List<DirectoryEntry>,
    closed: List<DirectoryEntry>,
    onShow: (WorkspaceEntry) -> Unit,
    onJoin: (DirectoryEntry) -> Unit,
    onDismiss: () -> Unit,
) = androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalMinimumInteractiveComponentSize provides 0.dp) {
    // 40 dp buttons as in the reference (the Share dialog's rule: no 48 dp touch-target inflation).
    ShareSmallDialogFrame(
        title = title,
        onDismiss = onDismiss,
        testTag = "browse-workspaces",
        actions = { ConfirmButton("Done", onDismiss, modifier = Modifier.testTag("browse-done")) },
    ) {
        var first = true
        if (hidden.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().testTag("browse-hidden")) {
                GroupHead("Hidden by you")
                ConnectedList {
                    hidden.forEachIndexed { index, entry ->
                        ShareListRow(
                            index = index,
                            count = hidden.size,
                            headline = entry.name,
                            supporting = AnnotatedString(hiddenSupportText(entry)),
                            leading = { PlaceAvatar(entry.name, size = 40.dp) },
                            trailing = { ConfirmButton("Show", { onShow(entry) }, compact = true, modifier = Modifier.testTag("browse-show-${entry.id}")) },
                            tall = true,
                            modifier = Modifier.testTag("browse-hidden-${entry.id}"),
                        )
                    }
                }
                ShareNote(AnnotatedString("Hidden workspaces keep your access. Show one to sync it again; nobody is told either way."), io.hiki.app.icons.ShareSymbols.Info)
            }
            first = false
        }
        if (joinable.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(top = if (first) 0.dp else 16.dp).testTag("browse-open")) {
                GroupHead("Open to join")
                ConnectedList {
                    joinable.forEachIndexed { index, entry ->
                        ShareListRow(
                            index = index,
                            count = joinable.size,
                            headline = entry.name,
                            supporting = AnnotatedString("Open"),
                            leading = { PlaceAvatar(entry.name, size = 40.dp) },
                            trailing = { ConfirmButton("Join", { onJoin(entry) }, compact = true, modifier = Modifier.testTag("browse-join-${entry.id}")) },
                            tall = true,
                            modifier = Modifier.testTag("browse-${entry.id}"),
                        )
                    }
                }
            }
            first = false
        }
        if (closed.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(top = if (first) 0.dp else 16.dp).testTag("browse-closed")) {
                GroupHead("Closed")
                ConnectedList {
                    closed.forEachIndexed { index, entry ->
                        ShareListRow(
                            index = index,
                            count = closed.size,
                            headline = entry.name,
                            supporting = AnnotatedString("Closed · ask an admin of ${organizationName ?: "the organization"} to add you"),
                            leading = { PlaceAvatar(entry.name, size = 40.dp) },
                            enabled = false,
                            tall = true,
                            modifier = Modifier.testTag("browse-${entry.id}"),
                        )
                    }
                }
            }
            first = false
        }
        if (first) DialogLede("Nothing to join or show here right now.")
    }
}
