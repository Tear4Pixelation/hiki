package io.hiki.server.admin

import io.hiki.core.accounts.BlockedSummary
import io.hiki.core.accounts.GroupDetail
import io.hiki.core.accounts.GroupReach
import io.hiki.core.accounts.InviteLinkDetail
import io.hiki.core.accounts.InviteLinkStatuses
import io.hiki.core.accounts.InviteLinkSummary
import io.hiki.server.accounts.Html
import io.hiki.server.accounts.HtmlBuilder
import io.hiki.server.accounts.html
import io.hiki.server.admin.AdminKit.actionButton
import io.hiki.server.admin.AdminKit.avatar
import io.hiki.server.admin.AdminKit.bar
import io.hiki.server.admin.AdminKit.chevron
import io.hiki.server.admin.AdminKit.choice
import io.hiki.server.admin.AdminKit.copyRow
import io.hiki.server.admin.AdminKit.csrf
import io.hiki.server.admin.AdminKit.dialog
import io.hiki.server.admin.AdminKit.dialogActions
import io.hiki.server.admin.AdminKit.empty
import io.hiki.server.admin.AdminKit.field
import io.hiki.server.admin.AdminKit.hint
import io.hiki.server.admin.AdminKit.icon
import io.hiki.server.admin.AdminKit.iconLead
import io.hiki.server.admin.AdminKit.linkButton
import io.hiki.server.admin.AdminKit.list
import io.hiki.server.admin.AdminKit.pageHead
import io.hiki.server.admin.AdminKit.plain
import io.hiki.server.admin.AdminKit.row
import io.hiki.server.admin.AdminKit.section
import io.hiki.server.admin.AdminKit.selectField
import io.hiki.server.admin.AdminKit.submit
import io.hiki.server.admin.AdminKit.tag
import io.hiki.server.admin.AdminKit.txt
import kotlin.time.Instant

/**
 * The organization scope's **Groups**, **Invite links** and **Blocked** areas (ui-groups.md §3, §4.1; accounts.md §7a
 * GR-M5), server-rendered like the other organization pages, for the organization's Owners and Admins. Names, counts and
 * (for the organization's admins, A30) the titles of the places a group reaches; never page text.
 *
 * Approximations of the mockup (no new glyphs were generated): `add_link` → `link`, `sync_lock` → `lock`.
 */
internal object AdminOrgGroupPages {
    /** One group in the Groups area. */
    class GroupRow(
        val id: String,
        val name: String,
        val memberCount: Int,
        val managers: List<String>,
        val workspaceCount: Int,
        val ssoProvider: String?,
        /** Workspace groups: the workspace they were made in. */
        val workspaceName: String? = null,
    )

    private fun plural(count: Int, one: String, many: String = one + "s"): String = "$count ${if (count == 1) one else many}"

    // ---- Groups ----

