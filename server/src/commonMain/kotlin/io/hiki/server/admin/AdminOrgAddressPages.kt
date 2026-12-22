package io.hiki.server.admin

import io.hiki.core.publish.AddressSiteWire
import io.hiki.core.publish.AddressStates
import io.hiki.core.publish.GrantableWorkspaceWire
import io.hiki.core.publish.OrgAddressWire
import io.hiki.core.publish.OrgAddressesResponse
import io.hiki.core.publish.PublicationStatuses
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.HtmlBuilder
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.choice
import io.hiki.server.admin.AdminKit.csrf
import io.hiki.server.admin.AdminKit.dialog
import io.hiki.server.admin.AdminKit.dialogActions
import io.hiki.server.admin.AdminKit.empty
import io.hiki.server.admin.AdminKit.hidden
import io.hiki.server.admin.AdminKit.hint
import io.hiki.server.admin.AdminKit.iconLead
import io.hiki.server.admin.AdminKit.linkButton
import io.hiki.server.admin.AdminKit.list
import io.hiki.server.admin.AdminKit.pageHead
import io.hiki.server.admin.AdminKit.plain
import io.hiki.server.admin.AdminKit.row
import io.hiki.server.admin.AdminKit.section
import io.hiki.server.admin.AdminKit.submit
import io.hiki.server.admin.AdminKit.tag
import io.hiki.server.admin.AdminKit.txt
import io.hiki.server.accounts.respondSeeOther
import io.hiki.server.publish.AddressService
import io.ktor.http.Parameters
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlin.time.Instant

/**
 * The organization's **Settings › Publishing › Addresses** (docs/publish.md §11.4, reference
 * `Protiki/publish/publish-addresses.html`, screen "Organization · Publishing"), for its Owners and Admins: below "Allow
 * publishing", `<host>/p/` (every workspace, always) and each address with its one workspace; a Ready address opens its
 * grant page (grant, change, withdraw; the sites on it). Losing an address takes its sites offline, so Change and
 * Withdraw confirm first, listing them.
 */
internal object AdminOrgAddressPages {
    /** The grant pages' base and, on its own, the entry "Manage addresses" in the app opens ([AdminOrgAddressHandler]). */
    const val BASE = io.hiki.core.publish.PublishApi.ORGANIZATION_ADDRESSES_PATH

    /** The Addresses group's anchor on the organization's Settings page. */
    const val SETTINGS_ANCHOR = "addresses"

    /** Settings, scrolled to the Addresses group. */
    val settingsGroupPath: String get() = "${OrgArea.Settings.path}#$SETTINGS_ANCHOR"

    fun pathOf(addressId: String): String = "$BASE/$addressId"

    private fun siteSupport(site: AddressSiteWire, now: Instant): String = when {
        site.status != PublicationStatuses.LIVE -> "Unpublished"
        site.liveVersionLabel != null && site.publishedAt != null ->
            "Version ${site.liveVersionLabel} · published ${AdminTimes.moment(Instant.fromEpochMilliseconds(site.publishedAt!!), now)}"
        else -> "Published"
    }

    private fun stateLabel(address: OrgAddressWire): String = when (address.state) {
        AddressStates.WRONG -> "DNS doesn’t point here"
        else -> "Checking DNS"
    }

