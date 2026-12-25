package io.hiki.app.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import io.hiki.app.platform.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.ServerKind
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.identity.AboutPage
import io.hiki.app.identity.IdentityPlatform
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.LocalPageHeadEndInset
import io.hiki.app.identity.LocalPaneItemTone
import io.hiki.app.identity.ServersPage
import io.hiki.app.identity.SettingsActions
import io.hiki.app.identity.SquareAvatar
import io.hiki.app.identity.WorkspaceGeneralPage
import io.hiki.app.identity.rememberWorkspaceImage
import io.hiki.app.identity.paneTone
import io.hiki.app.platform.primaryInputKind
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.spelling.currentSpellChecking
import io.hiki.app.sidebar.InputKind
import io.hiki.app.theme.appTitle
import io.hiki.app.theme.appTitleSmall
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.ui.snackbar.HikiSnackbarHost
import io.hiki.app.ui.snackbar.HostStateSnackbars
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import kotlinx.coroutines.launch

// The Settings dialog (hiki/docs/ui-settings.md §1–§4; the frame from ui-admin.md, pane variant A): a modal M3 dialog on
// expanded windows, full screen below; two panes (sidebar with "Search settings" and the grouped areas, the raised
// content pane) while the dialog is at least 760 dp wide, else the list first and the page over it.

/** The dialog's measurements (ui-settings.md §1 "Sizes"). */
internal object SettingsDialogMetrics {
    /** From this window width (and [ModalMinHeight]) Settings is a modal dialog; below, a full-screen dialog. */
    val ExpandedFrom: Dp = 840.dp
    val ModalMinHeight: Dp = 480.dp

    /** The modal dialog's margin to the window, its largest size and its corners (M3 extra large). */
    val Margin: Dp = 40.dp
    val MaxWidth: Dp = 1120.dp
    val MaxHeight: Dp = 840.dp
    val Corner: Dp = 28.dp

    /** Below this dialog width: the list first, then the page (ui-admin.md "Narrow windows"). */
    val TwoPanesFrom: Dp = 760.dp

    /** Sidebar width: modal dialog, and full-screen medium windows. */
    val SidebarWidth: Dp = 304.dp
    val MediumSidebarWidth: Dp = 280.dp

    /** The pane: 8 dp margin; 20 dp corners in the modal dialog (concentric with its 28 dp), 28 dp full screen. */
    val PaneMargin: Dp = 8.dp
    val PaneCorner: Dp = 20.dp
    val FullScreenPaneCorner: Dp = 28.dp

    /** The page: centred column, at most 720 dp; 32 dp top, 40 dp sides, 64 dp bottom (16 dp sides on phones). */
    val ContentMaxWidth: Dp = 720.dp

    /** The close button: 40 dp, 12 dp from the pane's top and end. */
    val CloseInset: Dp = 12.dp
}

/**
 * The Settings dialog, shown while [SettingsHost.controller] is open. [backend] (null: no accounts, e.g. the web app
 * before it has an account backend) adds the workspace, server and account pages; [actions] are AccountsRoot's (Add
 * server, Sign in).
 */
@Composable
fun SettingsDialog(
    host: SettingsHost,
    backend: AccountBackend?,
    platform: IdentityPlatform?,
    actions: SettingsActions?,
    pendingChanges: () -> Int = { 0 },
) {
    val controller = host.controller
    val reducedMotion = LocalReducedMotion.current
    val motion = MaterialTheme.motionScheme
    // Whether Workspace settings exists now (ui-settings-split.md §2.3): a workspace is open and the user is in it, not
    // only a page guest. Ctrl+Shift+, and the palette read it from the controller.
    val workspaceIdentity = backend?.currentIdentity?.collectAsState()?.value
    val workspaceSwitcher = backend?.switcher?.collectAsState()?.value.orEmpty()
    val hasWorkspaceSettings = workspaceIdentity != null && !isPageGuest(workspaceIdentity, workspaceSwitcher)
    val workspaceServer = backend?.servers?.collectAsState()?.value.orEmpty().firstOrNull { it.accountKey == workspaceIdentity?.accountKey }
    val hostedAccount = workspaceServer?.account != null && (workspaceServer.kind == ServerKind.Hosted || workspaceServer.kind == ServerKind.Web)
    val hints = SettingsHints(
        hasAccount = hostedAccount,
        workspaceHasMembers = hostedAccount && workspaceServer.signedOut == null && workspaceIdentity?.workspace?.id != null,
        personalWorkspace = workspaceIdentity != null && workspaceIdentity.organizationName == null,
        hasSpelling = currentSpellChecking() != null,
    )
    androidx.compose.runtime.SideEffect {
        controller.workspaceSettingsAvailable = hasWorkspaceSettings
        controller.hints = hints
    }
    // Snackbars and Members & Groups live while Settings is open (the tab is remembered there); their dialogs are
    // drawn over the whole window.
    val snackbarHostState = remember { SnackbarHostState() }
    // "Create a shared workspace" of Who has access (ui-agents.md §2) opens New shared workspace over Settings.
    var newSharedWorkspace by remember { mutableStateOf(false) }
    // Account → Agents (ui-agents.md §4, M9.6) and the agents of Who has access come from the account's agents API.
    val openAccountKey = backend?.currentIdentity?.collectAsState()?.value?.accountKey
    val agentsBackend by produceState<io.hiki.app.agents.AgentsBackend?>(null, backend, openAccountKey, controller.isOpen) {
        value = if (controller.isOpen && backend != null && openAccountKey != null) backend.agentsBackend(openAccountKey) else null
    }
    val membersGroups = rememberMembersGroupsState(controller, backend, snackbarHostState, agentsBackend, onCreateSharedWorkspace = { newSharedWorkspace = true })
    val agentsSettings = rememberAgentsSettingsState(controller, backend, agentsBackend, snackbarHostState)
    val workspaceLinks = rememberWorkspaceLinksState(controller, backend, snackbarHostState)
    val publicSite = rememberPublicSiteState(controller, backend, snackbarHostState)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val modal = maxWidth >= SettingsDialogMetrics.ExpandedFrom && maxHeight >= SettingsDialogMetrics.ModalMinHeight
        AnimatedVisibility(visible = controller.isOpen && modal, enter = fadeIn(motion.fastEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = controller::close)
                    .testTag("settings-scrim"),
            )
        }
        AnimatedVisibility(
            visible = controller.isOpen,
            enter = when {
                reducedMotion -> fadeIn(motion.fastEffectsSpec())
                modal -> fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.defaultSpatialSpec(), initialScale = 0.95f)
                else -> fadeIn(motion.fastEffectsSpec()) + slideInVertically(motion.defaultSpatialSpec()) { it / 4 }
            },
            exit = when {
                reducedMotion -> fadeOut(motion.fastEffectsSpec())
                modal -> fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.defaultSpatialSpec(), targetScale = 0.95f)
                else -> fadeOut(motion.fastEffectsSpec()) + slideOutVertically(motion.defaultSpatialSpec()) { it / 4 }
            },
            modifier = Modifier.align(Alignment.Center),
        ) {
            val width = if (modal) min(maxWidth - SettingsDialogMetrics.Margin * 2, SettingsDialogMetrics.MaxWidth) else maxWidth
            val height = if (modal) min(maxHeight - SettingsDialogMetrics.Margin * 2, SettingsDialogMetrics.MaxHeight) else maxHeight
            CompositionLocalProvider(LocalWorkspaceLinks provides workspaceLinks, LocalPublicSite provides publicSite) {
                SettingsSurface(host, backend, platform, actions, pendingChanges, modal, width, height, snackbarHostState, membersGroups, agentsSettings, hasWorkspaceSettings)
            }
        }
        if (controller.isOpen && membersGroups != null) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                io.hiki.app.groups.GroupsDialogHost(membersGroups)
            }
        }
        if (controller.isOpen && agentsSettings != null) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                io.hiki.app.agents.AgentsDialogHost(agentsSettings)
            }
        }
        // Share links' Link settings (ui-share.md §7): the share dialog's link editor, over the whole window.
        if (controller.isOpen && workspaceLinks != null) {
            io.hiki.app.sharing.WorkspaceLinksDialogHost(workspaceLinks, compact = !(maxWidth >= SettingsDialogMetrics.ExpandedFrom && maxHeight >= SettingsDialogMetrics.ModalMinHeight))
        }
        val accountKey = backend?.currentIdentity?.collectAsState()?.value?.accountKey
        if (controller.isOpen && newSharedWorkspace && backend != null && accountKey != null) {
            val scope = rememberCoroutineScope()
            io.hiki.app.identity.NewWorkspaceDialog(
                onCreate = { name, access ->
                    newSharedWorkspace = false
                    scope.launch {
                        val failure = io.hiki.app.identity.createSharedWorkspace(backend, accountKey, name, access)
                        if (failure == null) controller.close() else snackbarHostState.showSnackbar(failure)
                    }
                },
                onDismiss = { newSharedWorkspace = false },
            )
        }
    }
}

