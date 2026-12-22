package io.hiki.server.admin

import io.hiki.server.accounts.Html
import io.hiki.server.accounts.HtmlBuilder
import io.hiki.server.accounts.classes
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.icon

/**
 * A page of the admin account's sections (ui-admin-merged.md §1; reference `SERVER_NAV`), in the sidebar's order, with
 * its URL [slug] under `/admin/`.
 */
internal enum class Area(val slug: String, val label: String, val iconName: String, val group: String?) {
    Overview("overview", "Overview", "space_dashboard", null),
    Users("users", "Accounts", "manage_accounts", "Accounts"),
    Owners("owners", "Owners", "workspace_premium", "Accounts"),
    Invites("invites", "Sign-up & invites", "person_add", "Accounts"),
    Sessions("sessions", "Sessions", "devices", "Accounts"),
    Backups("backups", "Backups", "backup", "Data"),
    Storage("storage", "Storage", "hard_drive", "Data"),
    Security("security", "Sign-in & 2FA", "shield_lock", "Security"),
    Audit("audit", "Audit log", "receipt_long", "Security"),
    Logs("logs", "Server logs", "terminal", "Security"),

    /** docs/publish.md §11.3: custom addresses for published sites (hosts and their DNS; no content). */
    Addresses("addresses", "Addresses", "language", "Publishing"),
    /** docs/scheduler.md §4.3: the runner and the system jobs, no content. */
    Jobs("jobs", "Scheduled jobs", "schedule", "Server"),
    About("about", "About this server", "info", "Server"),
    ;

    val path: String get() = "/admin/$slug"

    companion object {
        fun bySlug(slug: String): Area? = entries.firstOrNull { it.slug == slug }
    }
}

/**
 * A page of the organization's Owners and Admins (ui-admin-merged.md §2–§3; reference `ORG_NAV` with the approved
 * variant A: People as one page), under the same `/admin/[slug]` paths as the admin account's: the viewer decides which.
 */
internal enum class OrgArea(val slug: String, val label: String, val iconName: String, val group: String?) {
    Overview("overview", "Overview", "space_dashboard", null),
    People("people", "People", "group", "People"),

    /** M8.7 GR-M5 (ui-groups.md §3): organization and workspace groups, invite links. */
    Groups("groups", "Groups", "groups", "People"),
    InviteLinks("invite-links", "Invite links", "add_link", "People"),
    Workspaces("workspaces", "Workspaces", "workspaces", "Content"),
    Links("links", "Share links", "link", "Content"),
    Explorer("access", "Who has access", "manage_search", "Access"),
    Agents("agents", "Agents", "smart_toy", "Access"),
    Settings("settings", "Settings", "tune", "Organization"),

    /** docs/scheduler.md §4.3: the daily checks' findings and settings. */
    Checks("checks", "Checks", "fact_check", "Organization"),
    Audit("audit", "Audit log", "receipt_long", "Organization"),
    ;

    val path: String get() = "/admin/$slug"

    companion object {
        fun bySlug(slug: String): OrgArea? = entries.firstOrNull { it.slug == slug }

        /**
         * Where a path of the old organization scope (`/admin/o/{orgId}/[rest]`, before M9.7) lives now: Members, Guests
         * and Blocked are People's chips. Null for a [rest] that isn't a plain path of slugs and ids.
         */
        fun movedPath(rest: List<String>): String? {
            if (rest.any { segment -> segment.isEmpty() || segment.length > 64 || !segment.all { it.isLetterOrDigit() || it == '-' } }) return null
            val first = rest.firstOrNull() ?: return "/admin"
            val people = mapOf("members" to "members", "guests" to "guests", "blocked" to "blocked")[first]
            if (people != null && rest.size == 1) return "${People.path}?filter=$people"
            return "/admin/" + rest.joinToString("/")
        }
    }
}

/** The organization page being shown: its area, and the frame's identity (the server's name, the viewer's role). */
internal class OrgNav(val name: String, val roleLabel: String, val area: OrgArea)

/** What the frame shows on every page: the server's identity, the footer and the sidebar's badges. */
internal class FrameInfo(
    val serverName: String,
    val host: String,
    val version: String,
    val iconUrl: String?,
    val csrf: String,
    /** Areas with a trailing badge: `error` (to act on) or `soft` (a warning), and its text. */
    val badges: Map<Area, Pair<String, String>>,
    /** The signed-in account: the sidebar's account row at the bottom, like the app's. */
    val account: FrameAccount,
    /** Where Sign out and Switch account post ([AdminDirectory.signOutPath]). */
    val signOutPath: String = "/logout",
)

