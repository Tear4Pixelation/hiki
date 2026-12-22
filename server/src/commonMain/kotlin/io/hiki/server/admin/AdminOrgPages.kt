package io.hiki.server.admin

import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgRole
import io.hiki.core.accounts.OrgGuestSummary
import io.hiki.core.accounts.OrgMemberSummary
import io.hiki.core.accounts.OrgWorkspaceSummary
import io.hiki.server.accounts.AuditEvent
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.HtmlBuilder
import io.hiki.server.accounts.Organization
import io.hiki.server.accounts.RegisteredWorkspace
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.actionButton
import io.hiki.server.admin.AdminKit.avatar
import io.hiki.server.admin.AdminKit.chip
import io.hiki.server.admin.AdminKit.dialog
import io.hiki.server.admin.AdminKit.dialogActions
import io.hiki.server.admin.AdminKit.empty
import io.hiki.server.admin.AdminKit.field
import io.hiki.server.admin.AdminKit.choice
import io.hiki.server.admin.AdminKit.csrf
import io.hiki.server.admin.AdminKit.hint
import io.hiki.server.admin.AdminKit.icon
import io.hiki.server.admin.AdminKit.iconLead
import io.hiki.server.admin.AdminKit.linkButton
import io.hiki.server.admin.AdminKit.list
import io.hiki.server.admin.AdminKit.menu
import io.hiki.server.admin.AdminKit.pageHead
import io.hiki.server.admin.AdminKit.plain
import io.hiki.server.admin.AdminKit.row
import io.hiki.server.admin.AdminKit.section
import io.hiki.server.admin.AdminKit.submit
import io.hiki.server.admin.AdminKit.tag
import io.hiki.server.admin.AdminKit.tile
import io.hiki.server.admin.AdminKit.txt
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * The Owners' and Admins' pages of the one admin area (ui-admin-merged.md §2–§3, reference
 * `Protiki/admin-merged/admin-merged.html` `orgPage`), server-rendered like the admin account's, for the Owners and
 * Admins of the server's one organization (accounts.md items 14, 19). They read the organization's shared workspaces
 * (A30), but these pages show no page content beyond share links' titles: names, roles, counts.
 *
 * Approximations of the mockup (no new glyphs were generated): `move_down` → `swap_horiz`, `add_box` → `add`,
 * `person_remove` → `person_off`.
 */
internal object AdminOrgPages {
    /** What the organization pages share: the organization, the caller's role, the CSRF token, now. */
    class OrgContext(val organization: Organization, val role: OrgRole?, val csrf: String, val now: Instant, val selfUserId: String) {
        val id: String get() = organization.id.value

        /** Where the forms post: the one admin area (M9.7; before, `/admin/o/{id}`). */
        val base: String get() = "/admin"
        val isOwner: Boolean get() = role == OrgRole.Owner
        fun path(area: OrgArea): String = area.path
    }

    private val ROLE_DESCRIPTIONS = listOf(
        OrgRole.Owner to "Everything, including Owners and settings",
        OrgRole.Admin to "Members, guests, groups, workspaces, links",
        OrgRole.Member to "Sees open workspaces, shares with the organization’s people",
    )

    private val ACCESS_OPTIONS = listOf(
        Triple(OrgAccess.Open, "lock_open", "Listed to all members, who can join"),
        Triple(OrgAccess.Closed, "lock", "Listed; join by invitation"),
        Triple(OrgAccess.Private, "visibility_off", "Listed only to its members"),
    )

    private fun label(role: OrgRole): String = role.name

    private fun label(access: OrgAccess): String = access.name

    // ---- Overview ----

    /** `POST`: "Got it" on the banner saying where the server pages went (a cookie for this browser, path `/admin`). */
    const val MOVED_NOTICE_DISMISS = "/admin/notices/moved/dismiss"

    /** The cookie "Got it" sets (not a secret: it only hides that banner). */
    const val MOVED_NOTICE_COOKIE = "hiki_admin_moved_seen"

    /** Numbers of the Overview tiles. */
    class OverviewNumbers(
        val members: Int,
        val guests: Int,
        val workspaces: Int,
        val publicLinks: Int = 0,
        val owners: Int = 0,
        val admins: Int = 0,
        val personalWorkspaces: Int = 0,
        val groups: Int = 0,
        val agents: Int = 0,
        val agentKeys: Int = 0,
        val links: Int = 0,
    )