    fun groups(context: AdminOrgPages.OrgContext, orgGroups: List<GroupRow>, workspaceGroups: List<GroupRow>, membersMayCreate: Boolean): Html = html {
        val organization = context.organization.name
        val base = context.path(OrgArea.Groups)
        pageHead(
            "Groups",
            plain("Groups of $organization. Anyone in $organization can share with them; their managers and $organization’s owners and admins change who’s in them."),
            linkButton("$base?dialog=new", "New group", "filled", "group_add", dialog = true),
            back = context.base,
        )
        section("$organization groups") {
            if (orgGroups.isEmpty()) empty("No groups yet.")
            list {
                for (group in orgGroups) {
                    row(
                        headline = html {
                            append(txt(group.name))
                            if (group.ssoProvider != null) append(tag(group.ssoProvider, iconName = "lock"))
                        },
                        support = plain(
                            listOfNotNull(
                                plural(group.memberCount, "member"),
                                if (group.ssoProvider != null) "from ${group.ssoProvider}" else group.managers.takeIf { it.isNotEmpty() }?.let { "managed by ${it.joinToString(", ")}" },
                                "in ${plural(group.workspaceCount, "workspace")}",
                            ).joinToString(" · "),
                        ),
                        lead = iconLead("groups", "s"),
                        trail = html { chevron() },
                        href = "$base/${group.id}",
                        filterText = group.name,
                    )
                }
            }
        }
        hint(if (membersMayCreate) "Any member of $organization can create a group and manages the ones they create." else "Only owners and admins create $organization groups. Settings can let members create them too.")
        section("Workspace groups", note = "made inside one workspace") {
            if (workspaceGroups.isEmpty()) empty("No workspace groups.")
            list {
                for (group in workspaceGroups) {
                    row(
                        headline = html {
                            append(txt(group.name))
                            if (group.workspaceName != null) append(tag(group.workspaceName, "t"))
                        },
                        support = plain(
                            listOfNotNull(
                                plural(group.memberCount, "member"),
                                group.managers.takeIf { it.isNotEmpty() }?.let { "managed by ${it.joinToString(", ")}" },
                            ).joinToString(" · "),
                        ),
                        lead = iconLead("group", "s"),
                        trail = html {
                            append(linkButton("$base?dialog=promote&group=${group.id}", "Promote", "text", dialog = true))
                            element("a", "class" to "ibtn state", "href" to "$base/${group.id}", "aria-label" to "Open ${group.name}") { chevron() }
                        },
                    )
                }
            }
        }
        hint("Promote one to use it anywhere in $organization. It keeps its id, members, managers and what it reaches.")
    }

    /** A group's page (ui-groups.md §1.3, §3.2). */
    fun group(
        context: AdminOrgPages.OrgContext,
        detail: GroupDetail,
        reach: GroupReach?,
        links: List<InviteLinkSummary>,
        createdBy: String?,
        createdAt: Instant?,
        workspaceName: String?,
    ): Html = html {
        val summary = detail.summary
        val base = "${context.path(OrgArea.Groups)}/${summary.id}"
        val sso = summary.sso
        val scopeText = when {
            sso != null -> "${context.organization.name} group from ${sso.providerName ?: "single sign-on"}"
            workspaceName != null -> "Group in $workspaceName"
            else -> "${context.organization.name} group"
        }
        val sub = listOfNotNull(
            scopeText, plural(summary.memberCount, "member"),
            createdBy?.let { name -> "created by $name" + (createdAt?.let { ", ${AdminTimes.moment(it, context.now)}" } ?: "") },
        ).joinToString(" · ")
        pageHead(
            summary.name, plain(sub),
            html {
                if (sso == null && detail.canEditMembers) append(linkButton("$base?dialog=add-member", "Add people", "tonal", "person_add", dialog = true))
                if (workspaceName != null && detail.canPromote) append(linkButton("${context.path(OrgArea.Groups)}?dialog=promote&group=${summary.id}", "Promote", "text", dialog = true))
                if (sso == null && detail.canManage) append(linkButton("$base?dialog=rename", "Rename", "text", "edit", dialog = true))
            },
            crumb = AdminKit.Crumb(context.path(OrgArea.Groups), "Groups"),
            back = context.path(OrgArea.Groups),
        )
        if (sso != null) {
            element("div", "class" to "banner") {
                icon("lock")
                element("span") {
                    text("${summary.name} comes from ${sso.providerName ?: "single sign-on"}. Its name and members change there; who it reaches is set in Hiki.")
                }
            }
        }
        section("Members") {
            val members = detail.members.orEmpty()
            if (members.isEmpty()) empty("Nobody yet.")
            list {
                for (member in members) {
                    row(
                        headline = html {
                            append(txt(member.name))
                            if (member.userId == context.selfUserId) append(tag("You"))
                            if (member.isGuestHere) append(tag("Guest", "t"))
                            if (member.blocked) append(tag("Blocked", "e"))
                        },
                        support = plain("@${member.username}" + if (member.source == "invite") " · joined through an invite link" else ""),
                        lead = avatar(member.name),
                        trail = if (sso == null && detail.canEditMembers) actionButton("$base/members/${member.userId}/remove", context.csrf, "Remove", "text") else null,
                    )
                }
            }
        }
        if (sso == null) {
            section("Managers") {
                list {
                    for (manager in detail.managers.orEmpty()) {
                        row(
                            headline = txt(manager.name), support = plain("@${manager.username}"), lead = avatar(manager.name),
                            trail = if (detail.canManage) actionButton("$base/managers/${manager.userId}/remove", context.csrf, "Remove", "text") else null,
                        )
                    }
                    if (detail.canManage) {
                        row(headline = txt("Add a manager"), lead = iconLead("person_add"), href = "$base?dialog=add-manager")
                    }
                }
            }
            hint("Managers add and remove members. Owners and admins of ${context.organization.name} always can.")
        }
        section("Where ${summary.name} has access") {
            val entries = reach?.entries.orEmpty()
            if (entries.isEmpty() && reach?.hidden != true) empty("Nothing is shared with it yet.")
            list {
                for (entry in entries) {
                    val (lead, headline, support) = when (entry.kind) {
                        "role" -> Triple("workspaces", entry.workspaceName, "Workspace role · ${entry.level.replaceFirstChar { it.uppercase() }}")
                        "type" -> Triple("category", "Every ${entry.title ?: "item of a type"}", "${entry.workspaceName} · type share · ${entry.level}")
                        else -> Triple("description", entry.title ?: "Untitled", "${entry.workspaceName} · ${entry.level}" + if (entry.subpageCount > 0) " · and its ${plural(entry.subpageCount, "subpage")}" else "")
                    }
                    row(headline = txt(headline), support = plain(support), lead = iconLead(if (lead == "description") "folder" else lead, "sq s"))
                }
                if (reach?.hidden == true) row(headline = txt("And places you can’t see"), lead = iconLead("visibility_off"))
            }
        }
        hint("Each member gets the highest level of all their routes: their own shares, their groups and their role.")
        if (links.isNotEmpty()) {
            section("Invite links that add people to it") { list { for (link in links) linkRow(context, link) } }
        }
        if (detail.canDelete) {
            section("Danger zone") {
                list {
                    row(
                        headline = txt("Delete group"),
                        support = plain(if (sso != null) "Linked to ${sso.providerName ?: "single sign-on"}: unlink it first" else "Everything shared with it goes away"),
                        lead = iconLead("delete_forever", "e"),
                        trail = linkButton("$base?dialog=delete", "Delete", "danger", dialog = true, disabled = sso != null),
                    )
                }
            }
        }
    }

