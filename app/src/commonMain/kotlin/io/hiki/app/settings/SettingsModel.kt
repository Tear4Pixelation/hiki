package io.hiki.app.settings

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.app.data.PersistedSidebarLocalSettings
import io.hiki.app.shell.ShellShortcuts

/**
 * Which of the two dialogs (ui-settings-split.md §2.1): **Settings** (yours: account, agents, preferences, this
 * device) or **Workspace settings** (the open workspace, for everyone in it). One frame; they never show each other's
 * pages.
 */
enum class SettingsScope {
    Personal,
    Workspace,
    ;

    val other: SettingsScope get() = if (this == Personal) Workspace else Personal
}

/** A page of Settings or Workspace settings (ui-settings.md "Areas", ui-settings-split.md §2.2–§2.4). */
sealed interface SettingsDestination {
    /** Workspace settings → General: name, icon, storage, organization (ui-app-identity.md §3, ui-settings-split.md §2.3). */
    data object WorkspaceGeneral : SettingsDestination

    /** The open workspace's Members & Groups (ui-groups.md §1; M8.4b members API, M8.7 groups). */
    data object WorkspaceMembers : SettingsDestination

    /** Workspace settings → Sharing: Allow publishing, Public site, Agents allowed (ui-settings-split.md §2.3). */
    data object WorkspaceSharing : SettingsDestination

    /**
     * Workspace settings → Sharing → **Share links** (ui-share.md §7): every link of the workspace for Admins, your own
     * for everyone else. One level under Sharing; back returns there.
     */
    data object WorkspaceLinks : SettingsDestination

    /**
     * Workspace settings → Sharing → **Public site** (docs/publish.md §11.5): "Publish the whole workspace", one section
     * per address with its sites, `/p/`, Offline. One level under Sharing; back returns there.
     */
    data object WorkspacePublicSite : SettingsDestination

    /** A site's page under Public site: all its pages and their addresses (searchable, each editable). */
    data class WorkspacePublicSitePages(val publicationId: String) : SettingsDestination

    /** A group's page under Members & Groups (ui-groups.md §1.3): one level deeper, back returns to Members & Groups. */
    data class WorkspaceGroup(val groupId: String) : SettingsDestination

    /** A member's page under Members & Groups (ui-groups.md §1.6). */
    data class WorkspaceMember(val userId: String) : SettingsDestination

    /** "New invite link" under Members & Groups (ui-groups.md §1.5). */
    data object NewInviteLink : SettingsDestination

    /** An invite link's page under Members & Groups (ui-groups.md §1.5). */
    data class InviteLink(val linkId: String) : SettingsDestination

    /**
     * Settings → **Account** (ui-settings-split.md §2.2): the open workspace's account, titled with your name, with its
     * server as a section; "This computer" for a local workspace (§2.4).
     */
    data object Server : SettingsDestination

    /** Every server this device knows (desktop and Android; the web app has one server). */
    data object ServersAndAccounts : SettingsDestination

    /** Account → Agents (ui-agents.md §4, M9.6): the caller's agents on the open workspace's server. */
    data object AccountAgents : SettingsDestination

    /** An agent's page under Agents: one level deeper, back returns to Agents. */
    data class AccountAgent(val agentId: String) : SettingsDestination

    /** One account's page under Servers and accounts: [accountKey] is [io.hiki.app.accounts.ServerSummary.accountKey] (a server key names its first account). */
    data class ServerDetail(val accountKey: String) : SettingsDestination

    data object Appearance : SettingsDestination

    data object Editing : SettingsDestination

    /** Spelling and grammar (docs/ui-spelling.md "Settings"); only where there is a checker with languages. */
    data object Spelling : SettingsDestination

    data object About : SettingsDestination
}

/** The dialog a page belongs to. */
val SettingsDestination.scope: SettingsScope
    get() = if (this == SettingsDestination.WorkspaceGeneral || this == SettingsDestination.WorkspaceMembers || this == SettingsDestination.WorkspaceSharing || isSharingSubpage || isMembersSubpage) {
        SettingsScope.Workspace
    } else {
        SettingsScope.Personal
    }

/** True for the pages one level under Members & Groups (a group's, a member's, an invite link's). */
val SettingsDestination.isMembersSubpage: Boolean
    get() = this is SettingsDestination.WorkspaceGroup || this is SettingsDestination.WorkspaceMember ||
        this is SettingsDestination.InviteLink || this == SettingsDestination.NewInviteLink