    /**
     * The Addresses group of the Settings page (below "Allow publishing"), anchored `#addresses`; [defaultAddress] is the
     * default address as the app names it (`hronopik.de/p/`, `localhost:18760/p/`).
     */
    fun settingsGroup(view: OrgAddressesResponse, defaultAddress: String, mayAdd: Boolean): Html = html {
        section("Addresses", note = "Where published sites can live", id = SETTINGS_ANCHOR) {
            list {
                row(
                    headline = html { element("span", "class" to "mono") { text(defaultAddress) } },
                    support = plain("Default · every workspace, always"),
                    lead = iconLead("public"),
                )
                for (address in view.addresses) {
                    if (address.state == AddressStates.READY) {
                        val support = (address.workspaceName ?: "Not granted") +
                            " · ${address.siteCount} site${if (address.siteCount == 1) "" else "s"}" +
                            (if (address.dnsWarningSince != null) " · DNS changed" else "")
                        row(
                            headline = html { element("span", "class" to "mono") { text(address.host) } },
                            support = plain(support),
                            lead = iconLead("language"),
                            href = pathOf(address.id),
                            trail = html { AdminKit.run { chevron() } },
                        )
                    } else {
                        row(
                            headline = html {
                                element("span", "class" to "mono") { text(address.host) }
                                append(tag(stateLabel(address), "w"))
                            },
                            support = plain("The server admin is setting it up"),
                            lead = iconLead("hourglass_top"),
                        )
                    }
                }
                if (mayAdd) {
                    row(
                        headline = txt("Add address"),
                        support = plain("Opens Server administration in this browser. The server admin signs in to add it."),
                        lead = iconLead("add"),
                        trail = linkButton(addAddressHref(), "Add address", "text"),
                    )
                }
            }
            if (!mayAdd) hint("The server admin adds addresses and checks their DNS. Ask them for a new one.")
        }
    }

    /** One address's grant page: Granted to (Change, Withdraw) or Grant to a workspace, and its sites. */
    fun grantPage(context: AdminOrgPages.OrgContext, address: OrgAddressWire, workspaces: List<GrantableWorkspaceWire>, choosing: Boolean): Html = html {
        val path = pathOf(address.id)
        pageHead(
            address.host, plain("Grant it to one workspace. Its publishers can then put sites at paths below it."),
            crumb = AdminKit.Crumb(OrgArea.Settings.path, "Settings"), back = OrgArea.Settings.path,
        )
        section("Granted to") {
            if (address.workspaceId != null && !choosing) {
                list {
                    row(
                        headline = txt(address.workspaceName ?: "A workspace"),
                        support = plain("${address.siteCount} site${if (address.siteCount == 1) "" else "s"} on ${address.host}"),
                        lead = iconLead("workspaces"),
                        trail = html {
                            append(linkButton("$path?change=1", "Change", "text"))
                            append(linkButton("$path?dialog=withdraw", "Withdraw", "text", dialog = true))
                        },
                        trailingActions = 2,
                    )
                }
            } else {
                picker(context, address, workspaces)
            }
        }
        section("Sites on ${address.host}") {
            if (address.sites.isEmpty()) {
                empty("Nothing published here yet. Publishers choose it in Share → Publish.")
            } else {
                list {
                    for (site in address.sites) {
                        row(
                            headline = html { element("span", "class" to "mono") { text(site.address) } },
                            support = plain(siteSupport(site, context.now)),
                            lead = iconLead("public"),
                        )
                    }
                }
            }
        }
    }

    /** The single-choice workspace picker (personal workspaces as "<Owner>’s workspace"); posts to the grant. */
    private fun HtmlBuilder.picker(context: AdminOrgPages.OrgContext, address: OrgAddressWire, workspaces: List<GrantableWorkspaceWire>) {
        element("form", "method" to "post", "action" to "${pathOf(address.id)}/grant") {
            csrf(context.csrf)
            element("div", "class" to "choices") {
                for (workspace in workspaces) {
                    choice(
                        "radio", "workspace", workspace.id, workspace.name, if (workspace.personal) "Personal workspace" else null,
                        checked = workspace.id == address.workspaceId,
                    )
                }
            }
            element("div", "class" to "actions") {
                if (address.workspaceId != null) element("a", "class" to "btn text", "href" to pathOf(address.id)) { text("Cancel") }
                submit(if (address.workspaceId == null) "Grant" else "Continue")
            }
        }
    }