    fun newGroupDialog(context: AdminOrgPages.OrgContext, name: String?, members: String?, managers: String?, error: String?): Html = html {
        val close = context.path(OrgArea.Groups)
        dialog("New ${context.organization.name} group", close, iconName = "group_add") {
            element("form", "method" to "post", "action" to "${context.base}/groups", "data-dialog-form" to true) {
                csrf(context.csrf)
                field("Name", "name", name, error = error, required = true, autofocus = true, maxLength = 60)
                field("Managers", "managers", managers, placeholder = "Usernames, separated by spaces", help = "You manage it too as an admin of ${context.organization.name}")
                field("Members", "members", members, placeholder = "Usernames, separated by spaces")
                element("p", "class" to "note") { text("Anyone in ${context.organization.name} can share with it. Nobody gets an invitation: people get access when something is shared with the group.") }
                dialogActions(close) { submit("Create") }
            }
        }
    }

    fun userDialog(context: AdminOrgPages.OrgContext, groupId: String, title: String, action: String, label: String, value: String?, error: String?, note: String): Html = html {
        val close = "${context.path(OrgArea.Groups)}/$groupId"
        dialog(title, close) {
            element("form", "method" to "post", "action" to action, "data-dialog-form" to true) {
                csrf(context.csrf)
                field("Username", "username", value, placeholder = "Their exact username", error = error, required = true, autofocus = true)
                element("p", "class" to "note") { text(note) }
                dialogActions(close) { submit(label) }
            }
        }
    }