    /**
     * The Overview. [serverPagesMoved]: the viewer's own account ran the server before the admin account existed
     * (ui-admin-merged.md §4), so a banner says where the server's pages went until they choose "Got it".
     */
    fun overview(context: OrgContext, numbers: OverviewNumbers, recent: List<AuditEvent>, names: Map<String, String>, serverPagesMoved: Boolean = false): Html = html {
        val organization = context.organization
        pageHead(
            organization.name,
            plain("Organization · you’re ${if (context.role == OrgRole.Owner) "an Owner" else "an Admin"}"),
            back = context.base,
        )
        if (serverPagesMoved) {
            element("div", "class" to "stack") {
                element("div", "class" to "banner info") {
                    icon("admin_panel_settings", "s24")
                    element("div", "class" to "body") {
                        text("Backups, storage, sign-up, sessions and server logs moved to the admin account. Sign in to /admin with it to reach them.")
                    }
                    append(linkButton(io.hiki.server.accounts.AdminAccountPaths.LOGIN, "Sign in as admin", "text"))
                    append(actionButton(MOVED_NOTICE_DISMISS, context.csrf, "Got it", "text"))
                }
            }
        }
        if (context.isOwner && numbers.owners == 1) {
            element("div", "class" to "stack") {
                element("div", "class" to "banner") {
                    icon("workspace_premium", "s24")
                    element("div", "class" to "body") { text("You’re the only Owner. Make a second one, so ${organization.name} isn’t stuck if your account is lost.") }
                    append(linkButton("${context.path(OrgArea.People)}?dialog=make-owner", "Make an Owner", "text", dialog = true))
                }
            }
        }
        element("div", "class" to "tiles") {
            tile("Members", numbers.members.toString(), "group", support = plain("${numbers.owners} Owner${if (numbers.owners == 1) "" else "s"} · ${numbers.admins} Admin${if (numbers.admins == 1) "" else "s"}"))
            tile("Guests", numbers.guests.toString(), "person_pin_circle", support = plain("people outside with page access"))
            tile("Shared workspaces", numbers.workspaces.toString(), "workspaces", support = plain("+ ${numbers.personalWorkspaces} personal, private"))
            tile("Groups", numbers.groups.toString(), "groups")
            tile("Agents", numbers.agents.toString(), "smart_toy", support = plain(AdminOwnerPages.keyWord(numbers.agentKeys)))
            tile("Public links", numbers.publicLinks.toString(), "public", support = plain("${numbers.links} link${if (numbers.links == 1) "" else "s"} in all"))
        }
        section("Recent activity", action = linkButton(context.path(OrgArea.Audit), "All events", "text")) {
            if (recent.isEmpty()) {
                empty("Nothing yet.")
            } else {
                list { for (event in recent.take(4)) eventRow(event, names, context.now) }
            }
        }
        hint("Owners and Admins read every shared workspace. Personal workspaces stay private, even from you.")
    }

    private fun HtmlBuilder.eventRow(event: AuditEvent, names: Map<String, String>, now: Instant) {
        val actor = when (event.actorKind) {
            "user" -> event.actorUserId?.let { names[it] } ?: "Someone"
            "cli" -> "command line"
            else -> "system"
        }
        val target = when (event.targetKind) {
            "user" -> event.targetId?.let { names[it] ?: "user ${it.take(8)}" }
            "workspace" -> event.targetId?.let { names[it]?.let { name -> "workspace $name" } ?: "workspace ${it.take(8)}" }
            null -> null
            else -> "${event.targetKind} ${event.targetId?.take(8) ?: ""}".trim()
        }
        row(
            headline = html { element("span", "class" to "txt mono") { text(event.action) } },
            support = plain(listOfNotNull(actor, target).joinToString(" · ")),
            lead = iconLead("history", "s"),
            trail = html { element("span", "class" to "meta") { text(AdminTimes.moment(event.at, now)) } },
        )
    }

    // ---- People (variant A: one page with chips) ----

    /** People's chips: the URL value and the label. */
    val PEOPLE_FILTERS = listOf("all" to "All", "admins" to "Owners & Admins", "members" to "Members", "guests" to "Guests", "blocked" to "Blocked")

