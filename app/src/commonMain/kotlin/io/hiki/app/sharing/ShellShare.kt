package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.sidebar.SidebarNode
import io.hiki.core.access.PageCapabilities

/*
 * How the app shell hosts sharing (hiki/docs/ui-share.md §1 "Opens from", §1.8 View as): the Share button in the
 * content top bar (a 40 dp tonal button; the `person_add` icon button on phones), Ctrl+Shift+S, the dialog over the
 * window, and View as's banner, rail filter and read-only content.
 */

/**
 * What the shell needs to share in the open workspace; null for local-only and embedded workspaces (no Share button).
 * [capabilities] answers `AccessPolicy.capabilitiesOn(page)` from the session's replica (null: unknown, hidden).
 */
interface ShellSharing {
    val backend: ShareBackend
    val serverName: String
    val workspaceName: String

    /** `capabilitiesOn(page)`: the Share button shows only when `view` is true. */
    suspend fun capabilities(pageId: String): PageCapabilities?

    /** Copies a link's address. */
    fun copyText(text: String)

    /** The workspace's publish API (docs/publish.md §1): the share dialog's Publish tab; null hides the tab. */
    val publishBackend: io.hiki.app.publish.PublishBackend? get() = null

    /** The palette's invite commands for the signed-in account (guest-accounts.md §13 item 4); null lists none. */
    fun inviteCommands(): InviteCommands? = null
}

/**
 * The command palette's invite entries (guest-accounts.md §13 item 4, ★D3/★D4): "Share: Invite a guest" (listed with a
 * page open that the caller may share; [guestInviteDisabledReason] non-null lists it disabled) and "People: Invite
 * someone" (Owners and Admins: [peopleInviteUrl], the People page with Invite someone, in the browser).
 */
data class InviteCommands(
    val guestInviteDisabledReason: String? = null,
    val peopleInviteUrl: String? = null,
    val peopleInviteDisabledReason: String? = null,
)

/** The Share button of the content top bar (§1): 40 dp tonal "Share" (wide) or the `person_add` icon button (phone). */
@Composable
fun ShareTopBarButton(compact: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    if (compact) {
        ShareIconButton(ShareSymbols.PersonAdd, "Share", onClick, size = 48.dp, modifier = modifier.testTag("share-button"))
    } else {
        FilledTonalButton(
            onClick = onClick,
            contentPadding = PaddingValues(horizontal = 16.dp),
            modifier = modifier.padding(end = 4.dp).height(40.dp).testTag("share-button"),
        ) { Text("Share", style = ShareText.label()) }
    }
}

/**
 * The share dialog for [page] over the window, with its own snackbars and the app's [sharing]. [onViewAs] leaves the
 * dialog for View as; [onClose] closes it. [titleOf] names the page ids of "via <page>".
 */
@Composable
fun ShellShareOverlay(
    sharing: ShellSharing,
    page: SharedPageInfo,
    titleOf: (String) -> String?,
    onViewAs: (ViewAsSession) -> Unit,
    onOpenSharingOf: (String) -> Unit,
    onClose: () -> Unit,
    /** "Open <group>" in a group's menu (ui-groups.md §1 "Opens from"): Settings at that group's page; null hides it. */
    onOpenGroup: ((String) -> Unit)? = null,
    /** The Publish diff's "Open page": closes the dialog and opens the page; null hides the button. */
    onOpenPage: ((String) -> Unit)? = null,
    /** The Publish tab's "Open settings" when the workspace's Allow publishing is off: Settings at that switch. */
    onOpenPublishingSetting: (() -> Unit)? = null,
    /** "Share: Invite a guest" (guest-accounts.md §13): open on the invite view once loaded. */
    startOnGuestInvite: Boolean = false,
    /** Opened from Workspace settings → Public site (publish.md §11.4): start on the Publish tab. */
    startOnPublish: Boolean = false,
    /** With [startOnPublish]: the form starts on "The whole workspace". */
    publishWholeWorkspace: Boolean = false,
    /** "n more published pages" (publish.md §11.5): Workspace settings → Public site at that site; null hides the way. */
    onOpenPublicSite: ((String) -> Unit)? = null,
    /** "Open <site root>" on a covered page: the app goes to that page and shows its Publish tab; null: its sharing. */
    onOpenPublishing: ((String) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val state = remember(page.pageId, sharing) {
        ShareDialogState(
            backend = sharing.backend,
            page = page,
            host = object : ShareDialogHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
                    snackbars.currentSnackbarData?.dismiss()
                    return snackbars.showSnackbar(message, actionLabel) == SnackbarResult.ActionPerformed
                }

                override fun copyText(text: String) = sharing.copyText(text)

                override fun viewAs(view: ViewAsSession) = onViewAs(view)

                override fun openSharingOf(pageId: String) = onOpenSharingOf(pageId)

                override fun openPublishingOf(pageId: String) = onOpenPublishing?.invoke(pageId) ?: onOpenSharingOf(pageId)

                override fun openAddress(address: String) {
                    runCatching { uriHandler.openUri(address) }
                }

                override val opensPages: Boolean get() = onOpenPage != null

                override fun openPage(pageId: String) {
                    onOpenPage?.invoke(pageId)
                }

                override val opensPublicSite: Boolean get() = onOpenPublicSite != null

                override fun openPublicSite(publicationId: String) {
                    onOpenPublicSite?.invoke(publicationId)
                }
            },
            scope = scope,
            titleOf = titleOf,
            serverName = sharing.serverName,
            publishBackend = sharing.publishBackend,
        ).also {
            it.opensOnGuestInvite = startOnGuestInvite
            it.load()
            val publishTab = it.publish
            if (startOnPublish && publishTab != null) {
                if (publishWholeWorkspace) publishTab.startScope = io.hiki.app.publish.PublishScope.Workspace
                it.selectTab(ShareTab.Publish)
            }
        }
    }
    state.onOpenGroup = onOpenGroup
    state.onOpenPublishingSetting = onOpenPublishingSetting
    ShareDialog(state, onClose, snackbars)
}