    fun renameDialog(context: AdminOrgPages.OrgContext, groupId: String, value: String, error: String?): Html = html {
        val close = "${context.path(OrgArea.Groups)}/$groupId"
        dialog("Rename group", close) {
            element("form", "method" to "post", "action" to "${context.base}/groups/$groupId/rename", "data-dialog-form" to true) {
                csrf(context.csrf)
                field("Name", "name", value, error = error, required = true, autofocus = true, maxLength = 60)
                element("p", "class" to "note") { text("Everyone who can share with it sees the new name at once.") }
                dialogActions(close) { submit("Rename") }
            }
        }
    }

    /** Delete with What changes (ui-groups.md §1.4): who loses or changes what; no Undo. */
    fun deleteDialog(context: AdminOrgPages.OrgContext, groupId: String, name: String, preview: io.hiki.server.workspaces.Groups.DeletePreview): Html = html {
        val close = "${context.path(OrgArea.Groups)}/$groupId"
        dialog(
            "Delete $name?", close, iconName = "warning", wide = true,
            body = plain(
                "Everything shared with $name goes away: ${plural(preview.entries, "entry", "entries")} in ${plural(preview.workspaces, "workspace")}. " +
                    "People keep what they have in other ways. This can’t be undone.",
            ),
        ) {
            if (preview.changes.isNotEmpty()) {
                element("h3", "class" to "dsub") { text("What changes") }
                list {
                    for (change in preview.changes) {
                        row(
                            headline = txt(change.name),
                            support = plain(listOfNotNull(
                                if (change.pagesLost > 0) "no access · ${plural(change.pagesLost, "page")}" else null,
                                if (change.pagesChanged > 0) "lower level · ${plural(change.pagesChanged, "page")}" else null,
                            ).joinToString(" · ")),
                            lead = avatar(change.name),
                        )
                    }
                }
            }
            if (preview.unchanged.isNotEmpty()) {
                element("h3", "class" to "dsub") { text("No change") }
                list { for (person in preview.unchanged) row(headline = txt(person), support = plain("Keeps what they have in other ways"), lead = avatar(person)) }
            }
            element("p", "class" to "note") { text("Counts only pages you can see.") }
            element("form", "method" to "post", "action" to "${context.base}/groups/$groupId/delete", "data-dialog-form" to true) {
                csrf(context.csrf)
                dialogActions(close) { submit("Delete", danger = true) }
            }
        }
    }

    /** Promote (ui-groups.md §3.3): people outside the organization leave the group; a name clash asks for a new name. */
    fun promoteDialog(context: AdminOrgPages.OrgContext, groupId: String, name: String, workspaceName: String?, outsiders: List<String>, nameError: String?): Html = html {
        val close = context.path(OrgArea.Groups)
        dialog(
            "Make $name a ${context.organization.name} group?", close, wide = true,
            body = plain("Anyone in ${context.organization.name} can then share with it. It keeps its name, managers and what it reaches${workspaceName?.let { " in $it" } ?: ""}."),
        ) {
            if (outsiders.isNotEmpty()) {
                element("div", "class" to "banner warn") {
                    icon("warning")
                    element("span") {
                        text("${outsiders.joinToString(", ")} ${if (outsiders.size == 1) "isn’t" else "aren’t"} in ${context.organization.name}, so ${if (outsiders.size == 1) "leaves" else "leave"} the group. ${context.organization.name} groups hold members of ${context.organization.name} only.")
                    }
                }
            }
            element("form", "method" to "post", "action" to "${context.base}/groups/$groupId/promote", "data-dialog-form" to true) {
                csrf(context.csrf)
                if (nameError != null) field("New name", "name", name, error = nameError, required = true, autofocus = true, maxLength = 60)
                dialogActions(close) { submit("Promote") }
            }
        }
    }

    // ---- Invite links ----

    /** "Member · Engineering · Ontic Labs" (the role, then the groups, then the workspaces). */
    private fun headlineOf(link: InviteLinkSummary): String = (
        listOf(if (link.orgRole == "admin") "Admin" else if (link.orgRole != null) "Member" else link.role?.replaceFirstChar { it.uppercase() } ?: "Groups only") +
            link.groups.map { it.name } + link.workspaces.mapNotNull { it.name }
        ).joinToString(" · ")

