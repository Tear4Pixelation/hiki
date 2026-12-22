package io.hiki.app.groups

import io.hiki.app.identity.civilDate
import io.hiki.app.identity.dayAndMonth
import io.hiki.core.accounts.GroupRef
import io.hiki.core.accounts.GroupScopeRef
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.GroupWithRole
import io.hiki.core.accounts.MemberRoleSources
import io.hiki.core.accounts.MemberSummary
import io.hiki.core.accounts.MembersResponse
import io.hiki.core.accounts.ReachEntry
import io.hiki.core.accounts.WorkspaceGroupsResponse

/*
 * The words of Members & Groups (hiki/docs/ui-groups.md §1), in one place: row support lines, the head's counts,
 * snackbars, dialog ledes and refusals. Pure functions, tested in `MembersGroupsStateTest`.
 */

/** The workspace roles a member or group can have here, highest first (`commenter` is reserved, A13). */
internal val WorkspaceRoles: List<String> = listOf("admin", "editor", "viewer")

/** "Admin", "Editor", "Viewer"; "No role" for null. */
internal fun roleLabel(role: String?): String = when (role) {
    null -> "No role"
    else -> role.replaceFirstChar { it.uppercase() }
}

/** "a viewer", "an admin", "an editor". */
internal fun roleWithArticle(role: String): String = (if (role == "admin" || role == "editor") "an " else "a ") + role

/** A role's description in role menus and summaries (the reference's `ROLE_DESC`). */
internal fun roleDescription(role: String): String = when (role) {
    "admin" -> "Members, settings, every page"
    "editor" -> "Create pages, edit and share"
    else -> "Read every page"
}

/** Admin 3, Editor 2, Commenter and Viewer 1, none 0: the highest wins. */
internal fun roleRank(role: String?): Int = when (role) {
    "admin" -> 3
    "editor" -> 2
    "commenter", "viewer" -> 1
    else -> 0
}

/** True when [to] gives less than [from] (lowering or removing a group's role previews; raising applies at once). */
internal fun isLowering(from: String?, to: String?): Boolean = roleRank(to) < roleRank(from)

/** "1 member", "12 members". */
internal fun memberCount(count: Int): String = if (count == 1) "1 member" else "$count members"

/** "1 page", "2 pages". */
internal fun pageCount(count: Int): String = if (count == 1) "1 page" else "$count pages"

/** "Ontic", "This workspace" (the scope label first in the supporting line, alternative A). */
internal fun scopeName(scope: GroupScopeRef): String = if (scope.kind == "workspace") "This workspace" else scope.name

/** "Engineering · Ontic", "Reviewers · this workspace" (menus carry the scope in the label). */
internal fun groupLabel(name: String, scope: GroupScopeRef): String = if (scope.kind == "workspace") "$name · this workspace" else "$name · ${scope.name}"

/** The SSO provider's name for the `sync_lock` tag ("Okta"), or null for a group made in Hiki. */
internal fun ssoProvider(group: GroupSummary): String? = group.sso?.let { it.providerName ?: "Identity provider" }

/** The first word of a name ("Lea" of "Lea Brandt"), or the whole of a one-word name. */
internal fun firstName(name: String): String = name.trim().substringBefore(' ').ifEmpty { name }

/** A member's display name: their name, else their username. */
internal fun displayName(member: MemberSummary): String = member.name.ifBlank { member.username }

/** True for owners and implicit organization admins: no role menu, never blockable (ui-groups.md §1.1, §1.7). */
internal fun isImplicit(member: MemberSummary): Boolean =
    member.roleSource == MemberRoleSources.OWNER_USER || member.roleSource == MemberRoleSources.ORG_ADMIN

/** True for someone who is a member only through groups (no direct role). */
internal fun isGroupOnly(member: MemberSummary): Boolean = member.roleSource == MemberRoleSources.GROUP && member.directRole == null