    /**
     * People (ui-admin-merged.md §2): the Owners (Owners make and remove them, never the last one; Admins see them
     * read-only), the members with their role menu, the guests and the blocked, filtered by the chips. [blocked] is the
     * Blocked sections, rendered by the groups' pages.
     */
    fun people(
        context: OrgContext,
        filter: String,
        members: List<OrgMemberSummary>,
        guests: List<OrgGuestSummary>,
        allowGuests: Boolean,
        blocked: Html,
        /** Why Invite is disabled (guest-accounts.md §13: the server's "Owners and Admins may invite new people" off), or null. */
        inviteDisabledReason: String? = null,
    ): Html = html {
        val organization = context.organization.name
        val people = context.path(OrgArea.People)
        val owners = members.filter { it.orgRole == OrgRole.Owner.wireName }
        val others = members.filter { it.orgRole != OrgRole.Owner.wireName }
        pageHead(
            "People",
            plain("${members.size} member${if (members.size == 1) "" else "s"} and ${guests.size} guest${if (guests.size == 1) "" else "s"} in $organization."),
            // Every account that joins is a member (accounts.md item 14): new people come through Invite, and a
            // guest joins through Make member on its row. There's no adding an account by username.
            inviteSplitButton(context.csrf, people, inviteDisabledReason),
            back = context.base,
        )
        element("div", "class" to "toolbar") {
            element("div", "class" to "chips") {
                for ((value, label) in PEOPLE_FILTERS) chip(label, if (value == "all") people else "$people?filter=$value", value == filter)
            }
        }
        if (filter in setOf("all", "members", "admins")) {
            section("Owners", note = "· at least one") {
                list {
                    val onlyOne = owners.size == 1
                    for (owner in owners) {
                        val self = owner.userId == context.selfUserId
                        row(
                            headline = html {
                                append(txt(owner.name))
                                if (self) append(tag("You"))
                                append(tag("Owner", "p", "workspace_premium"))
                            },
                            support = plain(
                                if (onlyOne) "@${owner.username} · The only Owner. Make someone else Owner first; then you can step down."
                                else "@${owner.username} · ${owner.workspaces} workspace${if (owner.workspaces == 1) "" else "s"}",
                            ),
                            lead = avatar(owner.name),
                            trail = when {
                                !context.isOwner -> null
                                onlyOne -> AdminPages.disabledButton("Remove Owner", AdminOwnerPages.LAST_OWNER_REASON)
                                else -> linkButton("$people?dialog=remove-owner&user=${owner.userId}", "Remove Owner", "text", dialog = true)
                            },
                            tall = true,
                        )
                    }
                    if (context.isOwner) row(txt("Make someone an Owner"), lead = iconLead("person_add", "s"), href = "$people?dialog=make-owner")
                }
                hint(
                    if (context.isOwner) "Owners manage Owners and Admins and $organization’s settings, and do everything Admins do. There’s always at least one."
                    else "Only Owners make or remove Owners. As an Admin you manage members, guests, groups, workspaces and links.",
                )
            }
            val shown = if (filter == "admins") others.filter { it.orgRole == OrgRole.Admin.wireName } else others
            section(if (filter == "admins") "Admins" else "Members") {
                if (shown.isEmpty()) empty(if (filter == "admins") "No Admins." else "No other members.")
                list { for (member in shown) memberRow(context, member) }
            }
        }
        if (filter == "all" || filter == "guests") {
            section("Guests") {
                if (guests.isEmpty()) {
                    empty(if (allowGuests) "No guests." else "No guests. Guests are off in Settings.")
                } else {
                    list {
                        for (guest in guests) {
                            val reach = guest.workspaces.joinToString("; ") { "${it.name}: ${it.pagesVisible} page${if (it.pagesVisible == 1) "" else "s"}, ${it.pagesEditable} editable" }
                            val account = guest.accountType == io.hiki.core.accounts.AccountTypes.GUEST
                            if (account) {
                                guestAccountRow(context, guest, reach)
                                continue
                            }
                            row(
                                headline = html {
                                    append(txt(guest.name))
                                    append(tag("Guest", "t"))
                                },
                                support = plain("@${guest.username} · $reach"),
                                lead = avatar(guest.name, "t"),
                                trail = html {
                                    append(linkButton("${OrgArea.Explorer.path}?user=${guest.userId}", "Pages", "text"))
                                    append(linkButton("$people?dialog=make-member&user=${guest.userId}", "Make member", "text", dialog = true))
                                    append(linkButton("$people?dialog=remove-guest&user=${guest.userId}", "Remove", "text danger", dialog = true))
                                },
                                tall = true,
                                trailingActions = 3,
                            )
                        }
                    }
                }
                hint(
                    if (guests.none { it.accountType == io.hiki.core.accounts.AccountTypes.GUEST }) "Settings → Allow guests turns new guests off."
                    else "A guest account was invited as a guest and has no personal workspace. Its menu has Make member. Settings → Allow guests turns new guests off.",
                )
            }
        }
        if (filter == "all" || filter == "blocked") append(blocked)
    }