    private fun usesOf(link: InviteLinkSummary): String = "${link.useCount} of ${link.maxUses} used"

    private fun HtmlBuilder.linkRow(context: AdminOrgPages.OrgContext, link: InviteLinkSummary) {
        val until = AdminTimes.moment(Instant.fromEpochMilliseconds(link.expiresAt), context.now)
        row(
            headline = html {
                append(txt(headlineOf(link)))
                if (link.status == InviteLinkStatuses.USED_UP) append(tag("Used up", "e"))
                if (link.status == InviteLinkStatuses.EXPIRED) append(tag("Expired", "w"))
            },
            support = plain(listOfNotNull(usesOf(link), "until $until", link.createdByName?.let { "by $it" }).joinToString(" · ")),
            lead = iconLead("link", "t"),
            trail = html { chevron() },
            href = "${context.path(OrgArea.InviteLinks)}/${link.id}",
        )
    }

    fun inviteLinks(context: AdminOrgPages.OrgContext, links: List<InviteLinkSummary>, canCreate: Boolean): Html = html {
        val organization = context.organization.name
        pageHead(
            "Invite links",
            plain("Links that add people to $organization, its groups and its workspaces. Each stops after its last use or when it expires."),
            linkButton("${context.path(OrgArea.InviteLinks)}?dialog=new", "New invite link", "filled", "link", dialog = true, disabled = !canCreate),
            back = context.base,
        )
        if (links.isEmpty()) empty("No invite links.")
        list { for (link in links) linkRow(context, link) }
        hint("Workspace admins’ links live in each workspace’s Members & Groups. At most 20 links work at once.")
    }

    /** One choosable group or workspace of the New invite link dialog. */
    class Choice(val id: String, val label: String, val sub: String?, val disabled: Boolean = false)

    fun newLinkDialog(context: AdminOrgPages.OrgContext, groups: List<Choice>, workspaces: List<Choice>, newAccountsAllowed: Boolean, error: String?): Html = html {
        val close = context.path(OrgArea.InviteLinks)
        dialog("New invite link", close, wide = true) {
            element("form", "method" to "post", "action" to "${context.base}/invite-links", "data-dialog-form" to true) {
                csrf(context.csrf)
                if (error != null) element("div", "class" to "banner err") { element("span") { text(error) } }
                selectField("Role in ${context.organization.name}", "orgRole", listOf("member" to "Member", "admin" to "Admin"), "member")
                if (groups.isNotEmpty()) {
                    element("h3", "class" to "dsub") { text("Groups") }
                    for (group in groups) choice("checkbox", "group", group.id, group.label, group.sub, checked = false, disabled = group.disabled)
                }
                if (workspaces.isNotEmpty()) {
                    element("h3", "class" to "dsub") { text("Workspaces · optional") }
                    for (workspace in workspaces) {
                        choice("checkbox", "workspace", workspace.id, workspace.label, workspace.sub, checked = false)
                        selectField("Joins ${workspace.label} as", "role-${workspace.id}", listOf("viewer" to "Viewer", "editor" to "Editor", "admin" to "Admin"), "viewer")
                    }
                }
                element("h3", "class" to "dsub") { text("Limits") }
                selectField("Maximum uses", "maxUses", listOf("1" to "1", "10" to "10", "25" to "25", "100" to "100", "1000" to "1,000"), "10")
                selectField("Expires", "days", listOf("1" to "In 1 day", "7" to "In 7 days", "30" to "In 30 days"), "7")
                if (newAccountsAllowed) choice("checkbox", "allowNewAccounts", "true", "People without an account can create one", null, checked = false)
                dialogActions(close) { submit("Create link") }
            }
        }
    }

    fun linkCreated(context: AdminOrgPages.OrgContext, linkId: String, url: String): Html =
        AdminDialogs.linkReady("Invite link created", "link", "It works until it’s used up or expires, and you can copy it again from its page.", url, "${context.path(OrgArea.InviteLinks)}/$linkId")