/** "Viewer via Engineering" (the first group; "Engineering and Design guild" for two). */
internal fun viaGroupsText(member: MemberSummary): String {
    val names = member.viaGroups.map { it.name }
    val groups = when (names.size) {
        0 -> "a group"
        1 -> names[0]
        2 -> "${names[0]} and ${names[1]}"
        else -> "${names[0]} and ${names.size - 1} more"
    }
    return "${roleLabel(member.role)} via $groups"
}

/**
 * The supporting line of a member row (ui-groups.md §1.1): direct "@mira.k · since 3 October"; through a group
 * "@lea · Viewer via Engineering"; both "@tomas · since 12 October · also Viewer via Engineering" (the highest role is
 * the one on the button); implicit "@jan · Admin via Ontic", owner "@jan · Owner".
 */
internal fun memberSupport(member: MemberSummary, organizationName: String?, nowEpochMillis: Long, groupRoleOf: (String) -> String? = { null }): String {
    val since = member.addedAt?.let { "since " + dayAndMonth(it, civilDate(nowEpochMillis).first) }
    val parts = buildList {
        add("@${member.username}")
        when {
            member.roleSource == MemberRoleSources.OWNER_USER -> add("Owner")
            member.roleSource == MemberRoleSources.ORG_ADMIN -> add("Admin via ${organizationName ?: "the organization"}")
            isGroupOnly(member) -> add(viaGroupsText(member))
            else -> {
                since?.let(::add)
                if (member.viaGroups.isNotEmpty()) add("also ${alsoViaText(member, groupRoleOf)}")
            }
        }
    }
    return parts.joinToString(" · ")
}

/**
 * "Viewer via Engineering" for someone with a direct role who is also in groups with a role here: the group's role
 * ([groupRoleOf], from the Groups list; the member's own when unknown), then the groups.
 */
private fun alsoViaText(member: MemberSummary, groupRoleOf: (String) -> String?): String {
    val first = member.viaGroups.first()
    val role = groupRoleOf(first.id) ?: if (member.roleSource == MemberRoleSources.GROUP) member.role else null
    val groups = when (member.viaGroups.size) {
        1 -> first.name
        2 -> "${first.name} and ${member.viaGroups[1].name}"
        else -> "${first.name} and ${member.viaGroups.size - 1} more"
    }
    return listOfNotNull(role?.let(::roleLabel), "via $groups").joinToString(" ")
}

/**
 * The head's subtitle (ui-groups.md §1, ui-agents.md §1): "Ontic Labs · 7 members, 2 without a role, 3 groups, 2
 * blocked"; a personal workspace with only its owner: "Jan’s notes · only you, 3 without a role, 1 group".
 */
internal fun headSubtitle(workspaceName: String, members: MembersResponse?, groups: WorkspaceGroupsResponse?, personal: Boolean): String {
    if (members == null) return workspaceName
    val parts = buildList {
        add(if (personal && members.members.size == 1) "only you" else memberCount(members.members.size))
        if (members.guests.isNotEmpty()) add("${members.guests.size} without a role")
        val groupTotal = groups?.let { it.own.size + it.organization.size } ?: 0
        if (groupTotal > 0) add(if (groupTotal == 1) "1 group" else "$groupTotal groups")
        if (members.blocked.isNotEmpty()) add("${members.blocked.size} blocked")
    }
    return "$workspaceName · ${parts.joinToString(", ")}"
}

/** A group row's support in the Groups tab: "Ontic · 12 members · Viewer of Ontic Labs · 1 page". */
internal fun groupRowSupport(group: GroupWithRole, workspaceName: String): String = listOfNotNull(
    scopeName(group.group.scope),
    memberCount(group.group.memberCount),
    group.role?.let { "${roleLabel(it)} of $workspaceName" },
    group.pageCount.takeIf { it > 0 }?.let(::pageCount),
).joinToString(" · ")

/** One rank of the members list: the first [shown] of a group's members, then "N more through <group>". */
internal data class MemberListPlan(val rows: List<MemberSummary>, val more: List<Pair<GroupRef, Int>>)

/** At most this many members only through one group before "N more through <group>" (ui-groups.md §1.1). */
internal const val GROUP_ROWS_SHOWN: Int = 3

/** Shown in full while a group brings at most this many members. */
private const val GROUP_ROWS_IN_FULL: Int = 5