    /**
     * A guest account's row (guest-accounts.md §7, §9): the Guest tag, "guest account", where it reaches, the removal
     * date; Pages, and a ⋮ menu with Make member (joins, gets a personal workspace) and Remove from the organization's pages.
     */
    private fun HtmlBuilder.guestAccountRow(context: OrgContext, guest: OrgGuestSummary, reach: String) {
        val people = context.path(OrgArea.People)
        val organization = context.organization.name
        val removal = guest.removeAfter?.let { " · removed after ${AdminGuests.day(kotlin.time.Instant.fromEpochMilliseconds(it))}" }.orEmpty()
        row(
            headline = html {
                append(txt(guest.name))
                append(tag("Guest", "t"))
            },
            support = plain(listOf("@${guest.username}", "guest account", reach).filter { it.isNotEmpty() }.joinToString(" · ") + removal),
            lead = avatar(guest.name, "t"),
            trail = html {
                append(linkButton("${OrgArea.Explorer.path}?user=${guest.userId}", "Pages", "text"))
                menu(
                    context.csrf, iconHtmlOf("more_vert"), "ibtn state", "More for ${guest.name}",
                    listOf(
                        listOf(
                            AdminKit.MenuItem(
                                "Make member", iconName = "person_add", sub = "Joins $organization, gets a personal workspace", dialog = true,
                                href = "$people?dialog=make-member&user=${guest.userId}",
                            ),
                            AdminKit.MenuItem("Pages", iconName = "description", href = "${OrgArea.Explorer.path}?user=${guest.userId}"),
                        ),
                        listOf(
                            AdminKit.MenuItem(
                                "Remove from $organization’s pages", iconName = "person_remove", danger = true, dialog = true,
                                href = "$people?dialog=remove-guest&user=${guest.userId}",
                            ),
                        ),
                    ),
                )
            },
            tall = true,
            trailingActions = 2,
        )
    }

    private fun HtmlBuilder.memberRow(context: OrgContext, member: OrgMemberSummary) {
        val role = OrgRole.ofWire(member.orgRole) ?: OrgRole.Member
        val people = context.path(OrgArea.People)
        // Admins don't change Admins into Owners: only Owners make Owners (the item says so, disabled).
        val roleItems = ROLE_DESCRIPTIONS.map { (option, sub) ->
            when {
                option == OrgRole.Owner && !context.isOwner -> AdminKit.MenuItem(label(option), sub = "Only Owners make Owners", checked = false)
                option == OrgRole.Owner -> AdminKit.MenuItem(label(option), sub = sub, checked = false, dialog = true, href = "$people?dialog=make-owner&user=${member.userId}")
                else -> AdminKit.MenuItem(
                    label(option), sub = sub, checked = option == role,
                    post = "${context.base}/members/${member.userId}/role", fields = mapOf("value" to option.wireName),
                )
            }
        }
        row(
            headline = html {
                append(txt(member.name))
                if (member.userId == context.selfUserId) append(tag("You"))
            },
            support = plain("@${member.username} · ${member.workspaces} workspace${if (member.workspaces == 1) "" else "s"}"),
            lead = avatar(member.name),
            trail = html {
                menu(
                    context.csrf, html { text(label(role)); icon("arrow_drop_down") }, "btn outlined", "Role of ${member.name}",
                    listOf(
                        roleItems,
                        listOf(
                            AdminKit.MenuItem("Add to a group", iconName = "group_add", href = context.path(OrgArea.Groups)),
                            // M8.7 (ui-groups.md §3.4): Owners can't be blocked; an Admin only by an Owner.
                            AdminKit.MenuItem(
                                "Block from ${context.organization.name}…", iconName = "block", dialog = true,
                                sub = if (role == OrgRole.Admin) "Ends the Admin role too (Owners only)" else "Every workspace and group",
                                href = "$people?dialog=block&user=${member.userId}",
                            ),
                        ),
                        listOf(
                            AdminKit.MenuItem(
                                "Remove from ${context.organization.name}", iconName = "person_remove", danger = true, dialog = true,
                                sub = "They become a guest where pages are shared with them",
                                href = "$people?dialog=remove&user=${member.userId}",
                            ),
                        ),
                    ),
                )
            },
            tall = true,
        )
    }

    /** The disabled Invite's reason (§13 item 5; the app's palette says the same). */
    const val ADMIN_INVITES_OFF_TEXT: String = "Invites by owners and admins are turned off on this server"