    /** A link's page (ui-groups.md §1.5, §4.1). */
    fun inviteLink(context: AdminOrgPages.OrgContext, detail: InviteLinkDetail, url: String?): Html = html {
        val link = detail.summary
        val base = "${context.path(OrgArea.InviteLinks)}/${link.id}"
        pageHead(
            headlineOf(link), plain(listOfNotNull(usesOf(link), link.createdByName?.let { "by $it" }).joinToString(" · ")),
            crumb = AdminKit.Crumb(context.path(OrgArea.InviteLinks), "Invite links"),
            back = context.path(OrgArea.InviteLinks),
        )
        if (link.status == InviteLinkStatuses.REVOKED) {
            element("div", "class" to "banner warn") { element("span") { text("This link is revoked. People who joined stay.") } }
        } else if (url != null) {
            copyRow(url)
        }
        section("Uses") {
            element("p", "class" to "page-sub") { text(usesOf(link)) }
            bar(AdminKit.percent(link.useCount.toDouble(), link.maxUses.toDouble()), if (link.useCount >= link.maxUses) "full" else null)
            if (link.status == InviteLinkStatuses.USED_UP) {
                element("div", "class" to "banner warn") {
                    element("span") { text(if (link.maxUses == 1) "Its only use is taken." else "All ${link.maxUses} uses are taken. Nobody else can join with this link.") }
                    val more = if (link.maxUses == 1) 1 else minOf(10, 1_000 - link.maxUses)
                    if (more > 0) append(actionButton("$base/limits", context.csrf, "Allow $more more", "text", mapOf("maxUses" to (link.maxUses + more).toString())))
                }
            }
        }
        section("People who join get") {
            list {
                link.orgRole?.let { row(headline = txt(if (it == "admin") "Admin of ${context.organization.name}" else "Member of ${context.organization.name}"), lead = iconLead("corporate_fare", "s")) }
                for (group in link.groups) row(headline = txt(group.name), support = plain("${context.organization.name} group"), lead = iconLead("groups", "s"))
                for (workspace in link.workspaces) row(headline = txt(workspace.name ?: "A workspace"), support = plain(workspace.role.replaceFirstChar { it.uppercase() }), lead = iconLead("workspaces", "sq s"))
            }
        }
        if (link.status != InviteLinkStatuses.REVOKED) {
            section("Limits", note = "Changes apply to the next people who join.") {
                element("form", "method" to "post", "action" to "$base/limits", "data-dialog-form" to true) {
                    csrf(context.csrf)
                    field("Maximum uses", "maxUses", link.maxUses.toString(), type = "number", inputMode = "numeric", help = "1–1,000")
                    selectField("Expires", "days", listOf("" to "Keep · ${AdminTimes.moment(Instant.fromEpochMilliseconds(link.expiresAt), context.now)}", "1" to "In 1 day", "7" to "In 7 days", "30" to "In 30 days"), "")
                    dialogActions(null) { submit("Save") }
                }
            }
        }
        section("Who joined") {
            if (detail.joined.isEmpty()) empty("Nobody yet.")
            list {
                for (person in detail.joined) {
                    row(
                        headline = txt(person.name),
                        support = plain(listOfNotNull("@${person.username}", "joined ${AdminTimes.moment(Instant.fromEpochMilliseconds(person.joinedAt), context.now)}", if (person.newAccount) "new account" else null).joinToString(" · ")),
                        lead = avatar(person.name),
                        trail = linkButton("$base?dialog=remove&user=${person.userId}", "Remove", "text danger", dialog = true),
                    )
                }
            }
        }
        hint("Removing someone here doesn’t give the use back.")
        section("Manage") {
            list {
                if (link.status == InviteLinkStatuses.REVOKED) {
                    row(headline = txt("Restore link"), support = plain("The same address works again"), lead = iconLead("restore"), trail = actionButton("$base/restore", context.csrf, "Restore", "text"))
                } else {
                    row(headline = txt("Reset link"), support = plain("A new address; the old one stops working. The count stays."), lead = iconLead("lock_reset"), trail = actionButton("$base/reset", context.csrf, "Reset", "text"))
                    row(headline = txt("Revoke link"), support = plain("Nobody else can join with it. People who joined stay."), lead = iconLead("block", "e"), trail = actionButton("$base/revoke", context.csrf, "Revoke", "danger"))
                }
            }
        }
    }

