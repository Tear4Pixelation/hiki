package io.hiki.app.groups

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.sharing.ConnectedList
import io.hiki.app.sharing.GroupAvatar
import io.hiki.app.sharing.GroupHead
import io.hiki.app.sharing.LeadTile
import io.hiki.app.sharing.LevelButton
import io.hiki.app.sharing.PlaceAvatar
import io.hiki.app.sharing.ShareIconButton
import io.hiki.app.sharing.ShareListRow
import io.hiki.app.sharing.ShareTag
import io.hiki.app.sharing.ShareTooltip
import io.hiki.app.sharing.TagTone
import io.hiki.app.sharing.TileTone
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.accounts.MemberDetail
import io.hiki.core.accounts.MemberGroupRow

/*
 * A member's page (hiki/docs/ui-groups.md §1.6, round 1): Why they have their role (the Share dialog's Why rows, the
 * decisive one tagged), Change it (direct role, Add to a group, Block), their Groups (Remove with Undo, SSO locks) and
 * their Reach. Owners and implicit admins get the page without actions and the lock note.
 */

@Composable
internal fun MemberPage(state: MembersGroupsState, userId: String, compact: Boolean) {
    LaunchedEffect(userId) {
        state.ensureLoaded()
        state.loadMember(userId)
    }
    val detail = state.memberDetails[userId]
    val summary = detail?.summary ?: state.member(userId)
    val name = summary?.let(::displayName) ?: "Member"
    val error = state.pageErrors[userId]
    val exempt = summary != null && isImplicit(summary)
    val canChange = state.canAdminister && !exempt && detail != null
    GroupsPageHead(
        title = name,
        subtitle = summary?.let { "@${it.username} · " + memberRoleLine(it, state.workspaceName, state.organization?.name) },
        compact = compact,
        crumb = state.pageName,
        onCrumb = state::backToList,
        actions = if (canChange) ({ MemberActions(state, detail, name) }) else null,
    )
    when {
        error != null -> PageMessage(error, Modifier.testTag("member-error"), error = true)
        detail == null -> PageMessage("Loading…", Modifier.testTag("member-loading"))
        else -> MemberSections(state, detail, name, canChange, exempt)
    }
}

