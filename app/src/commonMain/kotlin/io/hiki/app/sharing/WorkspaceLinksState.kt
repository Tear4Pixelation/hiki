package io.hiki.app.sharing

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.settings.SettingsShellRequest
import io.hiki.core.access.PropertyAccess
import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.UpdateLinkRequest
import io.hiki.core.accounts.WorkspaceLinksResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * Workspace settings → Sharing → **Share links** (hiki/docs/ui-share.md §7, approved 2026-12-02): the workspace's links
 * from `GET …/links/overview`. Admins get every link, theirs first and then one section per person; everyone else only
 * their own. Revoked links (kept 30 days) wait in a collapsed Revoked section with Restore. Rows are the share dialog's
 * link rows: the level button holds the levels, the ⋮ everything else; Link settings opens the share dialog's link
 * editor in a dialog (phones: full screen).
 */

/** What the Share links page needs from Settings. */
interface WorkspaceLinksHost {
    /** Shows a snackbar; true when its action ("Undo") was used. */
    suspend fun showSnackbar(message: String, actionLabel: String? = null): Boolean

    /** Copies a link's address. */
    fun copyText(text: String)

    /** Leaves Settings for the app shell: Open page, Open sharing of <page>. */
    fun request(request: SettingsShellRequest)
}

/** Which row menu is open: a link's level menu or its ⋮. */
sealed interface WorkspaceLinksMenu {
    data class Level(val linkId: String) : WorkspaceLinksMenu

    data class More(val linkId: String) : WorkspaceLinksMenu
}

/** One person's section: [name] over their links (the caller's own section has [own]). */
data class WorkspaceLinksSection(val creatorId: String?, val name: String, val links: List<LinkSummary>, val own: Boolean)

/** The page's sections now: [sections] of working, expired and switched-off links, then [revoked]. */
data class WorkspaceLinksPlan(val sections: List<WorkspaceLinksSection>, val revoked: List<LinkSummary>, val total: Int, val ownTotal: Int)