/** True for the pages under Sharing (Share links, Public site and a site's pages there). */
val SettingsDestination.isSharingSubpage: Boolean
    get() = this == SettingsDestination.WorkspaceLinks || this == SettingsDestination.WorkspacePublicSite || this is SettingsDestination.WorkspacePublicSitePages

/** The sidebar area a page belongs to (a subpage's area is the page it opens from); search groups by it. */
val SettingsDestination.area: SettingsDestination
    get() = when {
        isMembersSubpage -> SettingsDestination.WorkspaceMembers
        isSharingSubpage -> SettingsDestination.WorkspaceSharing
        this is SettingsDestination.ServerDetail -> SettingsDestination.ServersAndAccounts
        this is SettingsDestination.AccountAgent -> SettingsDestination.AccountAgents
        else -> this
    }

/** How deep a page is in the narrow flow: the list 0, an area 1, a detail page (a server's, a group's…) 2, a site's pages 3. */
internal val SettingsDestination.depth: Int
    get() = when {
        this is SettingsDestination.WorkspacePublicSitePages -> 3
        isMembersSubpage || isSharingSubpage || this is SettingsDestination.ServerDetail || this is SettingsDestination.AccountAgent -> 2
        else -> 1
    }

/**
 * The command palette's view of Settings (ui-settings-split.md §2.5): [hasAccount] offers "Settings: Agents";
 * [workspaceHasMembers] "Workspace: Members & Groups" (or "Who has access" for a [personalWorkspace]) and "Workspace:
 * Sharing"; [hasSpelling] "Settings: Spelling".
 */
data class SettingsHints(
    val hasAccount: Boolean = false,
    val workspaceHasMembers: Boolean = false,
    val personalWorkspace: Boolean = false,
    val hasSpelling: Boolean = false,
)

/** What Settings asks the app shell for ([SettingsController.shellRequest]). */
sealed interface SettingsShellRequest {
    /** Opens [pageId]. */
    data class OpenPage(val pageId: String) : SettingsShellRequest

    /** Opens the Share dialog of [pageId]. */
    data class OpenPageSharing(val pageId: String) : SettingsShellRequest

    /** Opens the type Share dialog of [typeId], named [name]. */
    data class OpenTypeSharing(val typeId: String, val name: String) : SettingsShellRequest

    /**
     * Opens Share → Publish (docs/publish.md §11.4): of [pageId], or for [wholeWorkspace] of the workspace's first page
     * with the form on "The whole workspace" (a site published that way shows its Publish view).
     */
    data class OpenPublishing(val pageId: String?, val wholeWorkspace: Boolean) : SettingsShellRequest
}

/** One highlight request: [settingId] flashes once on its page; [serial] tells repeated requests for the same id apart. */
data class SettingHighlight(val settingId: String, val serial: Int)

/**
 * Whether Settings or Workspace settings is open ([scope]) and where: the page, the narrow layout's list-or-page state,
 * the search query and the highlighted setting. One per app window ([LocalSettingsHost]); the account menu, the
 * switcher's "Workspace settings", Ctrl+, / Ctrl+Shift+, and the search results drive it. Each dialog reopens at the
 * page it showed last in this session (ui-settings-split.md §2.1 "Opens at").
 */
@Stable
class SettingsController(initialDestination: SettingsDestination = SettingsDestination.Server) {
    var isOpen: Boolean by mutableStateOf(false)
        private set

    /** Which dialog shows; swapping keeps the dialog open (only its content cross-fades). */
    var scope: SettingsScope by mutableStateOf(initialDestination.scope)
        private set

    /** The page in the pane (wide), or the page shown over the list (narrow, when [showsPage]). */
    var destination: SettingsDestination by mutableStateOf(initialDestination)
        private set

    /** Narrow layouts only: the page (true) or the list of areas (false). */
    var showsPage: Boolean by mutableStateOf(false)
        private set

    var query: String by mutableStateOf("")

    var highlight: SettingHighlight? by mutableStateOf(null)
        private set

    /** Bumped on every open: the dialog's focus and entrance key on it (not on a swap between the two dialogs). */
    var openCount: Int by mutableIntStateOf(0)
        private set