    /** Withdraw or Change: the sites that go offline (§11.6), then "Withdraw" / "Give to <workspace>". */
    fun confirmDialog(context: AdminOrgPages.OrgContext, address: OrgAddressWire, giveTo: GrantableWorkspaceWire?): Html = html {
        val path = pathOf(address.id)
        val title = if (giveTo == null) "Withdraw ${address.host}?" else "Give ${address.host} to ${giveTo.name}?"
        val body = when {
            address.sites.isEmpty() -> "Nothing is published there."
            giveTo == null -> "${address.workspaceName ?: "The workspace"} can’t publish there any more."
            else -> "${address.workspaceName ?: "The workspace"} can’t publish there any more; ${giveTo.name} starts clean."
        }
        dialog(title, path, if (giveTo == null) "link_off" else "swap_horiz", body = plain(body), wide = address.sites.isNotEmpty()) {
            if (address.sites.isNotEmpty()) {
                list {
                    for (site in address.sites) {
                        row(
                            headline = html { element("span", "class" to "mono") { text(site.address) } },
                            support = plain(siteSupport(site, context.now) + " · goes offline"),
                            lead = iconLead("public_off"),
                        )
                    }
                }
                element("p") { text("These sites go offline. They aren’t deleted: publishers can publish them again.") }
            }
            element("form", "method" to "post", "action" to if (giveTo == null) "$path/withdraw" else "$path/grant", "data-dialog-form" to true) {
                csrf(context.csrf)
                if (giveTo != null) {
                    hidden("workspace", giveTo.id)
                    hidden("confirmed", "1")
                }
                dialogActions(path) { submit(if (giveTo == null) "Withdraw" else "Give to ${giveTo.name}", danger = true) }
            }
        }
    }

    /** `/admin/login?next=/admin/addresses?dialog=add`: the admin area's sign-in card, then the Add address dialog. */
    fun addAddressHref(): String = io.hiki.server.accounts.AdminAccountPaths.LOGIN + "?next=" + "${AdminAddresses.PATH}?dialog=add".encodeURLParameter()
}

/**
 * The grant pages' requests (docs/publish.md §11.4): `GET /admin/publishing/addresses/{addressId}` and its two forms,
 * for the organization's Owners and Admins ([AdminOrgHandler.subPage] / [AdminOrgHandler.form]: 404 for anyone else).
 * Only Ready addresses have a grant page; Change confirms first when sites would go offline, Withdraw always.
 */
internal class AdminOrgAddressHandler(private val handler: AdminOrgHandler) {
    private val addresses: AddressService? get() = handler.panel.addresses

    fun Route.addressGrantRoutes() {
        get(AdminOrgAddressPages.BASE) { entry(call) }
        get("${AdminOrgAddressPages.BASE}/{addressId}") { handler.subPage(call) { caller -> page(call, caller) } }
        post("${AdminOrgAddressPages.BASE}/{addressId}/grant") { handler.form(call) { caller, parameters -> grant(call, caller, parameters) } }
        post("${AdminOrgAddressPages.BASE}/{addressId}/withdraw") { handler.form(call) { caller, _ -> withdraw(call, caller) } }
    }

    /** The Settings page's Addresses group, or null on a server without the addresses' service. */
    suspend fun settingsGroup(caller: AdminOrgHandler.Caller): Html? {
        val service = addresses ?: return null
        val view = service.orgView(caller.context.organization.id, caller.context.isOwner)
        // "Owners who are also server admins": the Owner whose server role moved to the admin account (M9.7).
        val mayAdd = caller.context.isOwner && handler.panel.directory.ranTheServerBefore(caller.session.userId)
        return AdminOrgAddressPages.settingsGroup(view, service.defaultAddressLabel, mayAdd)
    }

    private suspend fun readyAddress(caller: AdminOrgHandler.Caller, addressId: String?): Pair<OrgAddressWire, List<GrantableWorkspaceWire>>? {
        val service = addresses ?: return null
        val view = service.orgView(caller.context.organization.id, caller.context.isOwner)
        val address = view.addresses.firstOrNull { it.id == addressId && it.state == AddressStates.READY } ?: return null
        return address to view.workspaces
    }

    private suspend fun notFound(call: ApplicationCall) = with(handler) { call.notFound() }