@Stable
class WorkspaceLinksState(
    val backend: ShareBackend,
    private val scope: CoroutineScope,
    val workspaceName: String,
    val organizationName: String?,
    val serverName: String,
    val host: WorkspaceLinksHost,
) {
    var response: WorkspaceLinksResponse? by mutableStateOf(null)
        private set

    var loadError: String? by mutableStateOf(null)
        private set

    /** The search field: page titles, type names, people and audiences. */
    var query: String by mutableStateOf("")

    var revokedExpanded: Boolean by mutableStateOf(false)

    var openMenu: WorkspaceLinksMenu? by mutableStateOf(null)

    /** Link settings: the share dialog's state for the link's page (or type), its editor open on [settingsLink]. */
    var settings: ShareDialogState? by mutableStateOf(null)
        private set

    var settingsLink: LinkSummary? by mutableStateOf(null)
        private set

    private var loading = false

    /** Loads the list (once per opening of Settings; actions reload it). */
    fun ensureLoaded() {
        if (response != null || loading) return
        loading = true
        scope.launch {
            reload()
            loading = false
        }
    }

    suspend fun reload() {
        when (val call = backend.workspaceLinks()) {
            is ShareCall.Ok -> {
                response = call.value
                loadError = null
            }
            else -> if (response == null) loadError = call.failureText() ?: "The links couldn’t be loaded"
        }
    }

    /** Whether [link] is one the caller created. */
    fun isOwn(link: LinkSummary): Boolean {
        val you = response?.you
        return you == null || link.createdBy == you
    }

    /** The sections for [query]: own links first, then (Admins) one per person in the server's order. */
    fun plan(): WorkspaceLinksPlan {
        val all = response?.links.orEmpty()
        val needle = query.trim().lowercase()
        val shown = if (needle.isEmpty()) all else all.filter { link ->
            listOfNotNull(link.targetTitle, link.createdByName, audienceShort(link.audience, organizationName)).any { it.lowercase().contains(needle) }
        }
        val live = shown.filter { it.status != LinkStatuses.REVOKED }
        val own = orderedLinks(live.filter(::isOwn))
        val sections = ArrayList<WorkspaceLinksSection>()
        if (own.isNotEmpty()) sections += WorkspaceLinksSection(response?.you, "Your links", own, own = true)
        live.filterNot(::isOwn).groupBy { it.createdBy }.forEach { (creatorId, links) ->
            sections += WorkspaceLinksSection(creatorId, links.first().createdByName ?: "Someone", orderedLinks(links), own = false)
        }
        val liveTotal = all.count { it.status != LinkStatuses.REVOKED }
        return WorkspaceLinksPlan(sections, shown.filter { it.status == LinkStatuses.REVOKED }, liveTotal, all.count { it.status != LinkStatuses.REVOKED && isOwn(it) })
    }

    // ---- Row actions ----

    fun copyLink(link: LinkSummary) {
        openMenu = null
        scope.launch {
            when (val call = backend.linkAddress(link.linkId)) {
                is ShareCall.Ok -> {
                    host.copyText(call.value.url)
                    host.showSnackbar("Link copied")
                }
                else -> host.showSnackbar(call.failureText() ?: "The link couldn’t be copied")
            }
        }
    }

    fun setLevel(link: LinkSummary, level: String) {
        if (level == link.level) return
        scope.launch {
            val call = backend.updateLink(link.linkId, UpdateLinkRequest(level = level))
            reload()
            if (call !is ShareCall.Ok) host.showSnackbar(call.failureText() ?: "")
        }
    }

    fun setPropertyAccess(link: LinkSummary, access: PropertyAccess) {
        if (link.shownPropertyAccess == access) return
        scope.launch {
            val call = backend.updateLink(link.linkId, UpdateLinkRequest(propertyAccess = access.wireName))
            reload()
            if (call !is ShareCall.Ok) host.showSnackbar(call.failureText() ?: "")
        }
    }

    fun resetLink(link: LinkSummary) {
        openMenu = null
        scope.launch {
            when (val call = backend.resetLink(link.linkId)) {
                is ShareCall.Ok -> {
                    reload()
                    host.showSnackbar("Link reset. The old address stopped working")
                }
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    /** Revoke at once, with Undo (as the share dialog); the link moves to Revoked. */
    fun revokeLink(link: LinkSummary) {
        openMenu = null
        scope.launch {
            when (val call = backend.revokeLink(link.linkId)) {
                is ShareCall.Ok -> {
                    reload()
                    if (host.showSnackbar("Link revoked", "Undo")) {
                        backend.restoreLink(link.linkId)
                        reload()
                    }
                }
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    fun restoreLink(link: LinkSummary) {
        scope.launch {
            when (val call = backend.restoreLink(link.linkId)) {
                is ShareCall.Ok -> {
                    reload()
                    host.showSnackbar("Link restored")
                }
                else -> host.showSnackbar(call.failureText() ?: "")
            }
        }
    }

    fun openPage(link: LinkSummary) {
        openMenu = null
        host.request(SettingsShellRequest.OpenPage(link.target.id))
    }

    fun openSharing(link: LinkSummary) {
        openMenu = null
        host.request(
            if (link.target.kind == LinkTargetKinds.PAGE) SettingsShellRequest.OpenPageSharing(link.target.id)
            else SettingsShellRequest.OpenTypeSharing(link.target.id, link.targetTitle ?: "Type"),
        )
    }

    /** Link settings: the share dialog's state for the link's target; the dialog opens its editor once it has loaded. */
    fun openSettings(link: LinkSummary) {
        openMenu = null
        if (!link.mayManage) return
        val page = link.target.kind == LinkTargetKinds.PAGE
        val title = link.targetTitle ?: if (page) "Untitled" else "Type"
        val dialogHost = object : ShareDialogHost {
            override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean = host.showSnackbar(message, actionLabel)

            override fun copyText(text: String) = host.copyText(text)

            override fun viewAs(view: ViewAsSession) {}
        }
        val state = ShareDialogState(
            backend = backend,
            page = SharedPageInfo(pageId = link.target.id, title = title, path = if (page) workspaceName else "Type"),
            host = dialogHost,
            scope = scope,
            titleOf = { null },
            serverName = serverName,
            typeId = link.target.id.takeIf { !page },
        )
        if (link.target.kind == LinkTargetKinds.TYPE_TEMPLATE) state.typeChoice = TypeShareChoice.Template
        settingsLink = link
        settings = state
        state.load()
    }

    /** Back, Done or a revoke in the editor: the dialog closes and the list reloads. */
    fun closeSettings() {
        settings = null
        settingsLink = null
        scope.launch { reload() }
    }

    /** The ⋮ items of [link] here (§1.7 "Row menus"; read-only links: Open page, Open sharing and Revoke). */
    internal fun moreActions(link: LinkSummary): List<LinkMoreAction> {
        val page = link.target.kind == LinkTargetKinds.PAGE
        val working = link.status == LinkStatuses.ACTIVE
        val sharingOf = "Open sharing of ${link.targetTitle ?: if (page) "the page" else "the type"}"
        return listOfNotNull(
            LinkMoreAction("Link settings", { openSettings(link) }, testTag = "workspace-link-menu-settings").takeIf { link.mayManage },
            LinkMoreAction("Copy link", { copyLink(link) }).takeIf { working && link.mayManage },
            LinkMoreAction("Open page", { openPage(link) }, testTag = "workspace-link-open-page").takeIf { page && link.targetTitle != null },
            LinkMoreAction(sharingOf, { openSharing(link) }).takeIf { link.targetTitle != null },
            LinkMoreAction("Reset link", { resetLink(link) }, supportingText = RESET_LINK_SUPPORT).takeIf { working && link.mayManage },
            LinkMoreAction("Revoke", { revokeLink(link) }, danger = true, testTag = "workspace-link-revoke"),
        )
    }
}