/** The open workspace's switcher entry (any group, hidden ones too), or null. */
internal fun openWorkspaceEntry(identity: io.hiki.app.accounts.CurrentIdentity, switcher: List<io.hiki.app.accounts.SwitcherSection>): io.hiki.app.accounts.WorkspaceEntry? {
    val workspaceId = identity.workspace.id ?: return null
    val section = switcher.firstOrNull { it.server.accountKey == identity.accountKey } ?: return null
    return (section.listedWorkspaces + section.shared?.hidden.orEmpty() + section.hidden).firstOrNull { it.id == workspaceId }
}

/** A page guest of the open workspace (it is only in "Shared with me"): no Workspace settings (ui-settings-split.md §2.3). */
internal fun isPageGuest(identity: io.hiki.app.accounts.CurrentIdentity, switcher: List<io.hiki.app.accounts.SwitcherSection>): Boolean =
    openWorkspaceEntry(identity, switcher)?.isGuest == true

/**
 * The Members & Groups state of the open workspace while Settings is open (null without a groups backend: servers
 * without accounts, and account backends that have none, which keep the members-only page). Navigation goes through
 * [controller]; snackbars to [snackbars].
 */
@Composable
private fun rememberMembersGroupsState(
    controller: SettingsController,
    backend: AccountBackend?,
    snackbars: SnackbarHostState,
    agents: io.hiki.app.agents.AgentsBackend?,
    onCreateSharedWorkspace: () -> Unit,
): io.hiki.app.groups.MembersGroupsState? {
    val identity = backend?.currentIdentity?.collectAsState()?.value
    val switcher = backend?.switcher?.collectAsState()?.value.orEmpty()
    val accountKey = identity?.accountKey
    val workspaceId = identity?.workspace?.id
    val open = controller.isOpen
    val groupsBackend by produceState<io.hiki.app.groups.GroupsBackend?>(null, backend, accountKey, workspaceId, open) {
        value = if (open && backend != null && accountKey != null && workspaceId != null) backend.groupsBackend(accountKey, workspaceId) else null
    }
    val scope = rememberCoroutineScope()
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val groups = groupsBackend ?: return null
    val organization = remember(switcher, workspaceId, identity?.organizationName) {
        val found = switcher.asSequence().mapNotNull { it.shared }.firstOrNull { organization -> organization.workspaces.any { it.id == workspaceId } }
        val name = found?.organizationName ?: identity?.organizationName
        name?.let { io.hiki.app.groups.OrganizationContext(found?.organizationId ?: groups.organizationId, it, found?.administers == true) }
    }
    return remember(groups, controller.openCount, organization, agents) {
        io.hiki.app.groups.MembersGroupsState(
            backend = groups,
            workspaceName = identity?.workspace?.name ?: "Workspace",
            organization = organization,
            serverName = identity?.serverName ?: "the server",
            myUsername = identity?.user?.username,
            host = object : io.hiki.app.groups.MembersGroupsHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
                    snackbars.currentSnackbarData?.dismiss()
                    return snackbars.showSnackbar(message, actionLabel, duration = if (actionLabel != null) androidx.compose.material3.SnackbarDuration.Long else androidx.compose.material3.SnackbarDuration.Short) ==
                        androidx.compose.material3.SnackbarResult.ActionPerformed
                }

                override fun openGroup(groupId: String) = controller.navigate(SettingsDestination.WorkspaceGroup(groupId))

                override fun openMember(userId: String) = controller.navigate(SettingsDestination.WorkspaceMember(userId))

                override fun backToList() = controller.navigate(SettingsDestination.WorkspaceMembers)

                override fun openInviteLink(linkId: String) = controller.navigate(SettingsDestination.InviteLink(linkId))

                override fun openNewInviteLink() = controller.navigate(SettingsDestination.NewInviteLink)

                override fun createSharedWorkspace() = onCreateSharedWorkspace()

                override fun copyText(text: String) {
                    scope.launch { io.hiki.app.platform.writeClipboardText(clipboard, text) }
                }
            },
            scope = scope,
            agents = agents,
        )
    }
}

/** Public site's state ([rememberPublicSiteState]) for the pages under the surface (docs/publish.md §11.5). */
internal val LocalPublicSite = androidx.compose.runtime.staticCompositionLocalOf<io.hiki.app.sharing.PublicSiteState?> { null }

/**
 * Workspace settings → Sharing → Public site's state while Settings is open: null without publishing (servers without
 * accounts). It loads when its page (or the Sharing page's row) shows.
 */
@Composable
private fun rememberPublicSiteState(controller: SettingsController, backend: AccountBackend?, snackbars: SnackbarHostState): io.hiki.app.sharing.PublicSiteState? {
    val identity = backend?.currentIdentity?.collectAsState()?.value
    val switcher = backend?.switcher?.collectAsState()?.value.orEmpty()
    val accountKey = identity?.accountKey
    val workspaceId = identity?.workspace?.id
    val open = controller.isOpen
    val publishBackend by produceState<io.hiki.app.publish.PublishBackend?>(null, backend, accountKey, workspaceId, open) {
        value = if (open && backend != null && accountKey != null && workspaceId != null) backend.publishSitesBackend(accountKey, workspaceId) else null
    }
    val scope = rememberCoroutineScope()
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val publish = publishBackend ?: return null
    // Org Owners and Admins: "Manage addresses" opens the organization's Settings › Addresses in the browser.
    val organization = switcher.firstOrNull { it.server.accountKey == accountKey }?.shared?.takeIf { it.administers }
    val organizationUrl = organization?.organizationId?.let { id -> accountKey?.let { backend?.organizationAddressesUrl(it, id) } }
    return remember(publish, controller.openCount, organizationUrl) {
        io.hiki.app.sharing.PublicSiteState(
            backend = publish,
            scope = scope,
            workspaceName = identity?.workspace?.name ?: "Workspace",
            organizationName = identity?.organizationName,
            host = object : io.hiki.app.sharing.PublicSiteHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
                    snackbars.currentSnackbarData?.dismiss()
                    return snackbars.showSnackbar(message, actionLabel, duration = if (actionLabel != null) androidx.compose.material3.SnackbarDuration.Long else androidx.compose.material3.SnackbarDuration.Short) ==
                        androidx.compose.material3.SnackbarResult.ActionPerformed
                }

                override fun openSite(publicationId: String) = controller.navigate(SettingsDestination.WorkspacePublicSitePages(publicationId))

                override fun openAddress(address: String) {
                    runCatching { uriHandler.openUri(address) }
                }

                override fun openPublishing(pageId: String?, wholeWorkspace: Boolean) {
                    controller.shellRequest = SettingsShellRequest.OpenPublishing(pageId, wholeWorkspace)
                    controller.close()
                }

                override val organizationAddressesUrl: String? get() = organizationUrl

                override fun openOrganizationAddresses() {
                    organizationUrl?.let { url -> runCatching { uriHandler.openUri(url) } }
                }
            },
        )
    }
}