    /**
     * guest-accounts.md §13 item 3: the tonal M3 split button **Invite | ▾**, the People page action. The leading part opens
     * Invite someone on Member; ▾ opens **Invite a member…** / **Invite a guest…** (the dialog's Account group
     * preselected, `?dialog=invite&account=guest`). With [reason] both parts are disabled and say why as the tooltip.
     */
    internal fun inviteSplitButton(token: String, people: String, reason: String?): Html = html {
        if (reason != null) {
            element("span", "class" to "split-btn", "aria-disabled" to "true", "title" to reason, "data-testid" to "people-invite") {
                element("button", "type" to "button", "class" to "lead", "disabled" to true, "aria-label" to "Invite: $reason") {
                    icon("person_pin_circle")
                    text("Invite")
                }
                element("button", "type" to "button", "class" to "trail2", "disabled" to true, "aria-label" to "Invite options: $reason") { icon("keyboard_arrow_down") }
            }
            return@html
        }
        element("span", "class" to "split-btn", "data-testid" to "people-invite") {
            element("a", "class" to "lead state", "href" to "$people?dialog=invite", "data-dialog" to true, "role" to "button") {
                icon("person_pin_circle")
                text("Invite")
            }
            menu(
                token, html { icon("keyboard_arrow_down") }, "trail2 state", "Invite options",
                listOf(
                    listOf(
                        AdminKit.MenuItem("Invite a member…", iconName = "person_add", href = "$people?dialog=invite", dialog = true),
                        AdminKit.MenuItem("Invite a guest…", iconName = "person_pin_circle", href = "$people?dialog=invite&account=guest", dialog = true),
                    ),
                ),
            )
        }
    }

    // ---- Workspaces ----

    fun workspaces(context: OrgContext, workspaces: List<OrgWorkspaceSummary>, trashed: List<RegisteredWorkspace>, personalCount: Int): Html = html {
        pageHead(
            "Workspaces",
            plain("Shared workspaces of ${context.organization.name}. Open ones are listed to every member; Closed ones need an invite; Private ones are listed only to their members."),
            linkButton("${context.path(OrgArea.Workspaces)}?dialog=new", "New workspace", "filled", "add", dialog = true),
            back = context.base,
        )
        if (workspaces.isEmpty()) empty("No shared workspaces yet.")
        list {
            for (workspace in workspaces) {
                val access = OrgAccess.ofWire(workspace.orgAccess) ?: OrgAccess.DEFAULT
                row(
                    headline = txt(workspace.name),
                    support = plain("${workspace.members} member${if (workspace.members == 1) "" else "s"} · ${workspace.guests} guest${if (workspace.guests == 1) "" else "s"} · ${workspace.links} links · joins as ${workspace.joinRole}"),
                    lead = iconLead("workspaces", "sq s"),
                    tall = true,
                    trail = html {
                        menu(
                            context.csrf,
                            html {
                                icon(ACCESS_OPTIONS.first { it.first == access }.second, "s18")
                                text(" ${label(access)}")
                                icon("arrow_drop_down")
                            },
                            "btn outlined", "Who sees ${workspace.name}",
                            listOf(
                                ACCESS_OPTIONS.map { (option, iconName, sub) ->
                                    AdminKit.MenuItem(
                                        label(option), iconName = iconName, sub = sub, checked = option == access,
                                        post = "${context.base}/workspaces/${workspace.workspaceId}/access", fields = mapOf("value" to option.wireName),
                                    )
                                },
                            ),
                        )
                        menu(
                            context.csrf, iconHtmlOf("more_vert"), "ibtn state", "More",
                            listOf(
                                listOf(
                                    AdminKit.MenuItem("Rename", iconName = "edit", dialog = true, href = "${context.path(OrgArea.Workspaces)}?dialog=rename&workspace=${workspace.workspaceId}"),
                                ),
                                listOf(
                                    AdminKit.MenuItem("Move to trash", iconName = "delete", danger = true, dialog = true, href = "${context.path(OrgArea.Workspaces)}?dialog=trash&workspace=${workspace.workspaceId}"),
                                ),
                            ),
                        )
                    },
                )
            }
        }
        if (trashed.isNotEmpty()) {
            section("In the trash") {
                list {
                    for (workspace in trashed) {
                        row(
                            headline = html {
                                append(txt(workspace.name))
                                append(tag("In trash", "e"))
                            },
                            support = plain(workspace.deletedAt?.let { "Moved to the trash ${AdminTimes.moment(it, context.now)}" } ?: "In the trash"),
                            lead = iconLead("workspaces", "sq e"),
                            trail = actionButton("${context.base}/workspaces/${workspace.id}/restore", context.csrf, "Restore", "text", iconName = "restore_from_trash"),
                        )
                    }
                }
            }
        }
        section("Personal") {
            list {
                row(
                    headline = txt("$personalCount personal workspace${if (personalCount == 1) "" else "s"}"),
                    support = plain("One per person, private even from Owners and Admins. Their owners share pages from them, never the whole workspace."),
                    lead = iconLead("lock_person", "sq s"),
                )
            }
        }
    }