    /**
     * `GET /admin/publishing/addresses`, what the app's "Manage addresses" opens: an Owner or Admin lands on Settings at
     * the Addresses group. The admin account (granting isn't its job) gets Switch account on its own Addresses page,
     * which signs it out and comes back here once an Owner or Admin signs in; a signed-out browser gets the sign-in card
     * first, then comes back here. Anyone else: 404, as the organization's other pages.
     */
    private suspend fun entry(call: ApplicationCall) {
        val session = handler.panel.security.browserSession(call)
            ?: return call.respondSeeOther(io.hiki.server.accounts.AdminAccountPaths.LOGIN + "?next=" + AdminOrgAddressPages.BASE.encodeURLParameter())
        when (val viewer = handler.panel.directory.viewerOf(session)) {
            is AdminViewer.OrganizationAdmin -> call.respondSeeOther(AdminOrgAddressPages.settingsGroupPath)
            // A person still holding the server role (no admin account yet) can't switch away from it: their Addresses page.
            is AdminViewer.AdminAccount -> call.respondSeeOther(if (viewer.transitional) AdminAddresses.PATH else "${AdminAddresses.PATH}?dialog=switch")
            null -> notFound(call)
        }
    }

    private suspend fun page(call: ApplicationCall, caller: AdminOrgHandler.Caller) {
        val (address, workspaces) = readyAddress(caller, call.parameters["addressId"]) ?: return notFound(call)
        val query = call.request.queryParameters
        val dialog = when (query["dialog"]) {
            "withdraw" -> if (address.workspaceId != null) AdminOrgAddressPages.confirmDialog(caller.context, address, null) else null
            "change" -> workspaces.firstOrNull { it.id == query["workspace"] && it.id != address.workspaceId }
                ?.let { AdminOrgAddressPages.confirmDialog(caller.context, address, it) }
            else -> null
        }
        val offlineCount = query["n"]?.toIntOrNull() ?: 0
        val wentOffline = if (offlineCount == 0) "" else " $offlineCount site${if (offlineCount == 1) "" else "s"} went offline."
        val message = when (query["m"]) {
            "granted" -> "Granted. Its publishers can choose ${address.host} now."
            "withdrawn" -> "Withdrawn.$wentOffline"
            "moved" -> "Given to ${address.workspaceName}.$wentOffline"
            else -> null
        }
        val snackbar = message?.let { text -> html { element("div", "class" to "snack", "role" to "status", "data-snack" to true) { element("span") { text(text) } } } }
        val content = AdminOrgAddressPages.grantPage(caller.context, address, workspaces, choosing = query["change"] == "1")
        handler.renderOrgContent(call, caller, OrgArea.Settings, address.host, content, dialog, snackbar)
    }

    private suspend fun grant(call: ApplicationCall, caller: AdminOrgHandler.Caller, parameters: Parameters) {
        val service = addresses ?: return notFound(call)
        val (address, workspaces) = readyAddress(caller, call.parameters["addressId"]) ?: return notFound(call)
        val path = AdminOrgAddressPages.pathOf(address.id)
        val target = workspaces.firstOrNull { it.id == parameters["workspace"] }
            ?: return call.respondSeeOther(if (address.workspaceId == null) path else "$path?change=1")
        if (target.id == address.workspaceId) return call.respondSeeOther(path)
        // Handing over takes the sites offline (§11.6): confirm first, listing them.
        if (address.workspaceId != null && address.sites.isNotEmpty() && parameters["confirmed"] != "1") {
            return call.respondSeeOther("$path?dialog=change&workspace=${target.id}")
        }
        when (val outcome = service.grant(caller.context.organization.id, address.id, target.id, caller.actor)) {
            is AddressService.GrantOutcome.Done ->
                call.respondSeeOther(if (address.workspaceId == null) "$path?m=granted" else "$path?m=moved&n=${outcome.response.offline.size}")
            else -> call.respondSeeOther(path)
        }
    }

    private suspend fun withdraw(call: ApplicationCall, caller: AdminOrgHandler.Caller) {
        val service = addresses ?: return notFound(call)
        val (address, _) = readyAddress(caller, call.parameters["addressId"]) ?: return notFound(call)
        val path = AdminOrgAddressPages.pathOf(address.id)
        when (val outcome = service.withdraw(caller.context.organization.id, address.id, caller.actor)) {
            is AddressService.GrantOutcome.Done -> call.respondSeeOther("$path?m=withdrawn&n=${outcome.response.offline.size}")
            else -> call.respondSeeOther(path)
        }
    }
}