/** Share links' state ([rememberWorkspaceLinksState]) for the pages under the surface. */
internal val LocalWorkspaceLinks = androidx.compose.runtime.staticCompositionLocalOf<io.hiki.app.sharing.WorkspaceLinksState?> { null }

/**
 * Workspace settings → Sharing → Share links' state while Settings is open (ui-share.md §7): null without the share
 * API (servers without accounts). It loads when its page opens.
 */
@Composable
private fun rememberWorkspaceLinksState(controller: SettingsController, backend: AccountBackend?, snackbars: SnackbarHostState): io.hiki.app.sharing.WorkspaceLinksState? {
    val identity = backend?.currentIdentity?.collectAsState()?.value
    val accountKey = identity?.accountKey
    val workspaceId = identity?.workspace?.id
    val open = controller.isOpen
    val shareBackend by produceState<io.hiki.app.sharing.ShareBackend?>(null, backend, accountKey, workspaceId, open) {
        value = if (open && backend != null && accountKey != null && workspaceId != null) backend.shareBackend(accountKey, workspaceId) else null
    }
    val scope = rememberCoroutineScope()
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val share = shareBackend ?: return null
    return remember(share, controller.openCount) {
        io.hiki.app.sharing.WorkspaceLinksState(
            backend = share,
            scope = scope,
            workspaceName = identity?.workspace?.name ?: "Workspace",
            organizationName = identity?.organizationName,
            serverName = identity?.serverName ?: "the server",
            host = object : io.hiki.app.sharing.WorkspaceLinksHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
                    snackbars.currentSnackbarData?.dismiss()
                    return snackbars.showSnackbar(message, actionLabel, duration = if (actionLabel != null) androidx.compose.material3.SnackbarDuration.Long else androidx.compose.material3.SnackbarDuration.Short) ==
                        androidx.compose.material3.SnackbarResult.ActionPerformed
                }

                override fun copyText(text: String) {
                    scope.launch { io.hiki.app.platform.writeClipboardText(clipboard, text) }
                }

                override fun request(request: SettingsShellRequest) {
                    controller.shellRequest = request
                    controller.close()
                }
            },
        )
    }
}

/**
 * Account → Agents' state while Settings is open (null without an agents API: servers without accounts). It loads at
 * once, so the sidebar shows Agents only when the server answers it (M9.4; an older server answers "not yet").
 */
@Composable
private fun rememberAgentsSettingsState(
    controller: SettingsController,
    backend: AccountBackend?,
    agents: io.hiki.app.agents.AgentsBackend?,
    snackbars: SnackbarHostState,
): io.hiki.app.agents.AgentsSettingsState? {
    val identity = backend?.currentIdentity?.collectAsState()?.value
    val scope = rememberCoroutineScope()
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    if (agents == null || identity?.user == null) return null
    val state = remember(agents, controller.openCount) {
        io.hiki.app.agents.AgentsSettingsState(
            backend = agents,
            myName = identity.user.displayName,
            serverName = identity.serverName,
            host = object : io.hiki.app.agents.AgentsSettingsHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
                    snackbars.currentSnackbarData?.dismiss()
                    return snackbars.showSnackbar(message, actionLabel, duration = if (actionLabel != null) androidx.compose.material3.SnackbarDuration.Long else androidx.compose.material3.SnackbarDuration.Short) ==
                        androidx.compose.material3.SnackbarResult.ActionPerformed
                }

                override fun openAgent(agentId: String) = controller.navigate(SettingsDestination.AccountAgent(agentId))

                override fun backToList() = controller.navigate(SettingsDestination.AccountAgents)

                override fun copyText(text: String) {
                    scope.launch { io.hiki.app.platform.writeClipboardText(clipboard, text) }
                }
            },
            scope = scope,
        )
    }
    LaunchedEffect(state) { state.ensureLoaded() }
    return state
}