    private fun iconHtmlOf(name: String): Html = html { icon(name) }

    fun newWorkspaceDialog(context: OrgContext, name: String?, access: String?, error: String?): Html = html {
        val close = context.path(OrgArea.Workspaces)
        dialog("New workspace in ${context.organization.name}", close, body = plain("Its own pages, types and members. Admins of ${context.organization.name} are its admins.")) {
            element("form", "method" to "post", "action" to "${context.base}/workspaces", "data-dialog-form" to true) {
                csrf(context.csrf)
                field("Name", "name", name, error = error, required = true, autofocus = true, maxLength = 100)
                val selected = OrgAccess.ofWire(access) ?: OrgAccess.DEFAULT
                for ((option, _, sub) in ACCESS_OPTIONS) choice("radio", "access", option.wireName, label(option), sub, option == selected)
                dialogActions(close) { submit("Create") }
            }
        }
    }

    fun renameWorkspaceDialog(context: OrgContext, workspaceId: String, current: String, error: String?): Html = html {
        val close = context.path(OrgArea.Workspaces)
        dialog("Rename workspace", close) {
            element("form", "method" to "post", "action" to "${context.base}/workspaces/$workspaceId/rename", "data-dialog-form" to true) {
                csrf(context.csrf)
                field("Name", "name", current, error = error, required = true, autofocus = true, maxLength = 100)
                dialogActions(close) { submit("Save") }
            }
        }
    }

    // ---- Share links (M8.5) ----

    fun links(context: OrgContext, rows: List<AdminPages.LinkRow>): Html =
        AdminPages.links(
            context.csrf, context.path(OrgArea.Links), rows, context.now,
            "Every active link in ${context.organization.name}. Links to personal pages show without their titles.", back = context.base,
        )

    // ---- Agents (§3) ----

    /** The agents overview's chips. */
    val AGENT_FILTERS = listOf("all" to "All", "unused" to "Not used in 30 days", "expiring" to "Keys expiring")