/** Add to a group (tonal) and More: Remove from the workspace, Block from it (§1.6). */
@Composable
private fun MemberActions(state: MembersGroupsState, detail: MemberDetail, name: String) {
    var groupMenu by remember { mutableStateOf(false) }
    if (detail.canAddToGroups) {
        Box {
            PageAction("Add to a group", GroupsSymbols.GroupAdd, { groupMenu = true }, Modifier.testTag("member-page-add-to-group"))
            GroupMenu(state, detail.summary.userId, name, groupMenu, onDismiss = { groupMenu = false })
        }
    }
    var more by remember { mutableStateOf(false) }
    Box {
        ShareIconButton(GroupsSymbols.MoreVert, "More", { more = true }, modifier = Modifier.testTag("member-more"))
        HikiMenu(expanded = more, onDismissRequest = { more = false }) {
            group {
                item(
                    text = "Remove from ${state.workspaceName}",
                    supportingText = if (detail.directRole == null && detail.summary.directRole == null && isGroupOnly(detail.summary)) "Ends the direct role; groups still count" else null,
                    enabled = !isGroupOnly(detail.summary),
                    danger = true,
                    leadingIcon = { Icon(GroupsSymbols.Delete, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = {
                        more = false
                        state.setMemberRole(detail.summary, null)
                    },
                    modifier = Modifier.testTag("member-remove"),
                )
                if (detail.blockable && !detail.blocked) {
                    item(
                        text = "Block from ${state.workspaceName}…",
                        danger = true,
                        leadingIcon = { Icon(GroupsSymbols.Block, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = {
                            more = false
                            state.askBlock(detail.summary.userId, name, detail.orgBlockable)
                        },
                        modifier = Modifier.testTag("member-more-block"),
                    )
                }
            }
        }
    }
}

/** One reason of the Why section: its headline, support, lead and whether it decides. */
private data class WhyReason(val headline: String, val support: String, val rank: Int, val group: Boolean = false, val place: String? = null, val decides: Boolean = false)

/**
 * The reasons for [detail]'s role (`owner`, `orgAdmin`, `direct`, and one row per group giving a role), the owner or
 * implicit admin deciding, else the highest role (the first of equals).
 */
internal fun whyReasonsOf(detail: MemberDetail, workspaceName: String, organizationName: String?): List<Triple<String, String, Boolean>> =
    whyReasons(detail, workspaceName, organizationName).map { Triple(it.headline, it.support, it.decides) }

private fun whyReasons(detail: MemberDetail, workspaceName: String, organizationName: String?): List<WhyReason> {
    val first = firstName(displayName(detail.summary))
    val organization = organizationName ?: "the organization"
    val reasons = buildList {
        if ("owner" in detail.roleReasons) add(WhyReason("Owner of $workspaceName", "The owner is always an admin", rank = 4, place = workspaceName))
        if ("orgAdmin" in detail.roleReasons) add(WhyReason("Admin via $organization", "Owners and admins of $organization are admins of every workspace in it", rank = 4, place = organization))
        if ("direct" in detail.roleReasons) {
            val direct = detail.directRole ?: detail.summary.directRole ?: detail.summary.role
            add(WhyReason("${roleLabel(direct)}, given directly", "${first}’s own role in $workspaceName", rank = roleRank(direct)))
        }
        if ("group" in detail.roleReasons) {
            detail.groups.filter { it.role != null }.forEach { row ->
                add(WhyReason("${roleLabel(row.role)} via ${row.group.name}", "$first is in ${row.group.name}, ${roleWithArticle(row.role!!)} of $workspaceName", rank = roleRank(row.role), group = true))
            }
        }
    }
    if (reasons.isEmpty()) return reasons
    val decisive = reasons.indices.maxBy { index -> reasons[index].rank * 100 - index }
    return reasons.mapIndexed { index, reason -> reason.copy(decides = index == decisive) }
}

@Composable
private fun MemberSections(state: MembersGroupsState, detail: MemberDetail, name: String, canChange: Boolean, exempt: Boolean) {
    val first = firstName(name)
    val reasons = whyReasons(detail, state.workspaceName, state.organization?.name)
    Section(first = true) {
        GroupHead(if (detail.blocked) "Why $first has no access" else "Why $first is ${roleWithArticle(detail.summary.role)}", Modifier.testTag("member-why-head"))
        ConnectedList(Modifier.testTag("member-why")) {
            val count = reasons.size + if (detail.blocked) 1 else 0
            if (detail.blocked) {
                ShareListRow(
                    index = 0,
                    count = count,
                    headline = "Blocked",
                    tags = { ShareTag("Decides", TagTone.Primary) },
                    supporting = AnnotatedString("Blocked in ${state.workspaceName}: nothing gives access while it lasts"),
                    leading = { LeadTile(GroupsSymbols.Block, TileTone.Error) },
                    modifier = Modifier.testTag("member-why-blocked"),
                )
            }
            reasons.forEachIndexed { index, reason ->
                ShareListRow(
                    index = index + if (detail.blocked) 1 else 0,
                    count = count,
                    headline = reason.headline,
                    tags = if (reason.decides && !detail.blocked) ({ ShareTag("Decides", TagTone.Primary) }) else null,
                    supporting = AnnotatedString(reason.support),
                    leading = {
                        when {
                            reason.group -> GroupAvatar()
                            reason.place != null -> PlaceAvatar(reason.place, organization = reason.place == state.organization?.name)
                            else -> LeadTile(GroupsSymbols.Badge)
                        }
                    },
                    modifier = Modifier.testTag("member-why-$index"),
                )
            }
        }
        InfoNote("The highest role wins: a direct role and the roles of a person’s groups. A block beats them all.")
    }
    if (canChange) {
        Section {
            GroupHead("Change it")
            val rows = 3 + if (detail.blockable && !detail.blocked) 1 else 0
            ConnectedList(Modifier.testTag("member-change")) {
                val direct = detail.directRole ?: detail.summary.directRole ?: detail.summary.role.takeIf { !isGroupOnly(detail.summary) }
                ShareListRow(
                    index = 0,
                    count = rows,
                    headline = "Direct role",
                    supporting = AnnotatedString(
                        if (direct == null) "None: the role comes from ${detail.summary.viaGroups.joinToString(" and ") { it.name }.ifEmpty { "a group" }}. A direct role adds to it; the highest wins"
                        else "${roleLabel(direct)}: given directly",
                    ),
                    leading = { LeadTile(GroupsSymbols.Badge) },
                    trailing = { DirectRoleButton(state, detail, direct) },
                    modifier = Modifier.testTag("member-direct-role"),
                )
                // ui-agents.md §1: May add agents is its own permission beside the role; an admin always may.
                // Only through a group (M9.3): on, saying which; the group's own page changes it.
                val throughGroups = state.mayAddAgentsThroughGroups(detail)
                AgentsSwitchRow(
                    1, rows,
                    admin = detail.summary.role == "admin",
                    on = state.mayAddAgents(detail.summary) || throughGroups != null,
                    onToggle = if (throughGroups != null) null else ({ state.setMayAddAgents(AccessHolder.Person(detail.summary.userId), name, !state.mayAddAgents(detail.summary)) }),
                    support = throughGroups ?: AGENTS_SUPPORT,
                    withTile = true,
                    modifier = Modifier.testTag("member-agents"),
                )
                var groupMenu by remember { mutableStateOf(false) }
                Box {
                    ShareListRow(
                        index = 2,
                        count = rows,
                        headline = "Add to a group",
                        supporting = AnnotatedString(if (state.personal) "Groups of ${state.workspaceName}" else "Workspace groups, and ${state.organization?.name} groups you manage"),
                        leading = { LeadTile(GroupsSymbols.GroupAdd) },
                        trailing = { Icon(PropertySymbols.ArrowDropDown, contentDescription = null, modifier = Modifier.size(20.dp).padding(end = 0.dp)) },
                        onClick = { groupMenu = true },
                        modifier = Modifier.testTag("member-change-add-to-group"),
                    )
                    GroupMenu(state, detail.summary.userId, name, groupMenu, onDismiss = { groupMenu = false })
                }
                if (detail.blockable && !detail.blocked) {
                    ShareListRow(
                        index = 3,
                        count = rows,
                        headline = "Block from ${state.workspaceName}",
                        supporting = AnnotatedString("Beats every group, role, link and share"),
                        leading = { LeadTile(GroupsSymbols.Block, TileTone.Error) },
                        onClick = { state.askBlock(detail.summary.userId, name, detail.orgBlockable) },
                        modifier = Modifier.testTag("member-change-block"),
                    )
                }
            }
        }
    }
    if (!canChange) {
        // Owners, implicit admins and callers who don't administer: the switch row, read-only.
        Section {
            GroupHead("Agents")
            ConnectedList(Modifier.testTag("member-agents-static")) {
                val throughGroups = state.mayAddAgentsThroughGroups(detail)
                AgentsSwitchRow(
                    0, 1,
                    admin = detail.summary.role == "admin",
                    on = state.mayAddAgents(detail.summary) || throughGroups != null,
                    onToggle = null,
                    support = throughGroups ?: AGENTS_SUPPORT,
                    withTile = true,
                    modifier = Modifier.testTag("member-agents"),
                )
            }
        }
    }
    Section {
        GroupHead("Groups")
        val rows = detail.groups.size + if (detail.canAddToGroups) 1 else 0
        if (rows == 0) {
            PageMessage("Not in any group here.", Modifier.testTag("member-groups-empty"))
        } else {
            ConnectedList(Modifier.testTag("member-groups")) {
                detail.groups.forEachIndexed { index, row -> MemberGroupListRow(state, detail, row, name, index, rows) }
                if (detail.canAddToGroups) {
                    var groupMenu by remember { mutableStateOf(false) }
                    Box {
                        ShareListRow(
                            index = rows - 1,
                            count = rows,
                            headline = "Add to a group",
                            leading = { LeadTile(GroupsSymbols.GroupAdd) },
                            onClick = { groupMenu = true },
                            modifier = Modifier.testTag("member-groups-add"),
                        )
                        GroupMenu(state, detail.summary.userId, name, groupMenu, onDismiss = { groupMenu = false })
                    }
                }
            }
        }
    }
    TheirAgentsHere(state, detail, name)
    Section {
        GroupHead("Reach")
        ConnectedList(Modifier.testTag("member-reach")) {
            ShareListRow(
                index = 0,
                count = 1,
                headline = pageCount(detail.pagesVisible) + if (detail.pagesEditable > 0) ", ${detail.pagesEditable} editable" else "",
                supporting = AnnotatedString("Within what you can see"),
                leading = { LeadTile(GroupsSymbols.Description) },
            )
        }
    }
    if (exempt) {
        InfoNote(
            "Owners and admins of ${state.organization?.name ?: state.workspaceName} can’t be blocked or restricted here.",
            Modifier.padding(top = 16.dp).testTag("member-exempt-note"),
            icon = GroupsSymbols.Lock,
        )
    }
}

/** The direct role's button in Change it: None, then the roles; picking applies like the members list's menu. */
@Composable
private fun DirectRoleButton(state: MembersGroupsState, detail: MemberDetail, direct: String?) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.endOverhang(4.dp)) {
        LevelButton(if (direct == null) "None" else roleLabel(direct), onClick = { open = true }, testTag = "member-direct-role-button")
        HikiMenu(expanded = open, onDismissRequest = { open = false }) {
            group {
                for (role in WorkspaceRoles) {
                    item(text = roleLabel(role), supportingText = roleDescription(role), selected = role == direct, onClick = {
                        open = false
                        if (role != direct) state.setMemberRole(detail.summary, role)
                    }, modifier = Modifier.testTag("direct-role-$role"))
                }
                item(text = "None", supportingText = "Their groups decide", selected = direct == null, enabled = direct != null && detail.summary.viaGroups.isNotEmpty(), onClick = {
                    open = false
                    state.setMemberRole(detail.summary, null)
                }, modifier = Modifier.testTag("direct-role-none"))
            }
        }
    }
}

@Composable
private fun MemberGroupListRow(state: MembersGroupsState, detail: MemberDetail, row: MemberGroupRow, name: String, index: Int, count: Int) {
    val summary = state.groupSummary(row.group.id)
    val sso = summary?.let(::ssoProvider)
    ShareListRow(
        index = index,
        count = count,
        headline = row.group.name,
        tags = if (sso != null) ({ SsoTag(sso) }) else null,
        supporting = AnnotatedString(
            listOfNotNull(
                scopeName(row.group.scope),
                summary?.memberCount?.let(::memberCount),
                row.role?.let { "${roleLabel(it)} of ${state.workspaceName}" },
            ).joinToString(" · "),
        ),
        leading = { GroupAvatar() },
        trailing = when {
            sso != null -> ({
                ShareTooltip("From $sso: change it there") {
                    Icon(GroupsSymbols.SyncLock, contentDescription = "From $sso: change it there", modifier = Modifier.size(20.dp))
                }
            })
            row.canRemove -> ({ RowTextButton("Remove", { state.removeFromGroup(row.group.id, detail.summary.userId, name, row.group.name) }, Modifier.testTag("member-group-remove-${row.group.id}")) })
            else -> null
        },
        onClick = { state.openGroupPage(row.group.id) },
        tall = true,
        modifier = Modifier.testTag("member-group-${row.group.id}"),
    )
}

/**
 * "<name>’s agents here" (ui-agents.md §1): their agents with access in this workspace, each with Remove (asks first);
 * hidden while they have none (always, until agents exist: M9.4).
 */
@Composable
private fun TheirAgentsHere(state: MembersGroupsState, detail: MemberDetail, name: String) {
    val agents = state.agentsHere[detail.summary.userId].orEmpty()
    if (agents.isEmpty()) return
    val first = firstName(name)
    Section {
        GroupHead("$first’s agents here", Modifier.testTag("member-agents-head"))
        ConnectedList(Modifier.testTag("member-agents-here")) {
            agents.forEachIndexed { index, agent ->
                ShareListRow(
                    index = index,
                    count = agents.size,
                    headline = agent.name,
                    tags = { ShareTag("Agent", TagTone.Secondary) },
                    supporting = AnnotatedString(agentReachText(agent)),
                    leading = { AgentAvatar() },
                    trailing = if (state.canAdminister) ({ RowTextButton("Remove", { state.askRemoveEverywhere(AccessHolder.Agent(agent.agentId), agent.name) }, Modifier.testTag("member-agent-remove-${agent.agentId}")) }) else null,
                    modifier = Modifier.testTag("member-agent-${agent.agentId}"),
                )
            }
        }
        InfoNote("Only $first adds $first’s agents. Admins and anyone with full access on a page may lower or remove them.")
    }
}