/**
 * The order of the members list (ui-groups.md §1.1): the owner and the implicit admins first, then direct members by
 * role and name, then those only through groups, by group; a group that brings more than five shows three and then
 * "N more through <group>".
 */
internal fun planMembers(members: List<MemberSummary>): MemberListPlan {
    val implicit = members.filter(::isImplicit).sortedWith(compareByDescending<MemberSummary> { it.roleSource == MemberRoleSources.OWNER_USER }.thenBy { displayName(it).lowercase() })
    val direct = members.filter { !isImplicit(it) && !isGroupOnly(it) }.sortedWith(compareByDescending<MemberSummary> { roleRank(it.role) }.thenBy { displayName(it).lowercase() })
    val throughGroups = members.filter { !isImplicit(it) && isGroupOnly(it) }
    val rows = (implicit + direct).toMutableList()
    val more = mutableListOf<Pair<GroupRef, Int>>()
    throughGroups.groupBy { it.viaGroups.firstOrNull()?.id }.forEach { (_, people) ->
        val sorted = people.sortedBy { displayName(it).lowercase() }
        val group = sorted.first().viaGroups.firstOrNull()
        if (group != null && sorted.size > GROUP_ROWS_IN_FULL) {
            rows += sorted.take(GROUP_ROWS_SHOWN)
            more += group to sorted.size - GROUP_ROWS_SHOWN
        } else {
            rows += sorted
        }
    }
    return MemberListPlan(rows, more)
}

/** "Viewer of Ontic Labs through Engineering" (the member page's subtitle after "@lea"). */
internal fun memberRoleLine(member: MemberSummary, workspaceName: String, organizationName: String?): String = when (member.roleSource) {
    MemberRoleSources.OWNER_USER -> "Owner of $workspaceName"
    MemberRoleSources.ORG_ADMIN -> "Admin of $workspaceName through ${organizationName ?: "the organization"}"
    MemberRoleSources.GROUP -> if (member.directRole == null) {
        "${roleLabel(member.role)} of $workspaceName through ${member.viaGroups.joinToString(" and ") { it.name }.ifEmpty { "a group" }}"
    } else {
        "${roleLabel(member.role)} of $workspaceName"
    }
    else -> "${roleLabel(member.role)} of $workspaceName"
}

/** A reach row of a group (GR7 "Where this group has access"): headline, support and the trailing level. */
internal data class ReachText(val headline: String, val support: String, val level: String)

/** [ReachEntry.kind] of an agent's workspace-level grant in its Pages dialog (app-side; the wire has `role`, `page`, `type`). */
internal const val WHOLE_WORKSPACE_REACH: String = "workspace"

/** "Ontic Labs" · "Workspace role" · "Viewer"; "Design review" · "and its 3 subpages" · "Can edit"; "Every Task" · "Research · type share". */
internal fun reachText(entry: ReachEntry, workspaceName: String): ReachText {
    val level = when (entry.level) {
        "full" -> "Full access"
        "edit" -> "Can edit"
        "comment" -> "Can comment"
        "view" -> "Can view"
        else -> roleLabel(entry.level)
    }
    return when (entry.kind) {
        "role" -> ReachText(entry.workspaceName, "Workspace role", roleLabel(entry.level))
        // An agent's workspace-level grant (M9.4): every page, and with Can edit new top-level pages too.
        WHOLE_WORKSPACE_REACH -> ReachText("Whole workspace", if (entry.level == "edit") "Can create top-level pages and types" else "Every page here", level)
        "type" -> ReachText("Every ${entry.title ?: "page of a type"}", "${entry.workspaceName} · type share", level)
        else -> ReachText(
            entry.title ?: "Untitled",
            listOfNotNull(
                entry.workspaceName.takeIf { it.isNotEmpty() && it != workspaceName },
                entry.subpageCount.takeIf { it > 0 }?.let { "and its $it subpage${if (it == 1) "" else "s"}" },
                entry.sharedByName?.let { "shared by ${firstName(it)}" },
            ).joinToString(" · ").ifEmpty { "Page share" },
            level,
        )
    }
}