/** The signed-in account the sidebar's account row shows (the app's footer user row). */
internal class FrameAccount(val displayName: String, val username: String, val isAdminAccount: Boolean) {
    val name: String get() = displayName.ifBlank { username }
}

/** A whole admin page: the frame, the [area] selected in the sidebar, the pane [content], optional [overlay] (a dialog). */
internal class AdminDocument(
    val title: String,
    val area: Area,
    val content: Html,
    val overlay: Html? = null,
    val snackbar: Html? = null,
    /** False only for `/admin` itself: on a narrow window it shows the list first (ui-admin.md "Narrow windows"). */
    val showPane: Boolean = true,
    /** Reload the page every [refreshMillis] (a running backup; the script does it, never while a dialog is open). */
    val refreshMillis: Int? = null,
    /** A page of the organization's Owners and Admins: their sidebar and identity replace the admin account's. */
    val organization: OrgNav? = null,
)

internal object AdminFrame {
    fun render(frame: FrameInfo, document: AdminDocument): String = html {
        append(Html.trusted("<!doctype html>"))
        element("html", "lang" to "en") {
            element("head") {
                void("meta", "charset" to "utf-8")
                void("meta", "name" to "viewport", "content" to "width=device-width,initial-scale=1")
                void("meta", "name" to "referrer", "content" to "same-origin")
                element("title") { text("${document.title} · ${frame.serverName} administration") }
                void("link", "rel" to "stylesheet", "href" to AdminAssets.stylesheet.path)
                element("script", "src" to AdminAssets.script.path, "integrity" to AdminAssets.scriptIntegrity, "defer" to true)
            }
            element(
                "body", "class" to if (document.showPane) "show-pane" else null, "data-refresh-ms" to document.refreshMillis,
                "data-area" to (document.organization?.area?.slug ?: document.area.slug),
            ) {
                element("div", "class" to "app") {
                    rail(frame, document.area, document.organization)
                    element("main", "class" to "pane", "aria-live" to "polite") {
                        element("div", "class" to "pane-scroll", "id" to "paneScroll") {
                            element("div", "class" to "page", "id" to "page") { append(document.content) }
                        }
                    }
                }
                if (document.overlay != null) append(document.overlay)
                if (document.snackbar != null) append(document.snackbar)
            }
        }
    }.markup

    private fun HtmlBuilder.rail(frame: FrameInfo, current: Area, organization: OrgNav?) {
        element("nav", "class" to "rail", "aria-label" to "Administration areas") {
            element("div", "class" to "rail-top") { identity(frame, organization) }
            element("label", "class" to "rail-search") {
                icon("search")
                // Filtering is the script's (live, Enter opens the first match, Ctrl+F focuses it).
                void("input", "id" to "navSearch", "type" to "text", "placeholder" to "Search settings", "autocomplete" to "off", "aria-label" to "Search settings")
            }
            element("div", "class" to "rail-scroll", "id" to "nav") {
                if (organization != null) {
                    organizationAreas(organization)
                    element("div", "class" to "nav-empty", "id" to "navEmpty", "hidden" to true) { text("No settings match.") }
                    return@element
                }
                val groups = Area.entries.groupBy { it.group }
                for ((group, areas) in groups) {
                    element("div", "class" to "group", "data-group" to (group ?: "")) {
                        if (group != null) element("div", "class" to "group-label") { text(group) } else element("div", "class" to "group-gap")
                        element("div", "class" to "clist") {
                            for (area in areas) {
                                val selected = area == current
                                element(
                                    "a", "class" to "citem state", "href" to area.path, "aria-current" to if (selected) "page" else null,
                                    "data-label" to area.label, "data-group" to (group ?: ""),
                                ) {
                                    icon(area.iconName, "off")
                                    icon(area.iconName, "on", variant = "fill")
                                    element("span", "class" to "label") { text(area.label) }
                                    frame.badges[area]?.let { (tone, label) ->
                                        element("span", "class" to classes("badge", if (tone == "soft") "soft" else null)) { text(label) }
                                    }
                                }
                            }
                        }
                    }
                }
                element("div", "class" to "nav-empty", "id" to "navEmpty", "hidden" to true) { text("No settings match.") }
            }
            element("div", "class" to "rail-foot") {
                // The server and its version, above the account row (the roadmap's "version above it").
                element("div", "class" to "rail-version") {
                    icon("dns", "s18")
                    element("span", "class" to "grow") { text("${frame.host} · ${frame.version}") }
                }
                accountRow(frame)
            }
        }
    }