/** The dialog's surface and its layout ([modal]: corners and shadow; else full screen). */
@Composable
private fun SettingsSurface(
    host: SettingsHost,
    backend: AccountBackend?,
    platform: IdentityPlatform?,
    actions: SettingsActions?,
    pendingChanges: () -> Int,
    modal: Boolean,
    width: Dp,
    height: Dp,
    snackbarHostState: SnackbarHostState,
    membersGroups: io.hiki.app.groups.MembersGroupsState?,
    agentsSettings: io.hiki.app.agents.AgentsSettingsState?,
    hasWorkspaceSettings: Boolean,
) {
    val controller = host.controller
    val workspaceLinks = LocalWorkspaceLinks.current
    val publicSite = LocalPublicSite.current
    val reducedMotion = LocalReducedMotion.current
    val motion = MaterialTheme.motionScheme
    val identity = backend?.currentIdentity?.collectAsState()?.value
    val servers = backend?.servers?.collectAsState()?.value.orEmpty()
    val switcher = backend?.switcher?.collectAsState()?.value.orEmpty()
    // The open workspace's account: with several accounts on one server, each is its own row (accountKey).
    val currentServer = servers.firstOrNull { it.accountKey == identity?.accountKey }
    val isWeb = servers.any { it.kind == ServerKind.Web }
    val twoPanes = width >= SettingsDialogMetrics.TwoPanesFrom
    val localWorkspace = currentServer?.kind == ServerKind.Embedded || currentServer?.kind == ServerKind.Local
    val workspaceEntry = identity?.let { openWorkspaceEntry(it, switcher) }
    val account = currentServer?.account
    val availability = SettingsAvailability(
        workspaceName = identity?.workspace?.name,
        hasMembers = currentServer != null && (currentServer.kind == ServerKind.Hosted || currentServer.kind == ServerKind.Web) &&
            currentServer.signedOut == null && identity?.workspace?.id != null,
        personalWorkspace = identity != null && identity.organizationName == null,
        serverName = currentServer?.let { if (it.kind == ServerKind.Embedded) io.hiki.app.accounts.embeddedServerLabel(servers) else it.displayName },
        hasServerList = backend != null && !isWeb,
        isServerAdmin = account?.isServerAdmin == true,
        hasAccount = account != null,
        // The Agents item shows once the server answered the agents API (an older server: "not yet", so no item).
        // guest-accounts.md Q7: a guest account sees Agents only while a page share allows its agents (`mayHaveAgents`).
        hasAgents = !localWorkspace && agentsSettings != null && (agentsSettings.list != null || agentsSettings.loadError != null) &&
            account?.mayHaveAgents != false,
        dynamicColor = supportsDynamicColor(),
        // Menu colours colours the formatting bar and the menus of a two-pane window; once per device (#3).
        hasSidebar = twoPanes,
        accountName = account?.let { it.displayName.ifBlank { it.username } },
        localWorkspace = localWorkspace,
        hasWorkspaceSettings = backend != null && identity != null && hasWorkspaceSettings,
        isWeb = isWeb,
        seesStorage = account?.isServerAdmin == true || workspaceEntry?.role == "admin",
        hasSpelling = currentSpellChecking() != null,
        hasKeyboardAutocorrect = supportsAutocorrect(),
    )
    // A Workspace settings that no longer exists here (a page guest's workspace, none open) shows your Settings.
    val scope = if (controller.scope == SettingsScope.Workspace && !availability.hasWorkspaceSettings) SettingsScope.Personal else controller.scope
    val areas = remember(availability, scope) { settingsAreas(availability, scope) }
    val allAreas = remember(availability) { settingsAreas(availability) }
    val entries = remember(availability) { settingEntries(availability) }
    // Search finds both dialogs (§2.1, decided ★): this dialog's matches, then the other's under their own label.
    val allResults = remember(controller.query, allAreas, entries) { searchSettings(controller.query, allAreas, entries) }
    val results = remember(allResults, scope) { allResults.inScope(scope) }
    val otherResults = remember(allResults, scope) { allResults.inScope(scope.other) }
    val searching = controller.query.isNotBlank()
    // A page that no longer exists here (the workspace closed, a server removed) falls back to the dialog's first page.
    val destination = controller.destination.let { wanted ->
        when {
            wanted.scope != scope -> null
            wanted is SettingsDestination.ServerDetail && availability.hasServerList -> wanted
            wanted.isMembersSubpage && availability.hasMembers && membersGroups != null -> wanted
            wanted == SettingsDestination.WorkspaceLinks && availability.hasMembers && workspaceLinks != null -> wanted
            (wanted == SettingsDestination.WorkspacePublicSite || wanted is SettingsDestination.WorkspacePublicSitePages) && availability.hasMembers && publicSite != null -> wanted
            wanted is SettingsDestination.AccountAgent && availability.hasAgents -> wanted
            areas.any { it.destination == wanted } -> wanted
            else -> null
        }
    } ?: if (scope == SettingsScope.Workspace) SettingsDestination.WorkspaceGeneral else SettingsDestination.Appearance
    // While searching, the pane keeps its page if it has matches, else shows the first matching page (§3).
    LaunchedEffect(controller.query) {
        if (searching && !results.isEmpty && !results.hasMatchesOn(destination)) controller.preview(results.groups.first().area.destination)
    }
    val workspaceImage = rememberWorkspaceImage(backend, identity?.accountKey, identity?.workspace?.id, identity?.workspace?.iconHash)
    val dialogTitle = if (scope == SettingsScope.Workspace) "Workspace settings" else "Settings"

    val searchFocus = remember { FocusRequester() }
    val rootFocus = remember { FocusRequester() }
    val snackbars = remember(snackbarHostState) { HostStateSnackbars(snackbarHostState) { } }
    var backProgress by remember { mutableStateOf<Float?>(null) }
    val narrow = !twoPanes
    val showsPage = twoPanes || controller.showsPage

    fun goBack() {
        when {
            membersGroups?.dialog != null -> membersGroups.dialog = null
            agentsSettings?.dialog != null -> agentsSettings.closeDialog()
            workspaceLinks?.settings != null -> workspaceLinks.closeSettings()
            destination is SettingsDestination.AccountAgent -> controller.back()
            destination.isSharingSubpage -> controller.back()
            // A group's, member's or link's page goes back to Members & Groups, on every layout.
            destination.isMembersSubpage -> controller.back()
            narrow && controller.showsPage -> controller.back()
            else -> controller.close()
        }
    }

    fun focusSearch() {
        if (narrow && controller.showsPage) controller.back()
        runCatching { searchFocus.requestFocus() }
    }

    // Ctrl+, in Workspace settings swaps to yours; Ctrl+Shift+, in Settings swaps to the workspace's (§2.5).
    val workspaceAvailable by rememberUpdatedState(availability.hasWorkspaceSettings)
    fun swapTo(target: SettingsScope) {
        if (target == SettingsScope.Workspace && !workspaceAvailable) return
        controller.swap(target)
    }

    // Desktop and web: the window-level shortcuts come here first while Settings is open (nothing reaches the shell).
    val currentFocusSearch by rememberUpdatedState(::focusSearch)
    DisposableEffect(host.shortcuts) {
        val overlay: (ShellShortcut) -> Boolean = { shortcut ->
            when (shortcut) {
                ShellShortcut.Find -> {
                    currentFocusSearch()
                    true
                }
                ShellShortcut.Settings -> {
                    swapTo(SettingsScope.Personal)
                    true
                }
                ShellShortcut.WorkspaceSettings -> {
                    swapTo(SettingsScope.Workspace)
                    true
                }
                ShellShortcut.Undo, ShellShortcut.Redo, ShellShortcut.Replace, ShellShortcut.FindNext, ShellShortcut.FindPrevious,
                ShellShortcut.FindMatchCase, ShellShortcut.FindWholeWord, ShellShortcut.FindRegex,
                -> false
                ShellShortcut.Spelling, ShellShortcut.SpellingCorrections -> true
                ShellShortcut.Search, ShellShortcut.SimulateRemoteEdit, ShellShortcut.Share, ShellShortcut.CommandPalette, ShellShortcut.Export,
                ShellShortcut.NavigateBack, ShellShortcut.NavigateForward, ShellShortcut.Outline, ShellShortcut.SaveIteration, ShellShortcut.Iterations -> true
                // Never reach the overlay: ShellShortcuts sends them to the app root first.
                ShellShortcut.InterfaceScaleUp, ShellShortcut.InterfaceScaleDown, ShellShortcut.InterfaceScaleReset -> false
            }
        }
        host.shortcuts?.registerOverlay(overlay)
        onDispose { host.shortcuts?.unregisterOverlay(overlay) }
    }
    SystemBackHandler(
        enabled = true,
        onProgress = { progress -> if (narrow && controller.showsPage) backProgress = progress },
        onCancel = { backProgress = null },
        onBack = {
            backProgress = null
            goBack()
        },
    )
    // Focus starts in the search field with a pointer and keyboard (desktop), on the dialog itself on touch (§9).
    // A swap to the other dialog removes the focused item (the cross-link): focus goes where an open puts it.
    LaunchedEffect(controller.openCount, scope) {
        runCatching { if (primaryInputKind() != InputKind.Touch && twoPanes) searchFocus.requestFocus() else rootFocus.requestFocus() }
    }

    val shape = if (modal) RoundedCornerShape(SettingsDialogMetrics.Corner) else RoundedCornerShape(0.dp)
    Box(
        Modifier
            .size(width, height)
            .then(if (modal) Modifier.shadow(6.dp, shape) else Modifier)
            .clip(shape)
            .background(if (twoPanes) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surface)
            // Clicks inside never reach the scrim (a gesture, not a clickable: no semantics merged into the dialog).
            .pointerInput(Unit) { detectTapGestures { } }
            .then(if (modal) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing))
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val primary = event.isCtrlPressed || event.isMetaPressed
                when {
                    // Esc closes in one press from anywhere in the dialog, the search field included (a menu or a
                    // nested dialog is its own window and closes first).
                    event.key == Key.Escape -> {
                        controller.close()
                        true
                    }
                    // Android before 13 delivers Back as a key.
                    event.key == Key.Back -> {
                        goBack()
                        true
                    }
                    primary && event.key == Key.F -> {
                        focusSearch()
                        true
                    }
                    primary && event.key == Key.Comma -> {
                        swapTo(if (event.isShiftPressed) SettingsScope.Workspace else SettingsScope.Personal)
                        true
                    }
                    else -> false
                }
            }
            .semantics { paneTitle = dialogTitle }
            .testTag("settings-dialog"),
    ) {
        CompositionLocalProvider(
            LocalHikiSnackbars provides snackbars,
            LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
            LocalSettingHighlight provides controller.highlight,
            LocalSettingMatches provides if (searching) results.matchingIds else emptySet(),
            LocalAccountPreferencesAreLocal provides availability.localWorkspace,
        ) {
            val workspaceName = identity?.workspace?.name.orEmpty()
            val workspaceInitials = identity?.workspace?.initials ?: io.hiki.app.accounts.initialsOf(workspaceName)
            val userInitials = io.hiki.app.accounts.initialsOf(availability.accountName ?: "You")
            val header = SettingsListHeader(
                scope = scope,
                title = dialogTitle,
                workspaceName = workspaceName,
                workspaceInitials = workspaceInitials,
                workspaceImage = workspaceImage,
                userInitials = userInitials,
                // The cross-link to the other dialog (§2.1, decided ★ "Shown"): only when it exists.
                crossLink = scope == SettingsScope.Workspace || availability.hasWorkspaceSettings,
            )
            val list: @Composable (Modifier) -> Unit = { modifier ->
                SettingsList(
                    controller = controller,
                    header = header,
                    // Both dialogs' items: the list cross-fades from one dialog's to the other's.
                    areas = allAreas,
                    results = results,
                    otherResults = otherResults,
                    selected = if (narrow) null else destination,
                    searchFocus = searchFocus,
                    phone = narrow,
                    onSwap = ::swapTo,
                    modifier = modifier,
                )
            }
            val page: @Composable (SettingsDestination, Boolean) -> Unit = { shown, compact ->
                SettingsPageContent(shown, host, backend, platform, actions, pendingChanges, compact, identity?.user?.username, membersGroups, agentsSettings, menuColors = availability.hasSidebar)
            }
            val phoneShiftPx = with(androidx.compose.ui.platform.LocalDensity.current) { 30.dp.roundToPx() }
            if (twoPanes) {
                Row(Modifier.fillMaxSize()) {
                    list(Modifier.width(if (modal) SettingsDialogMetrics.SidebarWidth else SettingsDialogMetrics.MediumSidebarWidth).fillMaxHeight())
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(top = SettingsDialogMetrics.PaneMargin, end = SettingsDialogMetrics.PaneMargin, bottom = SettingsDialogMetrics.PaneMargin)
                            .clip(RoundedCornerShape(if (modal) SettingsDialogMetrics.PaneCorner else SettingsDialogMetrics.FullScreenPaneCorner))
                            .background(paneTone())
                            .testTag("settings-pane"),
                    ) {
                        AnimatedContent(
                            targetState = destination,
                            transitionSpec = {
                                // Into and out of a group's, member's or link's page: the shared axis X of the page
                                // content (ui-groups.md "Motion"); between areas the approved fade.
                                val deeper = targetState.depth > initialState.depth
                                val shallower = targetState.depth < initialState.depth
                                if (!reducedMotion && (deeper || shallower) && (targetState.isMembersSubpage || initialState.isMembersSubpage || targetState is SettingsDestination.AccountAgent || initialState is SettingsDestination.AccountAgent || targetState.isSharingSubpage || initialState.isSharingSubpage)) {
                                    sharedAxisX(deeper, phoneShiftPx, motion)
                                } else {
                                    fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                                }
                            },
                            label = "settings-page",
                        ) { shown ->
                            // The page head keeps 40 dp at its end, clear of the close button (§1 "Close button").
                            CompositionLocalProvider(LocalPageHeadEndInset provides 40.dp) {
                                PageScroll(shown, compact = false) { page(shown, false) }
                            }
                        }
                        IconButton(
                            onClick = controller::close,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = SettingsDialogMetrics.CloseInset, end = SettingsDialogMetrics.CloseInset)
                                .size(40.dp)
                                .testTag("settings-close"),
                        ) {
                            Icon(PropertySymbols.Close, contentDescription = "Close settings", modifier = Modifier.size(24.dp))
                        }
                    }
                }
            } else {
                // Phones (§4): the list first, then the page over it; shared axis X (30 dp and a fade). A predictive
                // back gesture pulls the page towards the end and shrinks it, with the list visible behind.
                // A group's, member's or link's page is one level deeper (ui-groups.md §1.8): the same shared axis.
                val progress = backProgress
                CompositionLocalProvider(LocalPaneItemTone provides MaterialTheme.colorScheme.surfaceContainer) {
                    if (showsPage && progress != null) list(Modifier.fillMaxSize())
                    AnimatedContent(
                        targetState = if (showsPage) destination else null,
                        transitionSpec = {
                            val deeper = (targetState?.depth ?: 0) >= (initialState?.depth ?: 0)
                            if (reducedMotion) {
                                fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                            } else {
                                sharedAxisX(deeper, phoneShiftPx, motion)
                            }
                        },
                        contentKey = { shown -> if (shown == null) 0 else if (shown.depth >= 2) shown else 1 },
                        label = "settings-phone",
                    ) { shownPage ->
                        if (shownPage == null) {
                            list(Modifier.fillMaxSize())
                        } else {
                            PhonePage(
                                destination = shownPage,
                                title = phonePageTitle(shownPage, availability, membersGroups, agentsSettings, publicSite),
                                backProgress = progress,
                                onBack = ::goBack,
                            ) { page(shownPage, true) }
                        }
                    }
                }
            }
            HikiSnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** The phone page's title in its top bar (once the page scrolls under it). */