/**
 * View as's banner (§1.8) under the top bar: `tertiaryContainer`, 16 dp corners (as the sync banner), "Viewing as
 * **Anna Novak** · can view · 3 pages", and **Exit**.
 */
@Composable
fun ViewAsBanner(view: ViewAsSession, onExit: () -> Unit, horizontalPadding: Dp, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(start = horizontalPadding, end = horizontalPadding, bottom = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.tertiaryContainer)
            .heightIn(min = 48.dp)
            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)
            .testTag("view-as-banner"),
    ) {
        Icon(ShareSymbols.Visibility, contentDescription = null, tint = colors.onTertiaryContainer, modifier = Modifier.size(20.dp))
        Text(boldMarked(view.bannerText), style = IdentityText.supporting(), color = colors.onTertiaryContainer, modifier = Modifier.weight(1f))
        InlineTextButton("Exit", onExit, color = colors.onTertiaryContainer, modifier = Modifier.testTag("view-as-exit"))
    }
}

/** The level tag of the top bar (§4, §1.8): 24 dp, `edit` and **Can edit** in `primaryContainer`, else `visibility` neutral. */
@Composable
fun LevelTag(level: String, modifier: Modifier = Modifier) {
    val edit = levelOfWire(level) >= io.hiki.core.access.AccessLevel.Edit
    ShareTag(
        text = levelTagText(level),
        tone = if (edit) TagTone.Primary else TagTone.Neutral,
        icon = if (edit) ShareSymbols.Edit else ShareSymbols.Visibility,
        modifier = modifier.testTag("level-tag"),
    )
}

/**
 * Content that can't be changed while viewing as someone with less than Edit (§1.8 "the editor is read-only at their
 * level"): pointer input and focus stop at this layer. The editor has no read-only mode yet (also wanted by §5's
 * view-only pages), so this guard stands in for it.
 */
@Composable
fun ReadOnlyGuard(active: Boolean, content: @Composable () -> Unit) {
    if (!active) {
        content()
        return
    }
    Box(
        Modifier
            .fillMaxSize()
            .focusProperties { onEnter = { cancelFocusChange() } }
            .focusGroup()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        // Scrolling still works; presses never reach the editor.
                        if (event.changes.any { it.pressed }) event.changes.forEach { it.consume() }
                    }
                }
            }
            .testTag("read-only-guard"),
    ) { content() }
}

/**
 * The page tree as [view]'s subject sees it (§1.8 "the rail shows only their tree"): pages they can't see are dropped;
 * a visible page under a hidden one moves up to the nearest visible ancestor (or the top).
 */
fun treeAsSeenBy(tree: List<SidebarNode>, visible: Set<String>): List<SidebarNode> = tree.flatMap { node ->
    val children = treeAsSeenBy(node.children, visible)
    if (node.id.value in visible) listOf(node.copy(children = children)) else children
}

/** The type's Share action (§2 "Opens from"): (type id, name, page count); null where the app doesn't share. */
val LocalShareType = androidx.compose.runtime.staticCompositionLocalOf<((String, String, Int) -> Unit)?> { null }

/** The type share dialog over the window (§2), with its own snackbars. */
@Composable
fun ShellTypeShareOverlay(sharing: ShellSharing, typeId: String, name: String, pageCount: Int, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    val state = remember(typeId, sharing) {
        ShareDialogState(
            backend = sharing.backend,
            page = SharedPageInfo(typeId, name, "Type · ${pagesCount(pageCount)}"),
            host = object : ShareDialogHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
                    snackbars.currentSnackbarData?.dismiss()
                    return snackbars.showSnackbar(message, actionLabel) == SnackbarResult.ActionPerformed
                }

                override fun copyText(text: String) = sharing.copyText(text)

                override fun viewAs(view: ViewAsSession) = Unit
            },
            scope = scope,
            titleOf = { null },
            serverName = sharing.serverName,
            typeId = typeId,
        ).also { it.load() }
    }
    TypeShareDialog(state, onClose, snackbars)
}

/**
 * The real [ShellSharing]: [backend] is `HikiAccountBackend.shareBackend(accountKey, workspaceId)` (null there: no
 * sharing, pass no ShellSharing at all), and the Share button follows the session replica's
 * `AccessPolicy.capabilitiesOn(page)` (§1). Example, in HikiApp's `sharingFor`:
 * `SessionShellSharing(backend, session.sync, workspaceName, serverName, copy = clipboardWriter)`.
 */
class SessionShellSharing(
    override val backend: ShareBackend,
    private val sync: io.hiki.app.sync.SessionSync?,
    override val workspaceName: String,
    override val serverName: String,
    private val copy: (String) -> Unit = {},
    /** `HikiAccountBackend.publishBackend(…)`: the Publish tab (docs/publish.md §1); null hides it. */
    override val publishBackend: io.hiki.app.publish.PublishBackend? = null,
) : ShellSharing {
    override suspend fun capabilities(pageId: String): PageCapabilities? = sync?.accessPolicy()?.capabilitiesOn(io.hiki.core.model.PageId(pageId))

    override fun copyText(text: String) = copy(text)
}

/** What a [LevelTag] says (the phone's top-bar menu shows it as text). */
internal fun levelTagText(level: String): String = if (level == "viewOnly") "View only" else levelLabel(level)
