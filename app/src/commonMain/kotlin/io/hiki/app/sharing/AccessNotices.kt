package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.theme.appTitle
import io.hiki.app.theme.withThemeFontFamily
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch

/*
 * The access-change notices (hiki/docs/ui-share.md §5, A21): alternative A, in the pane where the editor was; the
 * view-only banner; Export my changes; Discard: confirm; the refused-after-reconnect snackbar's text; the lost workspace;
 * and "This link no longer works" for a revoked link (§4). The words live here so the shell and the scoped view agree.
 */

/** "3 of your changes on this page weren't saved." (1: "1 of your changes …" reads "Your change …"). */
fun unsavedOnPageText(count: Int): String = if (count == 1) "1 of your changes on this page wasn't saved." else "$count of your changes on this page weren't saved."

/** The pane notice's title (§5): one page, or merged ("You no longer have access to 3 pages"). */
fun lostAccessTitle(pageTitles: List<String>): String = when (pageTitles.size) {
    0, 1 -> "You no longer have access to ${pageTitles.firstOrNull() ?: "this page"}"
    else -> "You no longer have access to ${pageTitles.size} pages"
}

/** The refused-after-reconnect snackbar (§5). */
fun refusedAfterReconnectText(count: Int): String =
    if (count == 1) "1 change couldn't be saved because you no longer have access" else "$count changes couldn't be saved because you no longer have access"

/** The export file name: "Budget (not saved).md". */
fun exportFileName(pageTitle: String): String = "$pageTitle (not saved).md"

/** The 56 dp tile, the app title (headlineLarge) and the lede of a pane notice (the generic 404's layout, ui-login.md). */
@Composable
internal fun PaneNotice(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    lede: String,
    modifier: Modifier = Modifier,
    banner: (@Composable () -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 40.dp, vertical = 48.dp).widthIn(max = 640.dp)) {
        LeadTile(icon, size = 56.dp, corner = 16.dp, modifier = Modifier.padding(start = 16.dp))
        Text(
            title,
            style = MaterialTheme.typography.appTitle,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(start = 16.dp, top = 24.dp).testTag("notice-title"),
        )
        Text(lede, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 16.dp, top = 8.dp))
        if (banner != null) Box(Modifier.padding(top = 24.dp)) { banner() }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 24.dp, start = 4.dp)) { actions() }
    }
}

/**
 * You lost access to a page (§5, alternative A): the open editor closes and the pane shows the `lock` tile, the title,
 * the lede and **Go to <parent>**; with [unsaved] changes the warning banner adds Export my changes and Discard.
 */
@Composable
fun LostAccessPane(pageTitles: List<String>, parentTitle: String?, unsaved: Int, onGoTo: (() -> Unit)?, onExport: () -> Unit, onDiscard: () -> Unit) {
    PaneNotice(
        icon = ShareSymbols.Lock,
        title = lostAccessTitle(pageTitles),
        lede = "Someone changed who can see it. Ask whoever shared it with you if you need it again.",
        modifier = Modifier.testTag("lost-access-pane"),
        banner = if (unsaved > 0) ({ UnsavedChangesBanner(unsavedOnPageText(unsaved), onExport, onDiscard) }) else null,
    ) {
        if (onGoTo != null && parentTitle != null) ConfirmButton("Go to $parentTitle", onGoTo, modifier = Modifier.testTag("lost-access-go"))
    }
}

/** The workspace a moved page went to, as the notices name it: its name, or "another workspace" while it isn't known. */
fun movedTargetName(workspaceName: String?): String = workspaceName?.takeIf { it.isNotBlank() } ?: "another workspace"

/** The moved-page pane's title (move-across-workspaces.md §2.6): "This page was moved to Ontic Labs". */
fun movedPageTitle(workspaceName: String?): String = "This page was moved to ${movedTargetName(workspaceName)}"

/**
 * The snackbar for moved pages that aren't the open one: "“Reading list” was moved to Ontic Labs", or
 * "3 pages were moved to Ontic Labs" (the moved roots only; their subpages went along).
 */
fun movedPagesSnackbarText(rootTitles: List<String>, workspaceName: String?): String = when (rootTitles.size) {
    1 -> "“${rootTitles.single()}” was moved to ${movedTargetName(workspaceName)}"
    else -> "${rootTitles.size} pages were moved to ${movedTargetName(workspaceName)}"
}

/**
 * The open page moved to another workspace where the user can view it (move-across-workspaces.md §2.6, §2.8): like
 * [LostAccessPane], the editor closes and the pane shows the `drive_file_move` tile, "This page was moved to Ontic Labs",
 * a lede, and **Open** (tonal) which switches to that workspace and opens the page there ([onOpen] null: no Open, e.g.
 * no move backend yet). With [unsaved] changes the warning banner adds Export my changes and Discard, as on a lost page
 * (forwarding them into the target is not built yet).
 */