private fun phonePageTitle(destination: SettingsDestination, availability: SettingsAvailability, membersGroups: io.hiki.app.groups.MembersGroupsState?, agentsSettings: io.hiki.app.agents.AgentsSettingsState?, publicSite: io.hiki.app.sharing.PublicSiteState?): String = when (destination) {
    SettingsDestination.WorkspaceGeneral -> "General"
    SettingsDestination.WorkspaceSharing -> "Sharing"
    SettingsDestination.WorkspaceLinks -> "Share links"
    SettingsDestination.WorkspacePublicSite -> "Public site"
    is SettingsDestination.WorkspacePublicSitePages -> publicSite?.site(destination.publicationId)?.title ?: "Site"
    SettingsDestination.WorkspaceMembers -> membersGroups?.pageName ?: if (availability.personalWorkspace) "Who has access" else "Members & Groups"
    is SettingsDestination.WorkspaceGroup -> membersGroups?.groupSummary(destination.groupId)?.name ?: "Group"
    is SettingsDestination.WorkspaceMember -> membersGroups?.member(destination.userId)?.let { it.name.ifBlank { it.username } } ?: "Member"
    SettingsDestination.NewInviteLink -> "New invite link"
    is SettingsDestination.InviteLink -> "Invite link"
    SettingsDestination.Server -> when {
        availability.localWorkspace -> "This computer"
        availability.accountName != null -> availability.accountName
        else -> availability.serverName ?: "Account"
    }
    SettingsDestination.ServersAndAccounts -> "Servers and accounts"
    SettingsDestination.AccountAgents -> "Agents"
    is SettingsDestination.AccountAgent -> agentsSettings?.summaryOf(destination.agentId)?.name ?: "Agent"
    is SettingsDestination.ServerDetail -> "Server"
    SettingsDestination.Appearance -> "Appearance"
    SettingsDestination.Editing -> "Editing"
    SettingsDestination.Spelling -> "Spelling"
    SettingsDestination.About -> "About Hiki"
}