    // ---- Blocked ----

    /** One workspace block of the Blocked area. */
    class WorkspaceBlock(val workspaceId: String, val workspaceName: String, val blocked: BlockedSummary)

    /** People's Blocked sections (ui-admin-merged.md §2: one People page; before, its own Blocked area). */
    fun HtmlBuilder.blockedSections(context: AdminOrgPages.OrgContext, orgBlocks: List<BlockedSummary>, workspaceBlocks: List<WorkspaceBlock>) {
        val organization = context.organization.name
        section("Blocked from all of $organization") {
            if (orgBlocks.isEmpty()) empty("Nobody.")
            list {
                for (blocked in orgBlocks) {
                    row(
                        headline = html {
                            append(txt(blocked.name))
                            append(tag("Blocked", "e"))
                        },
                        support = plain(listOfNotNull("@${blocked.username}", "by ${blocked.blockedByName ?: "an admin"}, ${AdminTimes.moment(Instant.fromEpochMilliseconds(blocked.blockedAt), context.now)}", blocked.note).joinToString(" · ")),
                        lead = avatar(blocked.name, "e"),
                        trail = actionButton("${context.base}/blocks/${blocked.userId}/unblock", context.csrf, "Unblock", "text"),
                    )
                }
            }
        }
        section("Blocked in one workspace") {
            if (workspaceBlocks.isEmpty()) empty("Nobody.")
            list {
                for (entry in workspaceBlocks) {
                    val blocked = entry.blocked
                    row(
                        headline = html {
                            append(txt(blocked.name))
                            append(tag(entry.workspaceName, "t"))
                        },
                        support = plain(listOfNotNull("@${blocked.username}", "by ${blocked.blockedByName ?: "an admin"}, ${AdminTimes.moment(Instant.fromEpochMilliseconds(blocked.blockedAt), context.now)}", blocked.note).joinToString(" · ")),
                        lead = avatar(blocked.name, "e"),
                        trail = actionButton("${context.base}/workspaces/${entry.workspaceId}/blocks/${blocked.userId}/unblock", context.csrf, "Unblock", "text"),
                    )
                }
            }
        }
        hint("Blocked people can’t reach anything in $organization or the workspace, whatever their groups, roles or links give. They keep their groups and roles; Unblock gives everything back at once.")
    }

    /** The Members area's Block from <organization> (ui-groups.md §3.4, §1.7 with the scope fixed to the organization). */
    fun blockDialog(context: AdminOrgPages.OrgContext, userId: String, name: String, pagesLost: Int, refusal: String?): Html = html {
        val close = context.path(OrgArea.People)
        dialog(
            "Block $name from ${context.organization.name}?", close, iconName = "block", wide = true,
            body = plain("$name loses all access to every workspace and group of ${context.organization.name} at once, even through groups, their role, links and pages shared with them. Unblock any time to give it back."),
        ) {
            if (refusal != null) {
                element("div", "class" to "banner err") { element("span") { text(refusal) } }
            } else {
                element("h3", "class" to "dsub") { text("What changes") }
                list { row(headline = txt(name), support = plain("${context.organization.name} → blocked · ${plural(pagesLost, "page")}"), lead = avatar(name)) }
                element("div", "class" to "banner warn") {
                    element("span") { text("$name can’t rejoin through invite links or Browse while blocked. They aren’t told why: they get the same “not found” as anyone without access.") }
                }
            }
            element("form", "method" to "post", "action" to "${context.base}/blocks/$userId", "data-dialog-form" to true) {
                csrf(context.csrf)
                if (refusal == null) field("Note for admins", "note", null, help = "Optional; never shown to $name", maxLength = 200)
                element("p", "class" to "note") { text("Counts only pages you can see.") }
                dialogActions(close) { if (refusal == null) submit("Block", danger = true) }
            }
        }
    }
}