@Composable
fun MovedPagePane(
    pageTitle: String?,
    workspaceName: String?,
    onOpen: (() -> Unit)?,
    unsaved: Int = 0,
    onExport: () -> Unit = {},
    onDiscard: () -> Unit = {},
) {
    val lede = "${pageTitle?.let { "“$it”" } ?: "It"} now lives in ${movedTargetName(workspaceName)}. Links to it keep working."
    PaneNotice(
        icon = io.hiki.app.icons.MaterialSymbols.DriveFileMove,
        title = movedPageTitle(workspaceName),
        lede = lede,
        modifier = Modifier.testTag("moved-page-pane"),
        banner = if (unsaved > 0) ({ UnsavedChangesBanner(unsavedOnPageText(unsaved), onExport, onDiscard) }) else null,
    ) {
        if (onOpen != null) ConfirmButton("Open", onOpen, modifier = Modifier.testTag("moved-page-open"))
    }
}

/** The lost workspace (§5): `domain_disabled`, "You no longer have access to Ontic Labs", the banner, Open <next>. */
@Composable
fun LostWorkspacePane(workspaceName: String, unsaved: Int, nextWorkspace: String?, onOpenNext: (() -> Unit)?, onExport: () -> Unit, onDiscard: () -> Unit) {
    PaneNotice(
        icon = ShareSymbols.DomainDisabled,
        title = "You no longer have access to $workspaceName",
        lede = "You were removed from the workspace. This device deleted its copy.",
        modifier = Modifier.testTag("lost-workspace-pane"),
        banner = if (unsaved > 0) ({ UnsavedChangesBanner(unsavedOnPageText(unsaved).replace("on this page ", ""), onExport, onDiscard) }) else null,
    ) {
        if (nextWorkspace != null && onOpenNext != null) ConfirmButton("Open $nextWorkspace", onOpenNext)
    }
}

/** "This link no longer works" (§5, §4): the link was revoked; Export my changes while the in-memory outbox has some. */
@Composable
fun LinkRevokedPane(unsaved: Int, onExport: () -> Unit) {
    PaneNotice(
        icon = ShareSymbols.LinkOff,
        title = "This link no longer works",
        lede = "Whoever shared it stopped sharing it, or it expired.",
        modifier = Modifier.testTag("link-revoked-pane"),
        banner = if (unsaved > 0) ({
            ShareBanner(unsavedOnPageText(unsaved), ShareSymbols.Warning, ShareBannerTone.Warning) { InlineTextButton("Export my changes", onExport) }
        }) else null,
    )
}

/** The warning banner with **Export my changes** and **Discard** (§5). */
@Composable
fun UnsavedChangesBanner(text: String, onExport: () -> Unit, onDiscard: () -> Unit, modifier: Modifier = Modifier) {
    ShareBanner(text, ShareSymbols.Warning, ShareBannerTone.Warning, modifier = modifier.testTag("unsaved-banner")) {
        InlineTextButton("Export my changes", onExport, modifier = Modifier.testTag("unsaved-export"))
        InlineTextButton("Discard", onDiscard, modifier = Modifier.testTag("unsaved-discard"))
    }
}

/**
 * This page is now view-only (§5): the banner under the top bar ("This page is now view-only. 3 of your changes
 * couldn't be saved.") with Export my changes and Discard; the shell shows the **View only** tag and guards the editor.
 */
@Composable
fun ViewOnlyBanner(unsaved: Int, onExport: () -> Unit, onDiscard: () -> Unit, horizontalPadding: androidx.compose.ui.unit.Dp) {
    val text = "This page is now view-only." + if (unsaved > 0) " ${if (unsaved == 1) "1 of your changes" else "$unsaved of your changes"} couldn't be saved." else ""
    Box(Modifier.fillMaxWidth().padding(start = horizontalPadding, end = horizontalPadding, bottom = 8.dp).testTag("view-only-banner")) {
        if (unsaved > 0) {
            ShareBanner(text, ShareSymbols.Warning, ShareBannerTone.Warning) {
                InlineTextButton("Export my changes", onExport)
                InlineTextButton("Discard", onDiscard)
            }
        } else {
            ShareBanner(text, ShareSymbols.Visibility, ShareBannerTone.Warning)
        }
    }
}

/**
 * Export my changes (§5, a wide dialog): the lede, a mono 13 sp preview (16 dp corners, `surfaceContainerLowest` /
 * `Highest`, at most 180 dp, scrolling) of `recoverableChangesMarkdown`; **Discard** (error, start), **Copy**, **Save as
 * file** (FilledTonal, `download`).
 */