    /**
     * The signed-in account at the bottom of the sidebar, as the app's footer user row (ui-sidebar.md §5): a 56 dp fully
     * round row, the 40 dp avatar (the initial on `primaryContainer`; the admin account's `admin_panel_settings` on
     * `secondaryContainer`, like the app's icon avatars), the name over the server, `unfold_more`. It opens the account
     * menu: Go to Hiki; Switch account ("Signed in as @<username>") (signs this account out, then the sign-in card for
     * `/admin`), Sign out.
     */
    private fun HtmlBuilder.accountRow(frame: FrameInfo) {
        val account = frame.account
        val summary = html {
            element("span", "class" to classes("user-avatar", if (account.isAdminAccount) "icon-avatar" else null)) {
                if (account.isAdminAccount) icon("admin_panel_settings") else element("b") { text(AdminKit.initials(account.name).take(1)) }
            }
            element("span", "class" to "user-text") {
                element("span", "class" to "user-name") { text(account.name) }
                element("span", "class" to "user-sub") { text(frame.serverName) }
            }
            icon("unfold_more", "user-more")
        }
        AdminKit.run {
            menu(
                frame.csrf, summary, "user-row state", "${account.name}, ${frame.serverName}. Account menu",
                listOf(
                    listOf(AdminKit.MenuItem("Go to Hiki", "home", href = "/")),
                    listOf(
                        AdminKit.MenuItem("Switch account", "switch_account", sub = "Signed in as @${account.username}", post = frame.signOutPath, fields = mapOf("next" to "/admin")),
                        AdminKit.MenuItem("Sign out", "logout", post = frame.signOutPath),
                    ),
                ),
                anchorClass = "account-anchor",
            )
        }
    }

    /** The Owners' and Admins' sidebar (the reference's `ORG_NAV`): Overview; People; Content; Access; Organization. */
    private fun HtmlBuilder.organizationAreas(organization: OrgNav) {
        for ((group, areas) in OrgArea.entries.groupBy { it.group }) {
            element("div", "class" to "group", "data-group" to (group ?: "")) {
                if (group != null) element("div", "class" to "group-label") { text(group) } else element("div", "class" to "group-gap")
                element("div", "class" to "clist") {
                    for (area in areas) {
                        element(
                            "a", "class" to "citem state", "href" to area.path,
                            "aria-current" to if (area == organization.area) "page" else null,
                            "data-label" to area.label, "data-group" to (group ?: ""),
                        ) {
                            icon(area.iconName, "off")
                            icon(area.iconName, "on", variant = "fill")
                            element("span", "class" to "label") { text(area.label) }
                        }
                    }
                }
            }
        }
    }

    /**
     * The sidebar's identity (56 dp; ui-admin-merged.md: no scope switcher). The admin account: the
     * `admin_panel_settings` avatar on `primaryContainer`, "Server administration" and the server's name (the username is
     * the account row's). An Owner
     * or Admin: the server's image or initials on `tertiaryContainer`, its name and "Organization · <role>".
     */
    private fun HtmlBuilder.identity(frame: FrameInfo, organization: OrgNav?) {
        element("div", "class" to "scope-id") {
            if (organization == null) {
                element("div", "class" to "scope-avatar") { icon("admin_panel_settings", "s24") }
                element("div", "class" to "scope-text") {
                    element("div", "class" to "scope-name") { text("Server administration") }
                    element("div", "class" to "scope-sub") { text(frame.serverName) }
                }
            } else {
                element("div", "class" to "scope-avatar org") {
                    if (frame.iconUrl != null) void("img", "src" to frame.iconUrl, "alt" to "") else element("b") { text(AdminKit.initials(frame.serverName)) }
                }
                element("div", "class" to "scope-text") {
                    element("div", "class" to "scope-name") { text(frame.serverName) }
                    element("div", "class" to "scope-sub") { text("Organization · ${organization.roleLabel}") }
                }
            }
        }
    }
}