    /**
     * Whether the open workspace has Workspace settings: false for page guests (a workspace only in "Shared with me")
     * and without a workspace (ui-settings-split.md §2.3). Ctrl+Shift+, and the palette check it; the dialog keeps it.
     */
    var workspaceSettingsAvailable: Boolean by mutableStateOf(false)

    /** What the palette's settings commands need to know (the dialog keeps it current, open or not). */
    var hints: SettingsHints by mutableStateOf(SettingsHints())

    /**
     * Something Settings asks the app shell to do (Share links' Open page and Open sharing of <page>, ui-share.md §7):
     * the shell does it, clears this and closes Settings.
     */
    var shellRequest: SettingsShellRequest? by mutableStateOf(null)

    private var lastPersonal: SettingsDestination = if (initialDestination.scope == SettingsScope.Personal) initialDestination else SettingsDestination.Server
    private var lastWorkspace: SettingsDestination = if (initialDestination.scope == SettingsScope.Workspace) initialDestination else SettingsDestination.WorkspaceGeneral
    private var highlightSerial = 0

    private fun show(page: SettingsDestination) {
        destination = page
        scope = page.scope
        if (page.scope == SettingsScope.Personal) lastPersonal = page else lastWorkspace = page
    }

    /**
     * Opens at [destination] (its dialog and page, also on phones), or Settings (yours) where it was last (phones: the
     * list first).
     */
    fun open(destination: SettingsDestination? = null) {
        show(destination ?: lastPersonal)
        showsPage = destination != null
        highlight = null
        query = ""
        if (!isOpen) openCount++
        isOpen = true
    }

    /**
     * Opens [scope]'s dialog: Settings where it was last, Workspace settings at General (phones: the list first). An
     * open dialog swaps in place ([swap]).
     */
    fun open(scope: SettingsScope) {
        if (isOpen) {
            swap(scope)
            return
        }
        open(if (scope == SettingsScope.Personal) lastPersonal else SettingsDestination.WorkspaceGeneral)
        showsPage = false
    }

    /**
     * The cross-link, Ctrl+, in Workspace settings, Ctrl+Shift+, in Settings: the other dialog in place, at its last
     * page (Workspace settings: General), without the dialog's entrance again. Phones show the new dialog's list.
     */
    fun swap(scope: SettingsScope) {
        if (!isOpen) {
            open(scope)
            return
        }
        if (scope == this.scope) return
        show(if (scope == SettingsScope.Personal) lastPersonal else lastWorkspace)
        showsPage = false
        highlight = null
        query = ""
    }

    fun close() {
        isOpen = false
        query = ""
        highlight = null
    }

    fun navigate(destination: SettingsDestination) {
        show(destination)
        showsPage = true
        highlight = null
    }

    /** Narrow layouts: back from a page (a server's detail goes to Servers and accounts, everything else to the list). */
    fun back() {
        val current = destination
        if (current is SettingsDestination.ServerDetail) {
            show(SettingsDestination.ServersAndAccounts)
        } else if (current is SettingsDestination.AccountAgent) {
            show(SettingsDestination.AccountAgents)
        } else if (current.isMembersSubpage) {
            show(SettingsDestination.WorkspaceMembers)
        } else if (current is SettingsDestination.WorkspacePublicSitePages) {
            show(SettingsDestination.WorkspacePublicSite)
        } else if (current.isSharingSubpage) {
            show(SettingsDestination.WorkspaceSharing)
        } else {
            showsPage = false
        }
        highlight = null
    }

    /** While searching: the pane follows the first matching page of this dialog (phones stay on the list). */
    fun preview(destination: SettingsDestination) {
        if (destination.scope == scope) show(destination)
    }

    /** A search result, in this dialog or the other one (which swaps in): its page, and the setting pulses once. */
    fun reveal(entry: SettingEntry) {
        show(entry.destination)
        showsPage = true
        highlight = entry.settingId?.let { SettingHighlight(it, ++highlightSerial) }
    }
}

/** What the Settings dialog needs from the app around it (HikiApp provides it). */
class SettingsHost(
    val controller: SettingsController,
    val preferences: DevicePreferences,
    /** The open workspace's sidebar settings; null while no workspace is open. */
    val sidebar: PersistedSidebarLocalSettings?,
    /** The window-level shortcuts (desktop, web): Settings takes them over while it is open. */
    val shortcuts: ShellShortcuts?,
)

val LocalSettingsHost = staticCompositionLocalOf<SettingsHost?> { null }