@Composable
fun ExportChangesDialog(pageTitle: String, count: Int, markdown: String, reason: String, onDiscard: () -> Unit, onCopy: () -> Unit, onSave: () -> Unit, onDismiss: () -> Unit) {
    ShareSmallDialogFrame(
        title = "Export my changes",
        onDismiss = onDismiss,
        wide = true,
        testTag = "export-changes",
        actions = {
            DialogTextButton("Discard", onDiscard, error = true)
            Spacer(Modifier.weight(1f))
            if (LocalTextFileSaver.current != null) {
                DialogTextButton("Copy", onCopy)
                ConfirmButton("Save as file", onSave, icon = ShareSymbols.Download, modifier = Modifier.testTag("export-save"))
            } else {
                // No file saver on this platform yet: Copy is the confirming action.
                ConfirmButton("Copy", onCopy, modifier = Modifier.testTag("export-copy"))
            }
        },
    ) {
        DialogLede("${if (count == 1) "1 change" else "$count changes"} to **$pageTitle** couldn't be saved because $reason. They're only on this device.")
        Box(
            Modifier
                .padding(top = 16.dp)
                .fillMaxWidth()
                .heightIn(max = 180.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(ShareTones.smallDialogRow())
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
                .testTag("export-preview"),
        ) {
            Text(markdown, style = TextStyle(fontSize = 13.sp, lineHeight = 20.sp, fontFamily = io.hiki.app.HikiFonts.monospace), color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** Discard: confirm (§5): "Discard 3 changes?" / "They were never saved and can't be recovered." Cancel · **Discard**. */
@Composable
fun DiscardChangesDialog(count: Int, onDiscard: () -> Unit, onDismiss: () -> Unit) {
    ShareSmallDialogFrame(
        title = if (count == 1) "Discard 1 change?" else "Discard $count changes?",
        onDismiss = onDismiss,
        testTag = "discard-changes",
        actions = {
            DialogTextButton("Cancel", onDismiss)
            ConfirmButton("Discard", onDiscard, destructive = true, modifier = Modifier.testTag("discard-confirm"))
        },
    ) {
        DialogLede("They were never saved and can't be recovered.")
    }
}

/** Saves a text file (name, text), e.g. "Budget (not saved).md"; null where the platform has no saver yet. */
val LocalTextFileSaver = androidx.compose.runtime.staticCompositionLocalOf<((String, String) -> Unit)?> { null }

/** The notice dialogs the shell shows over the app (§5). */
sealed interface NoticeDialog {
    data class Export(val pageTitle: String, val count: Int, val markdown: String, val reason: String) : NoticeDialog
    data class Discard(val count: Int) : NoticeDialog
}

/**
 * The lost workspace in the pane (§5 "Lost the whole workspace"), with its own Export my changes and Discard dialogs:
 * the changes were copied into [notice] before the workspace's database was deleted, so nothing else is read here.
 * **Open <next>** and Discard close the notice ([onDismiss]); the app already opened the next workspace.
 */
@Composable
fun LostWorkspaceNoticePane(notice: io.hiki.app.accounts.LostWorkspaceNotice, onDismiss: () -> Unit) {
    var dialog by androidx.compose.runtime.remember(notice) { androidx.compose.runtime.mutableStateOf<NoticeDialog?>(null) }
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val fileSaver = LocalTextFileSaver.current
    LostWorkspacePane(
        workspaceName = notice.workspaceName,
        unsaved = notice.unsavedChanges,
        nextWorkspace = notice.nextWorkspaceName,
        onOpenNext = onDismiss,
        onExport = { dialog = NoticeDialog.Export(notice.workspaceName, notice.unsavedChanges, notice.changesMarkdown, "you no longer have access to the workspace") },
        onDiscard = { dialog = NoticeDialog.Discard(notice.unsavedChanges) },
    )
    when (val shown = dialog) {
        is NoticeDialog.Export -> ExportChangesDialog(
            pageTitle = shown.pageTitle,
            count = shown.count,
            markdown = shown.markdown,
            reason = shown.reason,
            onDiscard = { dialog = NoticeDialog.Discard(shown.count) },
            onCopy = { scope.launch { io.hiki.app.platform.writeClipboardText(clipboard, shown.markdown) } },
            onSave = { fileSaver?.invoke("${notice.workspaceName} (not saved).md", shown.markdown) },
            onDismiss = { dialog = null },
        )
        is NoticeDialog.Discard -> DiscardChangesDialog(
            count = shown.count,
            onDiscard = {
                dialog = null
                onDismiss()
            },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }
}