    /**
     * Agents (ui-admin-merged.md §3; variant A: grouped by person; ui-oauth.md screen 6): name, keys, connections, last
     * use and reach as counts ("4 agents, 2 keys, 3 connections"), the checked domain a connection came from ("Connected
     * via claude.ai"), per agent Disconnect and revoke keys, per person Revoke all (keys and connections); no page titles.
     */
    fun agents(context: OrgContext, agents: List<AgentOverview>, filter: String): Html = html {
        val path = context.path(OrgArea.Agents)
        val now = context.now
        pageHead("Agents", plain("AI agents people in ${context.organization.name} connected through MCP. Each belongs to one person and never reaches more than they do."), back = context.base)
        if (agents.isEmpty()) {
            element("div", "class" to "empty") {
                icon("smart_toy", "s24")
                element("div") { text("No agents yet") }
                element("div") { text("People add their own in Account settings → Agents. Who may add them to pages is set per workspace.") }
            }
            return@html
        }
        fun unused(agent: AgentOverview) = agent.lastUsedAt.let { it == null || now - it > 30.days }
        fun expiring(agent: AgentOverview) = agent.keys.any { key -> key.expiresAt != null && key.expiresAt - now < 14.days }
        element("div", "class" to "toolbar") {
            element("div", "class" to "chips") {
                for ((value, label) in AGENT_FILTERS) chip(label, if (value == "all") path else "$path?filter=$value", value == filter)
            }
        }
        val shown = agents.filter { agent ->
            when (filter) {
                "unused" -> unused(agent)
                "expiring" -> expiring(agent)
                else -> true
            }
        }
        if (shown.isEmpty()) empty("No agents match.")
        for ((owner, theirs) in shown.groupBy { it.ownerUserId }) {
            val keys = theirs.sumOf { it.keys.size }
            val connections = theirs.sumOf { it.connections }
            section(
                theirs.first().ownerName,
                note = "· ${theirs.size} agent${if (theirs.size == 1) "" else "s"}, ${AdminOwnerPages.keyWord(keys)}, ${AdminOwnerPages.connectionWord(connections)}",
                action = if (keys + connections > 0) linkButton("$path?dialog=revoke-person&user=${owner.value}", "Revoke all", "text", dialog = true) else null,
            ) {
                list {
                    for (agent in theirs) {
                        val reach = if (agent.workspaces == 0 && (agent.pages ?: 0) == 0) {
                            "No access yet"
                        } else {
                            agent.pages?.let { pages -> "$pages page${if (pages == 1) "" else "s"} in " }.orEmpty() + "${agent.workspaces} workspace${if (agent.workspaces == 1) "" else "s"}"
                        }
                        val soonest = agent.keys.mapNotNull { it.expiresAt }.minOrNull()
                        row(
                            headline = html {
                                append(txt(agent.name))
                                when {
                                    unused(agent) && agent.lastUsedAt != null -> append(tag("Unused ${(now - agent.lastUsedAt!!).inWholeDays / 7} weeks"))
                                    expiring(agent) && soonest != null -> append(tag("Key expires ${CivilTime.local(soonest).date}", "w"))
                                }
                            },
                            support = plain(
                                listOfNotNull(
                                    agent.connectedVia.takeIf { it.isNotEmpty() }?.let { "Connected via ${it.joinToString(", ")}" },
                                    AdminOwnerPages.keyWord(agent.keys.size).takeIf { agent.keys.isNotEmpty() || agent.connections == 0 },
                                    "last used ${AdminTimes.ago(agent.lastUsedAt, now)}", reach,
                                ).joinToString(" · "),
                            ),
                            lead = AdminOwnerPages.agentAvatar(),
                            // The reference's agent menu: Revoke keys, and Who has access with this agent picked.
                            trail = html {
                                val revoke = if (agent.keys.isEmpty() && agent.connections == 0) emptyList() else listOf(
                                    AdminKit.MenuItem(
                                        AdminOwnerPages.revokeLabel(agent.keys.size, agent.connections), iconName = "key_off",
                                        sub = AdminOwnerPages.revokeSub(agent.keys.size, agent.connections), href = "$path?dialog=revoke-agent&agent=${agent.agentId}", dialog = true,
                                    ),
                                )
                                val access = listOf(AdminKit.MenuItem("Who has access: this agent", iconName = "manage_search", href = "${OrgArea.Explorer.path}?agent=${agent.agentId}"))
                                menu(context.csrf, iconHtmlOf("more_vert"), "ibtn state", "More for ${agent.name}", listOf(revoke, access).filter { it.isNotEmpty() })
                            },
                            tall = true,
                        )
                    }
                }
            }
        }
        hint("Revoking stops an agent at once: its keys stop and the apps connected through it are signed out. Its access stays, so its owner can create a new key or connect again in Account → Agents. To take an agent off a page, use the page’s Share dialog.")
    }

    // ---- Settings ----