/** The text for a refused or failed group, member or block call. */
internal fun groupsFailureText(error: String?, reason: String?, serverName: String): String = when (reason) {
    "needsGroupManager" -> "Only the group's managers and admins change who's in it"
    "ssoManaged" -> "This group comes from your identity provider: change it there"
    "groupNameTaken" -> "There's already a group with that name"
    "groupNotUsableHere" -> "That group can't be used in this workspace"
    "notInOrganization" -> "They aren't in the organization"
    "cannotBlock" -> "Owners and admins of the organization can't be blocked"
    "tooManyGroups" -> "There are too many groups here already"
    "tooManyMembers" -> "That group is full"
    "needsOrgAdmin", "needsOrgOwner" -> "Only the organization's owners and admins can do that"
    "needsWorkspaceAdmin" -> "Only workspace admins can do that"
    "guestsNotAllowed" -> "This organization doesn't allow guests. Add them to the organization first"
    "ownerRole" -> "The owner's role can't change"
    "personalWorkspace" -> "A personal workspace has no roles: share pages instead"
    "adminsAlways" -> "Admins always may add agents"
    NOT_AVAILABLE_YET -> "$serverName can’t do that yet"
    else -> when (error) {
        "offline" -> "Can't reach $serverName right now. Try again"
        "notFound" -> "That's no longer here"
        else -> "That didn't work. Try again"
    }
}

/** A role's description, No role included (the Add dialog's and the link editor's support line). */
internal fun roleOrNoneDescription(role: String?): String = role?.let(::roleDescription) ?: "Only pages shared with them"

/** The support line of the May add agents switch rows (ui-agents.md "Common rules"). */
internal const val AGENTS_SUPPORT: String = "Their own AI agents can be invited to pages they can edit"

/** The static line of an Admin's May add agents. */
internal const val AGENTS_ALWAYS: String = "Always, as an admin"

/** "Can edit on 4 pages", "Can view on Budget", "Whole workspace" (an agent row in Who has access, a member page). */
internal fun agentReachText(agent: AgentHere): String {
    if (agent.wholeWorkspace) return "Whole workspace"
    val level = when (agent.level) {
        "edit" -> "Can edit"
        "comment" -> "Can comment"
        else -> "Can view"
    }
    val where = agent.onlyPageTitle?.takeIf { agent.pageCount == 1 } ?: pageCount(agent.pageCount)
    return "$level on $where"
}

/** "Your agent", "Mira’s agent" (an agent's row always says whose it is). */
internal fun agentOwnerText(agent: AgentHere): String = if (agent.yours) "Your agent" else "${firstName(agent.ownerName)}’s agent"

/** "3 pages, 1 editable", "1 page, editable", "1 page" (a person in Who has access). */
internal fun pagesWithEditable(visible: Int, editable: Int): String = when {
    editable == 0 -> pageCount(visible)
    visible == 1 && editable == 1 -> "1 page, editable"
    else -> "${pageCount(visible)}, $editable editable"
}

/**
 * Who has access's subtitle (ui-agents.md §2): "Jan’s notes · personal workspace · 3 people, 2 groups, 2 agents"
 * (empty kinds left out; "nobody yet" when there is none).
 */
internal fun whoHasAccessSubtitle(workspaceName: String, access: WhoHasAccess?): String {
    val base = "$workspaceName · personal workspace"
    if (access == null) return base
    val parts = listOfNotNull(
        access.people.size.takeIf { it > 0 }?.let { if (it == 1) "1 person" else "$it people" },
        access.groups.size.takeIf { it > 0 }?.let { if (it == 1) "1 group" else "$it groups" },
        access.agents.size.takeIf { it > 0 }?.let { if (it == 1) "1 agent" else "$it agents" },
    )
    return "$base · " + parts.joinToString(", ").ifEmpty { "nobody yet" }
}

/** A group's scope in a personal workspace: its own groups are "Your group", the server's carry its name ("Ontic"). */
internal fun personalScopeName(group: GroupSummary): String = if (isWorkspaceGroup(group)) "Your group" else group.scope.name