/** The shared axis X (ui-settings.md §4): 30 dp and a fade, forward ([deeper]) or back. */
private fun sharedAxisX(deeper: Boolean, shiftPx: Int, motion: androidx.compose.material3.MotionScheme): androidx.compose.animation.ContentTransform =
    (slideInHorizontally(motion.defaultSpatialSpec()) { if (deeper) shiftPx else -shiftPx } + fadeIn(motion.fastEffectsSpec())) togetherWith
        (slideOutHorizontally(motion.defaultSpatialSpec()) { if (deeper) -shiftPx else shiftPx } + fadeOut(motion.fastEffectsSpec()))

/**
 * The phone page (§4): a 64 dp top bar with the back arrow; when the page scrolls under it, the bar fills with
 * `surfaceContainer` and shows the page's title (22/28), the M3 small top app bar behaviour.
 */
@Composable
private fun PhonePage(destination: SettingsDestination, title: String, backProgress: Float?, onBack: () -> Unit, content: @Composable () -> Unit) {
    val scroll = remember(destination) { ScrollState(0) }
    val scrolled = scroll.value > 0
    val motion = MaterialTheme.motionScheme
    val barColor by animateColorAsState(if (scrolled) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surface, motion.fastEffectsSpec())
    Column(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                if (backProgress != null) {
                    val scale = 1f - 0.1f * backProgress
                    scaleX = scale
                    scaleY = scale
                    translationX = 48.dp.toPx() * backProgress
                    clip = true
                    shape = RoundedCornerShape(SettingsDialogMetrics.FullScreenPaneCorner * backProgress)
                }
            }
            .background(MaterialTheme.colorScheme.surface)
            .testTag("settings-page"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().height(64.dp).background(barColor).padding(start = 4.dp, end = 16.dp),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("settings-back")) {
                Icon(SearchSymbols.ArrowBack, contentDescription = "Back", modifier = Modifier.size(24.dp))
            }
            if (scrolled) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 4.dp).testTag("settings-page-bar-title"),
                )
            }
        }
        PageScroll(destination, compact = true, scroll = scroll) { content() }
    }
}

/**
 * The page's scrolling column: centred, at most 720 dp; 32 dp top, 40 dp sides and 64 dp bottom (phones: 16 dp sides,
 * 8 dp top), with the overlay scrollbar 4 dp from the end and 20 dp from the top and bottom.
 */
@Composable
private fun PageScroll(destination: SettingsDestination, compact: Boolean, scroll: ScrollState = remember(destination) { ScrollState(0) }, content: @Composable () -> Unit) {
    var viewportHeight by remember { mutableStateOf(0) }
    Box(Modifier.fillMaxSize().onSizeChanged { viewportHeight = it.height }) {
        CompositionLocalProvider(LocalSettingViewportHeight provides viewportHeight) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(horizontal = if (compact) 16.dp else 40.dp)
                    .padding(top = if (compact) 8.dp else 32.dp, bottom = 64.dp)
                    .testTag("settings-page-scroll"),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(Modifier.widthIn(max = SettingsDialogMetrics.ContentMaxWidth).fillMaxWidth().testTag("settings-page-column")) { content() }
            }
        }
        OverlayScrollbar(scroll, Modifier.align(Alignment.TopEnd).padding(end = 4.dp), trackInset = 20.dp)
    }
}