    fun settings(
        context: OrgContext, serverName: String, iconUrl: String?, linkRules: io.hiki.server.accounts.LinkServerRules,
        publishingAddresses: Html? = null,
    ): Html = html {
        val organization = context.organization
        val back = context.path(OrgArea.Settings)
        pageHead("Settings", plain("Rules for everyone in $serverName."), back = context.base)
        section("General") {
            list {
                row(
                    headline = txt("Name"), support = plain("$serverName · shows on sign-in pages and in the apps"), lead = iconLead("badge"),
                    trail = if (context.isOwner) linkButton("$back?dialog=rename", "Rename", "text", dialog = true) else html { element("span", "class" to "meta") { text("Owners rename") } },
                )
                row(
                    headline = txt("Image"),
                    support = plain("Replaces the initials wherever the server shows · PNG, JPEG or WebP, up to 1 MB"),
                    lead = html {
                        element("div", "class" to "lead sq") {
                            if (iconUrl != null) void("img", "src" to iconUrl, "alt" to "", "class" to "lead-img") else text(AdminKit.initials(serverName))
                        }
                    },
                    trail = if (context.isOwner) linkButton("$back?dialog=image", if (iconUrl == null) "Upload" else "Change", "text", dialog = true) else null,
                )
            }
        }
        section("Sharing") {
            list {
                settingRow(context, "allowGuests", "Allow guests", "Share pages with people who aren’t members", organization.settings.allowGuests, "person_pin_circle", back = back)
                settingRow(
                    context, "allowPublicLinks", "Allow public links", "Links anyone can open without an account. Off: every such link stops working at once.",
                    organization.settings.allowPublicLinks && linkRules.allowPublicLinks, "public", back = back,
                )
                settingRow(
                    context, "allowPublishing", "Allow publishing", "Pages published as a public site anyone can read. Off: no new publishing; published sites stay until unpublished.",
                    organization.settings.allowPublishing, "travel_explore", back = back,
                )
                row(
                    headline = txt("Longest link lifetime"),
                    support = plain("Links can’t be set to expire later than this"),
                    lead = iconLead("timer"),
                    trail = AdminKit.buttonGroup(
                        "${context.base}/settings", context.csrf, "linkLifetime",
                        listOf("30" to "30 days", "365" to "1 year", "none" to "Never"),
                        linkRules.maxLifetimeDays?.toString() ?: "none",
                    ),
                    tall = true,
                )
            }
        }
        // docs/publish.md §11.4: where published sites can live, below "Allow publishing".
        if (publishingAddresses != null) append(publishingAddresses)
        section("Members") {
            list {
                settingRow(context, "membersMayCreateWorkspaces", "Members may create shared workspaces", "Off: only Owners and Admins create them", organization.settings.membersMayCreateWorkspaces, "add", back = back)
                settingRow(
                    context, "membersMayCreateGroups", "Members may create groups",
                    if (organization.settings.membersMayCreateGroups) "Any member can create a group and manages the ones they create"
                    else "Off: Owners and Admins create groups; managers keep managing theirs",
                    organization.settings.membersMayCreateGroups, "group_add", back = back,
                )
                // guest-accounts.md Q2 (decided 2026-11-30): members invite guests from a page they can share.
                settingRow(
                    context, "membersMayInviteGuests", "Members may invite guests",
                    if (organization.settings.membersMayInviteGuests) "From a page they can share; the guest gets that page"
                    else "Off: only Owners and Admins invite guests",
                    organization.settings.membersMayInviteGuests, "person_add", back = back,
                )
                row(
                    headline = txt("Guests per member"),
                    support = plain("Active guests one member has invited, open invites included. Owners and Admins have no limit."),
                    lead = iconLead("group"),
                    trail = AdminKit.buttonGroup(
                        "${context.base}/settings", context.csrf, "guestsPerMember",
                        io.hiki.core.accounts.GuestLimits.GUESTS_PER_MEMBER_CHOICES.map { it.toString() to it.toString() },
                        organization.settings.guestsPerMember.toString(),
                        disabled = !organization.settings.membersMayInviteGuests,
                    ),
                    tall = true,
                )
                settingRow(context, "require2fa", "Members must use two-factor authentication", "Asked to set it up at their next sign-in", organization.settings.require2fa, "shield_lock", disabled = true, later = true, back = back)
            }
        }
        hint("There’s no Delete here: $serverName is this server. Ending it is the admin account’s job, on the server.")
    }

    /** A switch row posting `key`/`value` to the organization's settings (`settingRow` in the mockup). */
    private fun HtmlBuilder.settingRow(context: OrgContext, key: String, title: String, support: String, on: Boolean, iconName: String, disabled: Boolean = false, later: Boolean = false, back: String) {
        row(
            headline = html {
                append(txt(title))
                if (later) append(tag("Later", "w"))
            },
            support = plain(support),
            lead = iconLead(iconName),
            trail = html {
                element("form", "method" to "post", "action" to "${context.base}/settings", "class" to "inline") {
                    csrf(context.csrf)
                    void("input", "type" to "hidden", "name" to "key", "value" to key)
                    void("input", "type" to "hidden", "name" to "value", "value" to (!on).toString())
                    void("input", "type" to "hidden", "name" to "back", "value" to back)
                    element("button", "type" to "submit", "class" to "switch", "role" to "switch", "aria-checked" to on.toString(), "aria-label" to title, "disabled" to disabled, "data-switch" to true) { icon("check") }
                }
            },
        )
    }

    // ---- Audit ----

    fun audit(context: OrgContext, events: List<Pair<Long, AuditEvent>>, names: Map<String, String>, olderThan: Long?): Html = html {
        pageHead("Audit log", plain("Events in this organization: members, roles, workspaces, settings, admins reading workspaces."), back = context.base)
        if (events.isEmpty()) {
            empty("No events yet.")
        } else {
            list { for ((_, event) in events) eventRow(event, names, context.now) }
            if (olderThan != null) {
                element("div", "class" to "toolbar") { append(linkButton("${context.path(OrgArea.Audit)}?before=$olderThan", "Older events", "text")) }
            }
        }
    }
}
