package io.hiki.server.admin

import io.hiki.core.publish.AddressStates
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.copyRow
import io.hiki.server.admin.AdminKit.csrf
import io.hiki.server.admin.AdminKit.dialog
import io.hiki.server.admin.AdminKit.dialogActions
import io.hiki.server.admin.AdminKit.empty
import io.hiki.server.admin.AdminKit.field
import io.hiki.server.admin.AdminKit.hidden
import io.hiki.server.admin.AdminKit.hint
import io.hiki.server.admin.AdminKit.icon
import io.hiki.server.admin.AdminKit.iconLead
import io.hiki.server.admin.AdminKit.linkButton
import io.hiki.server.admin.AdminKit.list
import io.hiki.server.admin.AdminKit.pageHead
import io.hiki.server.admin.AdminKit.plain
import io.hiki.server.admin.AdminKit.row
import io.hiki.server.admin.AdminKit.section
import io.hiki.server.admin.AdminKit.submit
import io.hiki.server.admin.AdminKit.tag
import io.hiki.server.publish.AddressDns
import io.hiki.server.publish.AddressService
import io.hiki.server.publish.HttpsStates
import io.hiki.server.publish.PublishAddress
import kotlin.time.Instant

/**
 * The admin account's **Publishing › Addresses** (docs/publish.md §11.3, reference `Protiki/publish/publish-addresses.html`
 * "/admin · Addresses"): hosts where published sites can live besides `<host>/p/`. The admin adds a host (DNS-checked:
 * Checking DNS → Ready or DNS doesn't point here, with the records to create), checks again, and removes one (its sites
 * go offline, listed by URL). The admin sees the workspace an address is granted to by name and its sites by URL, never
 * titles or content; granting is the organization's Owners' and Admins'.
 */
internal object AdminAddresses {
    const val PATH = "/admin/addresses"

    private fun stateTag(address: PublishAddress): Html = when {
        address.warningSince != null -> tag("DNS changed", "w", "warning")
        address.ready && address.httpsState == HttpsStates.PENDING -> tag("Getting certificate")
        address.httpsProblem -> tag("No HTTPS", "w", "warning")
        address.state == AddressStates.READY -> tag("Ready", "ok")
        address.state == AddressStates.WRONG -> tag("DNS doesn’t point here", "w")
        else -> tag("Checking DNS")
    }

    private fun stateIcon(address: PublishAddress): String = when {
        address.warningSince != null -> "warning"
        address.ready && address.httpsState == HttpsStates.PENDING -> "hourglass_top"
        address.httpsProblem -> "warning"
        address.state == AddressStates.READY -> "check_circle"
        address.state == AddressStates.WRONG -> "dns"
        else -> "hourglass_top"
    }

    /** The list row's HTTPS part, null when HTTPS wasn't checked. */
    private fun httpsSummary(address: PublishAddress): String? {
        if (!address.ready) return null
        address.httpsFailingSince?.let { return "HTTPS failing since ${AdminGuests.day(Instant.fromEpochMilliseconds(it))}" }
        return when (address.httpsState) {
            HttpsStates.OK -> "HTTPS works"
            HttpsStates.PENDING -> "getting its certificate"
            HttpsStates.MISSING -> "HTTPS isn’t set up on this server"
            HttpsStates.UNREACHABLE -> "HTTPS can’t be reached"
            HttpsStates.ELSEWHERE -> "HTTPS reaches another server"
            else -> null
        }
    }

    /** The dialog (title, body) of a Ready address whose HTTPS doesn't work (yet), or null. The admin's only (§11.3). */
    private fun httpsProblem(address: PublishAddress, organizationName: String): Pair<String, String>? {
        val host = address.host
        val since = address.httpsFailingSince?.let { "HTTPS stopped working on ${AdminGuests.day(Instant.fromEpochMilliseconds(it))}. " }.orEmpty()
        val grantNote = "$organizationName’s Owners and Admins can grant it already, but its sites only work once HTTPS does."
        return when (address.httpsState) {
            HttpsStates.PENDING -> "$host is getting its certificate" to
                "It points to this server. Caddy is fetching its certificate now. Check again in a minute. If this stays, look at Caddy’s log."
            HttpsStates.MISSING -> "HTTPS isn’t set up on this server" to
                "$since$host points to this server, but visitors would get a certificate error. Turn on the on-demand TLS block in the Caddyfile (deploy.md §4) and reload Caddy. Then check again. $grantNote"
            HttpsStates.UNREACHABLE -> "Hiki can’t reach $host over HTTPS" to
                "$since$host points to this server, but Hiki can’t connect to it on port 443. Check the firewall, and that Hiki may connect to the server’s own public address (deploy.md §3). Then check again. $grantNote"
            HttpsStates.ELSEWHERE -> "HTTPS reaches another server" to
                "$since$host points to this server, but its HTTPS answer didn’t come from this Hiki. Check the reverse proxy for that host (deploy.md §4). Then check again. $grantNote"
            else -> null
        }
    }