/** The page for [destination]. */
@Composable
private fun SettingsPageContent(
    destination: SettingsDestination,
    host: SettingsHost,
    backend: AccountBackend?,
    platform: IdentityPlatform?,
    actions: SettingsActions?,
    pendingChanges: () -> Int,
    compact: Boolean,
    myUsername: String?,
    membersGroups: io.hiki.app.groups.MembersGroupsState?,
    agentsSettings: io.hiki.app.agents.AgentsSettingsState?,
    menuColors: Boolean,
) {
    val controller = host.controller
    val workspaceLinks = LocalWorkspaceLinks.current
    val noActions = remember { SettingsActions(onClose = {}, onAddServer = {}, onSignIn = {}) }
    val accountActions = actions ?: noActions
    val identity = backend?.currentIdentity?.collectAsState()?.value
    when (destination) {
        SettingsDestination.Appearance -> AppearancePage(host.preferences, menuColors, compact)
        // Inline comments (#18) is the device's preference, the same as the comments sidebar's ⋮ menu.
        SettingsDestination.Editing -> EditingPage(host.preferences.editor, compact, inlineComments = host.preferences, onOpenSpelling = { controller.navigate(SettingsDestination.Spelling) })
        SettingsDestination.Spelling -> currentSpellChecking()?.let { SpellingPage(it, host.preferences.editor, compact) }
        SettingsDestination.About -> AboutPage(compact)
        SettingsDestination.WorkspaceGeneral -> if (backend != null) WorkspaceGeneralPage(backend, platform, compact)
        SettingsDestination.WorkspaceSharing -> if (backend != null) io.hiki.app.identity.WorkspaceSharingPage(backend, compact)
        SettingsDestination.WorkspaceLinks -> if (workspaceLinks != null) io.hiki.app.sharing.WorkspaceLinksPage(workspaceLinks, compact, onBack = controller::back)
        SettingsDestination.WorkspacePublicSite -> LocalPublicSite.current?.let { io.hiki.app.sharing.PublicSitePage(it, compact) }
        is SettingsDestination.WorkspacePublicSitePages -> LocalPublicSite.current?.let { io.hiki.app.sharing.PublicSitePagesPage(it, destination.publicationId, compact) }
        SettingsDestination.WorkspaceMembers -> {
            val workspaceId = identity?.workspace?.id
            when {
                membersGroups != null -> io.hiki.app.groups.MembersGroupsPage(
                    membersGroups,
                    compact,
                    invites = { io.hiki.app.groups.InviteLinksTab(membersGroups) },
                    onCreateInviteLink = membersGroups.invites::startNew,
                )
                // Account backends without the groups API (tests' stubs): the members-only page.
                backend != null && identity != null && workspaceId != null ->
                    MembersPage(backend, identity.accountKey, workspaceId, identity.workspace.name, identity.serverName, myUsername, compact)
            }
        }
        is SettingsDestination.WorkspaceGroup -> if (membersGroups != null) io.hiki.app.groups.GroupPage(membersGroups, destination.groupId, compact)
        is SettingsDestination.WorkspaceMember -> if (membersGroups != null) io.hiki.app.groups.MemberPage(membersGroups, destination.userId, compact)
        SettingsDestination.NewInviteLink -> if (membersGroups != null) io.hiki.app.groups.NewInviteLinkPage(membersGroups, compact)
        is SettingsDestination.InviteLink -> if (membersGroups != null) io.hiki.app.groups.InviteLinkPage(membersGroups, destination.linkId, compact)
        SettingsDestination.Server -> if (backend != null && identity != null) {
            ServerSettingsPage(backend, identity.accountKey, accountActions, pendingChanges, compact, breadcrumb = false, onNavigate = controller::navigate, editor = host.preferences.editor)
        }
        SettingsDestination.AccountAgents -> if (agentsSettings != null) io.hiki.app.agents.AgentsListPage(agentsSettings, compact)
        is SettingsDestination.AccountAgent -> if (agentsSettings != null) {
            io.hiki.app.agents.AgentPage(agentsSettings, destination.agentId, compact, onBack = { controller.navigate(SettingsDestination.AccountAgents) })
        }
        SettingsDestination.ServersAndAccounts -> if (backend != null) {
            ServersPage(backend, { page -> controller.navigate(page.toDestination()) }, accountActions, compact)
        }
        is SettingsDestination.ServerDetail -> if (backend != null) {
            ServerSettingsPage(backend, destination.accountKey, accountActions, pendingChanges, compact, breadcrumb = true, onNavigate = controller::navigate, editor = host.preferences.editor)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The sidebar (two panes) and the phone list (§1 "Sidebar", §4 "List screen").

/** What the list's head and foot show for [scope]: the title, the workspace chip, the cross-link's avatars. */
private data class SettingsListHeader(
    val scope: SettingsScope,
    val title: String,
    val workspaceName: String,
    val workspaceInitials: String,
    val workspaceImage: ImageBitmap?,
    val userInitials: String,
    val crossLink: Boolean,
)

@Composable
private fun SettingsList(
    controller: SettingsController,
    header: SettingsListHeader,
    areas: List<SettingsArea>,
    results: SettingsSearchResults,
    /** The other dialog's matches (ui-settings-split.md §2.1 "Search finds both"). */
    otherResults: SettingsSearchResults,
    selected: SettingsDestination?,
    searchFocus: FocusRequester,
    phone: Boolean,
    onSwap: (SettingsScope) -> Unit,
    modifier: Modifier,
) {
    val searching = controller.query.isNotBlank()
    val motion = MaterialTheme.motionScheme
    fun openFirst() {
        val first = results.groups.firstOrNull() ?: otherResults.groups.firstOrNull() ?: return
        val setting = first.settings.firstOrNull()
        if (setting != null) controller.reveal(setting) else controller.navigate(first.area.destination)
    }
    // The sidebar: 12 dp padding, items on its content edge. The phone list: 16 dp margins.
    val margin = if (phone) 16.dp else 12.dp
    Column(modifier.padding(top = if (phone) 0.dp else 12.dp, bottom = 16.dp).testTag(if (phone) "settings-list" else "settings-sidebar")) {
        if (phone) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(64.dp).padding(start = 4.dp)) {
                IconButton(onClick = controller::close, modifier = Modifier.testTag("settings-close")) {
                    Icon(PropertySymbols.Close, contentDescription = "Close settings", modifier = Modifier.size(24.dp))
                }
            }
        }
        // Swapping dialogs never re-animates the dialog: only the head and the items cross-fade (the user's motion rule).
        Crossfade(targetState = header, animationSpec = motion.fastEffectsSpec(), label = "settings-list-head") { shown ->
            Column(Modifier.fillMaxWidth()) {
                if (phone) {
                    Text(
                        shown.title,
                        style = MaterialTheme.typography.appTitleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        modifier = Modifier.padding(start = margin + 16.dp, top = 16.dp).testTag("settings-title"),
                    )
                    Spacer(Modifier.height(if (shown.scope == SettingsScope.Workspace) 8.dp else 16.dp))
                } else {
                    // A 56 dp bar holds the small app title's 36 sp line box, centred both ways (the user, 2026-11-25).
                    Box(Modifier.padding(horizontal = margin).fillMaxWidth().height(56.dp), contentAlignment = Alignment.Center) {
                        Text(
                            shown.title,
                            // The small app title (headlineMedium; the user's decisions, 2026-11-25).
                            style = MaterialTheme.typography.appTitleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            modifier = Modifier.testTag("settings-title"),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                }
                if (shown.scope == SettingsScope.Workspace) {
                    WorkspaceChip(shown.workspaceName, shown.workspaceInitials, shown.workspaceImage, Modifier.padding(horizontal = margin))
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
        SearchSettingsField(
            query = controller.query,
            onQueryChange = { controller.query = it },
            onSubmit = ::openFirst,
            focusRequester = searchFocus,
            modifier = Modifier.padding(horizontal = margin),
        )
        Spacer(Modifier.height(8.dp))
        val scroll = remember(header.scope) { ScrollState(0) }
        val itemTone = if (phone) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceBright
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Crossfade(targetState = header.scope, animationSpec = motion.fastEffectsSpec(), label = "settings-list-items") { shownScope ->
                Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = margin).padding(bottom = 8.dp)) {
                    if (!searching) {
                        for ((group, groupAreas) in areas.filter { it.scope == shownScope }.groupBy { it.group }) {
                            if (group.isNotBlank()) SidebarGroupHeader(group) else Spacer(Modifier.height(8.dp))
                            groupAreas.forEachIndexed { index, area ->
                                AreaItem(
                                    area, index, groupAreas.size,
                                    selected = area.destination == selected || (area.destination == SettingsDestination.ServersAndAccounts && selected is SettingsDestination.ServerDetail) ||
                                        (area.destination == SettingsDestination.WorkspaceMembers && selected?.isMembersSubpage == true) ||
                                        (area.destination == SettingsDestination.WorkspaceSharing && selected?.isSharingSubpage == true) ||
                                        (area.destination == SettingsDestination.AccountAgents && selected is SettingsDestination.AccountAgent),
                                    tone = itemTone,
                                    onClick = { controller.navigate(area.destination) },
                                )
                                if (index < groupAreas.lastIndex) Spacer(Modifier.height(2.dp))
                            }
                        }
                        if (header.crossLink) {
                            // The last item, after a 16 dp gap and without a group label (§2.1 "Cross-link").
                            Spacer(Modifier.height(16.dp))
                            CrossLinkItem(header, shownScope, itemTone, onClick = { onSwap(shownScope.other) })
                        }
                    } else {
                        SearchResultGroups(controller, results, selected, itemTone)
                        if (!otherResults.isEmpty) {
                            // The other dialog's matches after this one's (§2.1): choosing one swaps the dialog.
                            SidebarGroupHeader(if (shownScope == SettingsScope.Personal) "In Workspace settings" else "In your settings", testTag = "settings-group-other")
                            SearchResultGroups(controller, otherResults, selected = null, itemTone, withGroupHeaders = false)
                        }
                        if (results.isEmpty && otherResults.isEmpty) {
                            Text(
                                "No settings match “${controller.query.trim()}”.",
                                style = IdentityText.supporting(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp).testTag("settings-no-results"),
                            )
                        }
                    }
                }
            }
            OverlayScrollbar(scroll, Modifier.align(Alignment.TopEnd))
        }
    }
}

/** Alternative A (§3): each matching category with its matching settings under it, connected. */
@Composable
private fun SearchResultGroups(controller: SettingsController, results: SettingsSearchResults, selected: SettingsDestination?, itemTone: Color, withGroupHeaders: Boolean = true) {
    for ((group, groups) in results.groups.groupBy { it.area.group }) {
        if (withGroupHeaders && group.isNotBlank()) SidebarGroupHeader(group) else Spacer(Modifier.height(8.dp))
        groups.forEachIndexed { groupIndex, match ->
            val shownSettings = match.settings.take(MAX_RESULTS_PER_AREA)
            val more = match.settings.size - shownSettings.size
            val count = 1 + shownSettings.size + (if (more > 0) 1 else 0)
            AreaItem(
                match.area, 0, count,
                selected = match.area.destination == selected,
                tone = itemTone,
                onClick = { controller.navigate(match.area.destination) },
            )
            shownSettings.forEachIndexed { settingIndex, entry ->
                Spacer(Modifier.height(2.dp))
                ResultItem(
                    label = highlightedLabel(entry.label, controller.query),
                    index = 1 + settingIndex, count = count, tone = itemTone,
                    testTag = "settings-result-${entry.settingId ?: entry.label.lowercase().replace(' ', '-')}",
                    onClick = { controller.reveal(entry) },
                )
            }
            if (more > 0) {
                Spacer(Modifier.height(2.dp))
                ResultItem(
                    label = AnnotatedString("$more more"),
                    index = count - 1, count = count, tone = itemTone,
                    testTag = "settings-result-more-${match.area.testTag}",
                    onClick = { controller.navigate(match.area.destination) },
                )
            }
            if (groupIndex < groups.lastIndex) Spacer(Modifier.height(8.dp))
        }
    }
}

/**
 * Workspace settings' chip under the title (ui-settings-split.md §2.1): the 24 dp workspace avatar and the name (16 sp
 * medium), 48 dp, on the items' 16 dp start edge. Static: only the open workspace (decided ★).
 */
@Composable
private fun WorkspaceChip(name: String, initials: String, image: ImageBitmap?, modifier: Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().height(48.dp).padding(start = 16.dp, end = 12.dp).testTag("settings-workspace-chip"),
    ) {
        io.hiki.app.identity.WorkspaceAvatar(initials, image, io.hiki.app.identity.WorkspaceAvatarSize.Menu)
        Spacer(Modifier.width(12.dp))
        Text(
            name,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * The cross-link (§2.1): in Settings "Workspace settings" with the 20 dp workspace avatar and its name as support text;
 * in Workspace settings "Your settings" with the 20 dp user avatar; `arrow_forward` trailing.
 */
@Composable
private fun CrossLinkItem(header: SettingsListHeader, scope: SettingsScope, tone: Color, onClick: () -> Unit) {
    val toWorkspace = scope == SettingsScope.Personal
    ConnectedItem(index = 0, count = 1, height = if (toWorkspace) 56.dp else 48.dp, selected = false, tone = tone, testTag = "settings-cross-link", onClick = onClick) { contentColor ->
        if (toWorkspace) {
            SquareAvatar(header.workspaceInitials, header.workspaceImage, 20.dp, 6.dp, MaterialTheme.typography.labelSmall.fontSize)
        } else {
            io.hiki.app.identity.UserAvatar(header.userInitials, size = 20.dp, initialsStyle = MaterialTheme.typography.labelSmall)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(if (toWorkspace) "Workspace settings" else "Your settings", style = MaterialTheme.typography.labelLarge, color = contentColor, maxLines = 1)
            if (toWorkspace && header.workspaceName.isNotEmpty()) {
                Text(
                    header.workspaceName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        Icon(io.hiki.app.icons.TypeEditorSymbols.ArrowForward, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}

/** At most this many results under a category, then "N more" (§3). */
private const val MAX_RESULTS_PER_AREA = 5

/** [label] with the query's matches in 600 weight. */
private fun highlightedLabel(label: String, query: String): AnnotatedString {
    val ranges = matchedRanges(label, query)
    return buildAnnotatedString {
        append(label)
        for (range in ranges) addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), range.first, range.last + 1)
    }
}

/** "Search settings" (§1): 48 dp, fully round, `surfaceContainerHighest`, `search` 20 dp at 16 dp; Enter opens the first result. */
@Composable
private fun SearchSettingsField(query: String, onQueryChange: (String) -> Unit, onSubmit: () -> Unit, focusRequester: FocusRequester, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val style = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, color = colors.onSurface).withThemeFontFamily()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .testTag("settings-search-field")
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(colors.surfaceContainerHighest)
            .padding(start = 16.dp, end = 4.dp),
    ) {
        Icon(MaterialSymbols.Search, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Text("Search settings", style = style.copy(color = colors.onSurfaceVariant), maxLines = 1)
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = style,
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Enter, Key.NumPadEnter -> {
                                onSubmit()
                                true
                            }
                            // ↓ moves into the results (§3 "Keyboard").
                            Key.DirectionDown -> focusManager.moveFocus(FocusDirection.Next)
                            else -> false
                        }
                    }
                    .semantics { contentDescription = "Search settings" }
                    .testTag("settings-search"),
            )
        }
        if (query.isNotEmpty()) {
            IconButton(
                onClick = {
                    onQueryChange("")
                    runCatching { focusRequester.requestFocus() }
                },
                modifier = Modifier.size(40.dp).testTag("settings-search-clear"),
            ) {
                Icon(PropertySymbols.Close, contentDescription = "Clear search", modifier = Modifier.size(20.dp))
            }
        } else {
            Spacer(Modifier.height(40.dp))
        }
    }
}

/** A group header as in ui-sidebar.md: 14 sp medium, `onSurfaceVariant`, 16 dp start, 16 dp top, 6 dp bottom. */
@Composable
private fun SidebarGroupHeader(text: String, testTag: String = "settings-group-$text") {
    Text(
        text,
        style = IdentityText.groupHeader(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 6.dp).testTag(testTag),
    )
}

/** A category item: its icon (Account: the 20 dp user avatar at the icon's place, ui-settings-split.md §2.2). */
@Composable
private fun AreaItem(area: SettingsArea, index: Int, count: Int, selected: Boolean, tone: Color, onClick: () -> Unit) {
    ConnectedItem(index = index, count = count, height = 48.dp, selected = selected, tone = tone, testTag = area.testTag, onClick = onClick) { contentColor ->
        if (area.userInitials != null) {
            io.hiki.app.identity.UserAvatar(area.userInitials, size = 20.dp, initialsStyle = MaterialTheme.typography.labelSmall, modifier = Modifier.testTag("settings-area-account-avatar"))
        } else {
            Icon(area.icon, contentDescription = null, tint = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(area.label, style = MaterialTheme.typography.labelLarge, color = contentColor, maxLines = 1, modifier = Modifier.weight(1f))
    }
}

/** A search result under its category (§3): 40 dp, label 14 sp regular at the 48 dp label edge. */
@Composable
private fun ResultItem(label: AnnotatedString, index: Int, count: Int, tone: Color, testTag: String, onClick: () -> Unit) {
    ConnectedItem(index = index, count = count, height = 40.dp, selected = false, tone = tone, testTag = testTag, onClick = onClick) { contentColor ->
        Spacer(Modifier.width(32.dp))
        Text(label, style = TextStyle(fontSize = 14.sp, lineHeight = 20.sp).withThemeFontFamily(), color = contentColor, maxLines = 1, modifier = Modifier.weight(1f))
    }
}

/**
 * An item of a connected list (ui-admin.md "Connected list"): 16/4 dp corners; hover 12 dp and the `onSurface` layer
 * at 8 %; selected `secondaryContainer`, fully round. Corners move with `fastSpatialSpec`, colours with `fastEffectsSpec`.
 */
@Composable
private fun ConnectedItem(
    index: Int,
    count: Int,
    height: Dp,
    selected: Boolean,
    tone: Color,
    testTag: String,
    onClick: () -> Unit,
    content: @Composable RowScope.(contentColor: Color) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val active = hovered || pressed || focused
    val round = height / 2
    val topCorner by animateDpAsState(
        when {
            selected -> round
            active -> 12.dp
            index == 0 -> 16.dp
            else -> 4.dp
        },
        motion.fastSpatialSpec(),
    )
    val bottomCorner by animateDpAsState(
        when {
            selected -> round
            active -> 12.dp
            index == count - 1 -> 16.dp
            else -> 4.dp
        },
        motion.fastSpatialSpec(),
    )
    val container by animateColorAsState(if (selected) colors.secondaryContainer else tone, motion.fastEffectsSpec())
    val layer by animateColorAsState(
        colors.onSurface.copy(alpha = if (selected) 0f else if (pressed || focused) 0.10f else if (hovered) 0.08f else 0f),
        motion.fastEffectsSpec(),
    )
    val contentColor = if (selected) colors.onSecondaryContainer else colors.onSurface
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(topStart = topCorner, topEnd = topCorner, bottomEnd = bottomCorner, bottomStart = bottomCorner))
            .background(container)
            .background(layer)
            .hoverable(interactionSource)
            .clickable(interactionSource, indication = null, role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 16.dp)
            .testTag(testTag),
    ) {
        content(contentColor)
    }
}