    /** "It resolves to 198.51.100.9. This server is at 192.0.2.80. …" for a host that resolves, but elsewhere (§11.3). */
    private fun resolvesElsewhere(lookup: AddressDns.Lookup): String {
        val resolved = "It resolves to ${lookup.hostAddresses.joinToString(", ")}."
        val expected = if (lookup.expected.isEmpty()) {
            "Hiki can’t find this server’s own addresses."
        } else {
            "This server is at ${lookup.expected.joinToString(", ")}."
        }
        return "$resolved $expected If traffic goes through a proxy (like Cloudflare), or the server has other public IPs, add them to HIKI_PUBLIC_ADDRESSES in the server’s settings and restart Hiki (deploy.md §4)."
    }

    fun page(context: AdminPages.Context, views: List<AddressService.AdminView>, organizationName: String): Html = html {
        pageHead(
            "Addresses",
            plain("Hosts where published sites can live besides ${context.host}/p/. You add them; $organizationName’s Owners and Admins grant each one to a workspace."),
            linkButton("$PATH?dialog=add", "Add address", "filled", iconName = "add", dialog = true),
        )
        for (view in views.filter { it.address.warningSince != null }) {
            element("div", "class" to "banner warn") {
                icon("warning")
                element("span") {
                    text("${view.address.host} stopped pointing to this server on ${AdminGuests.day(Instant.fromEpochMilliseconds(view.address.warningSince!!))}. Hiki keeps serving it while its certificate works.")
                }
                append(linkButton("$PATH?dialog=result&id=${view.address.id}", "Review", "text", dialog = true))
            }
        }
        for (view in views.filter { it.address.warningSince == null && it.address.httpsProblem && it.address.httpsState != HttpsStates.PENDING }) {
            element("div", "class" to "banner warn") {
                icon("warning")
                element("span") {
                    text(
                        if (view.address.httpsState == HttpsStates.MISSING) {
                            "HTTPS isn’t set up on this server, so visitors to ${view.address.host} get a certificate error."
                        } else {
                            "HTTPS doesn’t work for ${view.address.host}, so visitors can’t open its sites."
                        },
                    )
                }
                append(linkButton("$PATH?dialog=result&id=${view.address.id}", "Review", "text", dialog = true))
            }
        }
        section("Addresses") {
            if (views.isEmpty()) {
                empty("No addresses yet. Sites are published at ${context.host}/p/ until you add one.")
            } else {
                list {
                    for (view in views) {
                        val address = view.address
                        val parts = ArrayList<String>()
                        parts += view.workspaceName?.let { "Granted to $it" } ?: "Not granted"
                        parts += "${view.siteUrls.size} site${if (view.siteUrls.size == 1) "" else "s"}"
                        httpsSummary(address)?.let { parts += it }
                        address.checkedAt?.let { parts += "checked ${AdminTimes.ago(Instant.fromEpochMilliseconds(it), context.now)}" }
                        row(
                            headline = html {
                                element("span", "class" to "mono") { text(address.host) }
                                append(stateTag(address))
                            },
                            support = plain(parts.joinToString(" · ")),
                            lead = iconLead(stateIcon(address)),
                            trail = html {
                                append(linkButton("$PATH?dialog=result&id=${address.id}", if (address.ready && address.warningSince == null && !address.httpsProblem) "Details" else "Check again", "text", dialog = true))
                                append(linkButton("$PATH?dialog=remove&id=${address.id}", "Remove", "text", dialog = true))
                            },
                            trailingActions = 2,
                        )
                    }
                }
            }
            hint("Hiki checks every address’s DNS and HTTPS daily.")
        }
    }

    /** Add address: the host field (with [error] after a refused post). */
    fun addDialog(token: String, value: String?, error: String?): Html = html {
        dialog("Add address", PATH, body = plain("Only the host. The workspace it’s granted to puts its sites at paths below it.")) {
            element("form", "method" to "post", "action" to PATH, "data-dialog-form" to true) {
                csrf(token)
                field("Host", "host", value, placeholder = "docs.example.com", error = error, required = true, autofocus = true, maxLength = 253)
                dialogActions(PATH) { submit("Add") }
            }
        }
    }

    /**
     * After adding or "Check again": Ready ("It points to this server", with what the HTTPS check found) or the records
     * to create (a CNAME for a subdomain, A/AAAA for a bare domain), with Check again. A host that resolves, but
     * elsewhere, names its addresses and this server's ([lookup], §11.3).
     */
    fun resultDialog(
        token: String,
        address: PublishAddress,
        records: List<Triple<String, String, String>>,
        organizationName: String,
        lookup: AddressDns.Lookup,
    ): Html = html {
        val checkAction = "$PATH/${address.id}/check"
        val problem = if (address.ready && address.warningSince == null) httpsProblem(address, organizationName) else null
        if (problem != null) {
            val (problemTitle, problemBody) = problem
            dialog(problemTitle, PATH, if (address.httpsState == HttpsStates.PENDING) "hourglass_top" else "warning", body = plain(problemBody)) {
                element("form", "method" to "post", "action" to checkAction, "data-dialog-form" to true) {
                    csrf(token)
                    dialogActions(PATH, cancelLabel = "Close") { submit("Check again") }
                }
            }
            return@html
        }
        if (address.ready && address.warningSince == null) {
            val httpsLine = if (address.httpsState == HttpsStates.OK) {
                "It points to this server, and HTTPS works."
            } else {
                "It points to this server. Its sites get HTTPS once on-demand TLS is on in the Caddyfile (deploy.md §4)."
            }
            dialog("${address.host} is ready", PATH, "check_circle", body = plain("$httpsLine $organizationName’s Owners and Admins can now grant it to a workspace.")) {
                element("form", "method" to "post", "action" to checkAction, "data-dialog-form" to true) {
                    csrf(token)
                    dialogActions(PATH, cancelLabel = "Done") { submit("Check again") }
                }
            }
            return@html
        }
        val title = if (address.ready) "${address.host} stopped pointing here" else "Point ${address.host} here"
        val elsewhere = lookup.hostAddresses.isNotEmpty() && !lookup.pointsHere
        val recordWord = if (records.size == 1) "this record" else "these records"
        val body = when {
            address.ready && elsewhere -> "Hiki keeps serving it while its certificate works. ${resolvesElsewhere(lookup)} Otherwise put the record back at the DNS provider. Then check again."
            address.ready -> "Hiki keeps serving it while its certificate works. Put the record back at the DNS provider, then check again."
            elsewhere -> "It doesn’t point to this server. ${resolvesElsewhere(lookup)} Otherwise create $recordWord at the DNS provider. Then check again."
            else -> "It doesn’t point to this server yet. Create $recordWord at the DNS provider, then check again. DNS changes can take a while."
        }
        dialog(title, PATH, "dns", body = plain(body), wide = true) {
            list {
                for ((type, name, value) in records) {
                    row(headline = html { element("span", "class" to "mono") { text("$type  $name") } }, support = html { copyRow(value) }, lead = iconLead("dns"))
                }
            }
            element("form", "method" to "post", "action" to checkAction, "data-dialog-form" to true) {
                csrf(token)
                dialogActions(PATH, cancelLabel = "Close") { submit("Check again") }
            }
        }
    }

    /** Remove: "n sites go offline. They aren't deleted." with the sites by URL (§11.3, §11.6). */
    fun removeDialog(token: String, address: PublishAddress, siteUrls: List<String>): Html = html {
        val count = siteUrls.size
        val body = if (count == 0) {
            "Nothing is published there. Hiki stops serving it at once."
        } else {
            "${if (count == 1) "1 site goes" else "$count sites go"} offline. They aren’t deleted. Hiki stops serving ${address.host} at once, and nothing forwards from it."
        }
        dialog("Remove ${address.host}?", PATH, "delete", body = plain(body), wide = count > 0) {
            if (count > 0) {
                list {
                    for (url in siteUrls) row(headline = html { element("span", "class" to "mono") { text(url) } }, support = plain("Goes offline"), lead = iconLead("public_off"))
                }
            }
            element("form", "method" to "post", "action" to "$PATH/${address.id}/remove", "data-dialog-form" to true) {
                csrf(token)
                dialogActions(PATH) { submit("Remove address", danger = true) }
            }
        }
    }

    /**
     * `?dialog=switch`: the app's "Manage addresses" opened in a browser signed in as the admin account, which doesn't
     * grant addresses (§11.1). Switch account signs it out (the account menu's form, `POST /admin/logout` with `next`),
     * and the sign-in card continues to the organization's Settings › Addresses once an Owner or Admin signs in.
     */
    fun switchDialog(token: String, organizationName: String): Html = html {
        dialog(
            "Sign in as an Owner or Admin",
            PATH,
            "switch_account",
            body = plain(
                "You’re signed in as the server admin. $organizationName’s Owners and Admins grant addresses to workspaces, " +
                    "in its Settings › Addresses. Switch account to continue there.",
            ),
        ) {
            element("form", "method" to "post", "action" to io.hiki.server.accounts.AdminAccountPaths.LOGOUT) {
                csrf(token)
                hidden("next", AdminOrgAddressPages.BASE)
                dialogActions(PATH, cancelLabel = "Stay here") { submit("Switch account") }
            }
        }
    }
}
