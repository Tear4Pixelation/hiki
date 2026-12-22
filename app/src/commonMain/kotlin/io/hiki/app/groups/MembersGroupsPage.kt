package io.hiki.app.groups

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.sharing.ConnectedList
import io.hiki.app.sharing.GroupAvatar
import io.hiki.app.sharing.GroupHead
import io.hiki.app.sharing.GroupOption
import io.hiki.app.sharing.LeadTile
import io.hiki.app.sharing.LevelButton
import io.hiki.app.sharing.PersonAvatar
import io.hiki.app.sharing.ShareButtonGroup
import io.hiki.app.sharing.ShareListRow
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.accounts.BlockedSummary
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.GroupWithRole
import io.hiki.core.accounts.MemberSummary
import kotlin.time.Clock

/*
 * Settings → Workspace → Members & Groups (hiki/docs/ui-groups.md §1, alternative A "Tabs"): the head with its counts
 * and the action that follows the tab, the full-width connected button group Members | Groups | Invite links, and the
 * tab's content. Motion (round 2): the head and the tabs stay still; only the tab's content cross-fades
 * (`fastEffectsSpec`); the container never re-animates (the tab is state inside it, not a key around it).
 */

/** The Members & Groups page: head, tabs, and the open tab's content. [invites] draws the Invite links tab (§1.5). */
@Composable
internal fun MembersGroupsPage(state: MembersGroupsState, compact: Boolean, invites: (@Composable () -> Unit)? = null, onCreateInviteLink: (() -> Unit)? = null) {
    LaunchedEffect(state) { state.ensureLoaded() }
    // M9.2: a personal workspace shares pages, never the whole workspace; its page is Who has access.
    if (state.personal) {
        WhoHasAccessPage(state, compact)
        return
    }
    val tab = state.tab.takeIf { it in state.tabs } ?: MembersTab.Members
    GroupsPageHead(
        title = "Members & Groups",
        subtitle = headSubtitle(state.workspaceName, state.members, state.groups, state.personal),
        compact = compact,
        actions = pageAction(state, tab, onCreateInviteLink),
    )
    if (state.tabs.size > 1) {
        ShareButtonGroup(
            options = state.tabs.map { option -> GroupOption(option, option.label, testTag = "members-tab-${option.name.lowercase()}") },
            selected = tab,
            onSelect = { state.tab = it },
            fullWidth = true,
            // The head carries its 24 dp; the tabs sit 16 dp under it (`margin: -8px 0 24px`) with 24 dp to the first section.
            modifier = Modifier.padding(top = 0.dp).offsetTop((-8).dp).padding(bottom = 24.dp).testTag("members-tabs"),
        )
    }
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = tab,
        transitionSpec = { fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) },
        label = "members-tab",
        modifier = Modifier.fillMaxWidth().testTag("members-tab-body"),
    ) { shown ->
        Column(Modifier.fillMaxWidth()) {
            when (shown) {
                MembersTab.Members -> MembersTabContent(state)
                MembersTab.Groups -> GroupsTabContent(state)
                MembersTab.InviteLinks -> invites?.invoke()
            }
        }
    }
}

/** Moves the element up by [amount] without changing its measured height (the tabs' negative top margin). */
internal fun Modifier.offsetTop(amount: androidx.compose.ui.unit.Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val shift = amount.roundToPx()
    layout(placeable.width, (placeable.height + shift).coerceAtLeast(0)) { placeable.place(0, shift) }
}

/**
 * The page action that follows the tab (ui-agents.md §1): one **Add** on Members and Groups (people and groups, M9.3),
 * Create invite link on Invite links (tonal).
 */
private fun pageAction(state: MembersGroupsState, tab: MembersTab, onCreateInviteLink: (() -> Unit)?): (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = when (tab) {
    MembersTab.Members, MembersTab.Groups -> if (state.canAdminister) ({ PageAction("Add", GroupsSymbols.Add, state::openAdd, Modifier.testTag("members-add")) }) else null
    MembersTab.InviteLinks -> if (state.canAdminister && onCreateInviteLink != null) ({ PageAction("Create invite link", GroupsSymbols.AddLink, onCreateInviteLink, Modifier.testTag("invite-links-new")) }) else null
}

// ---------------------------------------------------------------------------------------------------------------
// Members (§1.1)

@Composable
private fun MembersTabContent(state: MembersGroupsState) {
    val response = state.members
    val error = state.loadError
    when {
        error != null -> PageMessage(error, Modifier.testTag("members-error"), error = true)
        response == null -> PageMessage("Loading members…", Modifier.testTag("members-loading"))
        else -> {
            val now = remember { Clock.System.now().toEpochMilliseconds() }
            val plan = remember(response) { planMembers(response.members) }
            GroupHead("Members", Modifier.testTag("members-head"))
            ConnectedList(Modifier.testTag("members-list")) {
                val count = plan.rows.size + plan.more.size
                plan.rows.forEachIndexed { index, member -> MemberRow(state, member, index, count, now) }
                plan.more.forEachIndexed { index, (group, more) ->
                    ShareListRow(
                        index = plan.rows.size + index,
                        count = count,
                        headline = "$more more through ${group.name}",
                        supporting = AnnotatedString("Open the group to see everyone in it"),
                        leading = { LeadTile(GroupsSymbols.MoreHoriz) },
                        trailing = { Icon(GroupsSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { state.openGroupPage(group.id) },
                        tall = true,
                        modifier = Modifier.testTag("members-more-${group.id}"),
                    )
                }
            }
            if (response.members.size == 1 && response.guests.isEmpty()) {
                InfoNote("Only you. Add people to share the whole workspace; share single pages from their Share button.", Modifier.testTag("members-only-you"))
            } else {
                InfoNote("People with Agents may invite their own AI agents to pages they can edit. Admins always may.", Modifier.testTag("members-agents-note"), icon = GroupsSymbols.SmartToy)
            }
            // ui-agents.md §1: people with access to some pages only (guests among them) are their own section, No role.
            if (response.canAdminister && response.guests.isNotEmpty()) {
                Section {
                    GroupHead("No role", Modifier.testTag("members-no-role-head"))
                    ConnectedList(Modifier.testTag("members-guests")) {
                        response.guests.forEachIndexed { index, guest ->
                            val name = guest.name.ifBlank { guest.username }
                            ShareListRow(
                                index = index,
                                count = response.guests.size,
                                headline = name,
                                tags = { PersonTags(you = false, guest = true) },
                                supporting = AnnotatedString(
                                    "@${guest.username} · " + pageCount(guest.pagesVisible) + (if (guest.pagesEditable > 0) ", ${guest.pagesEditable} editable" else "") +
                                        // §1.1: "· via Reviewers".
                                        guest.viaGroups.takeIf { it.isNotEmpty() }?.let { groups -> " · via ${groups.joinToString(" and ") { it.name }}" }.orEmpty(),
                                ),
                                leading = { PersonAvatar(name) },
                                trailing = { RowTextButton("Remove", { state.askRemoveGuest(guest) }, Modifier.testTag("guest-remove-${guest.username}")) },
                                tall = true,
                                modifier = Modifier.testTag("guest-${guest.username}"),
                            )
                        }
                    }
                    InfoNote("Guests and people without a role reach only what’s shared with them or with their groups.")
                }
            }
            if (response.canAdminister && response.blocked.isNotEmpty()) {
                Section {
                    GroupHead("Blocked")
                    ConnectedList(Modifier.testTag("members-blocked")) {
                        response.blocked.forEachIndexed { index, blocked -> BlockedRow(state, blocked, index, response.blocked.size, now) }
                    }
                    InfoNote(
                        "Blocked people have no access to ${state.workspaceName}, whatever their groups, role, links or shared pages give. Their groups keep them; it’s ignored here.",
                        icon = GroupsSymbols.Block,
                    )
                }
            }
        }
    }
}

@Composable
private fun MemberRow(state: MembersGroupsState, member: MemberSummary, index: Int, count: Int, now: Long) {
    val name = displayName(member)
    ShareListRow(
        index = index,
        count = count,
        headline = name,
        tags = if (member.username == state.myUsername || member.orgGuest || state.mayAddAgents(member)) ({
            PersonTags(you = member.username == state.myUsername, guest = member.orgGuest)
            if (state.mayAddAgents(member)) AgentsTag()
        }) else null,
        supporting = AnnotatedString(memberSupport(member, state.organization?.name, now, state::groupRole)),
        leading = { PersonAvatar(name) },
        trailing = { MemberRoleControl(state, member) },
        onClick = { state.openMemberPage(member.userId) },
        tall = true,
        modifier = Modifier.testTag("member-${member.username}"),
    )
}

/** The role at a member row's end: static for implicit admins and non-admin callers, else the role button and its menu. */
@Composable
internal fun MemberRoleControl(state: MembersGroupsState, member: MemberSummary) {
    val organizationName = state.organization?.name
    when {
        isImplicit(member) -> LevelButton(
            text = if (member.roleSource == io.hiki.core.accounts.MemberRoleSources.OWNER_USER) "Owner" else "Admin",
            onClick = null,
            tooltip = if (member.roleSource == io.hiki.core.accounts.MemberRoleSources.OWNER_USER) "The owner is always an admin" else "Owners and admins of ${organizationName ?: "the organization"} are always admins",
            modifier = Modifier.endOverhang(4.dp),
            testTag = "member-role-${member.username}",
        )
        !state.canAdminister -> LevelButton(roleLabel(member.role), onClick = null, modifier = Modifier.endOverhang(4.dp))
        else -> MemberRoleMenuButton(state, member)
    }
}

@Composable
private fun MemberRoleMenuButton(state: MembersGroupsState, member: MemberSummary) {
    var open by remember { mutableStateOf(false) }
    var groupMenu by remember { mutableStateOf(false) }
    val name = displayName(member)
    val groupOnly = isGroupOnly(member)
    val current = if (groupOnly) member.role else member.directRole ?: member.role
    Box(Modifier.endOverhang(4.dp)) {
        LevelButton(roleLabel(member.role), onClick = { open = true }, testTag = "member-role-${member.username}")
        HikiMenu(expanded = open, onDismissRequest = { open = false }) {
            group(label = if (groupOnly) viaGroupsText(member) else null) {
                for (role in WorkspaceRoles) {
                    item(
                        text = roleLabel(role),
                        supportingText = if (groupOnly && role != current) "Gives ${firstName(name)} a direct role; the highest wins" else roleDescription(role),
                        selected = role == current,
                        onClick = {
                            open = false
                            if (role != current || groupOnly) state.setMemberRole(member, role)
                        },
                        modifier = Modifier.testTag("role-$role"),
                    )
                }
            }
            group {
                val admin = member.role == "admin"
                item(
                    text = "May add agents",
                    supportingText = if (admin) AGENTS_ALWAYS else "Their own agents, on pages they can edit",
                    trailingText = if (state.mayAddAgents(member)) "On" else "Off",
                    enabled = !admin,
                    leadingIcon = { Icon(GroupsSymbols.SmartToy, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = {
                        open = false
                        state.setMayAddAgents(AccessHolder.Person(member.userId), name, !state.mayAddAgents(member))
                    },
                    modifier = Modifier.testTag("member-agents-toggle"),
                )
            }
            group {
                val firstGroup = member.viaGroups.firstOrNull()
                if (groupOnly && firstGroup != null) {
                    item(
                        text = "Open ${firstGroup.name}",
                        supportingText = "${firstName(name)} is ${roleWithArticle(member.role)} through it",
                        leadingIcon = { Icon(GroupsSymbols.Group, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = {
                            open = false
                            state.openGroupPage(firstGroup.id)
                        },
                        modifier = Modifier.testTag("member-open-group"),
                    )
                } else {
                    item(
                        text = "Remove from ${state.workspaceName}",
                        danger = true,
                        leadingIcon = { Icon(GroupsSymbols.Delete, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = {
                            open = false
                            state.setMemberRole(member, null)
                        },
                        modifier = Modifier.testTag("remove-member"),
                    )
                }
            }
            group {
                item(
                    text = "Add to a group…",
                    supportingText = if (state.personal) "Groups of ${state.workspaceName}" else "Workspace groups, and ${state.organization?.name} groups you manage",
                    leadingIcon = { Icon(GroupsSymbols.GroupAdd, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = {
                        open = false
                        state.loadMember(member.userId)
                        groupMenu = true
                    },
                    modifier = Modifier.testTag("member-add-to-group"),
                )
                item(
                    text = "Block from ${state.workspaceName}…",
                    supportingText = "Beats every group, role, link and share",
                    danger = true,
                    leadingIcon = { Icon(GroupsSymbols.Block, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = {
                        open = false
                        state.askBlock(member.userId, name, organizationBlockable = state.organization?.administers == true)
                    },
                    modifier = Modifier.testTag("member-block"),
                )
            }
        }
        GroupMenu(state, member.userId, name, expanded = groupMenu, onDismiss = { groupMenu = false })
    }
}

/**
 * The group menu (§1.6): "Groups of <workspace>" and "<organization> groups" (those the caller manages; every one for
 * the organization's admins); groups the person is in read "In it" and are disabled, SSO groups "From Okta: change it
 * there". Picking one adds the person at once, with Undo.
 */
@Composable
internal fun GroupMenu(state: MembersGroupsState, userId: String, name: String, expanded: Boolean, onDismiss: () -> Unit) {
    val (own, organizationGroups) = state.groupMenuChoices()
    val inIt = state.memberDetails[userId]?.groups?.map { it.group.id }?.toSet() ?: state.member(userId)?.viaGroups?.map { it.id }?.toSet().orEmpty()
    HikiMenu(expanded = expanded, onDismissRequest = onDismiss) {
        fun io.hiki.app.ui.menu.HikiMenuGroupScope.groupItem(group: GroupSummary) {
            val sso = ssoProvider(group)
            item(
                text = groupLabel(group.name, group.scope),
                supportingText = if (sso != null) "From $sso: change it there" else memberCount(group.memberCount),
                trailingText = if (group.id in inIt) "In it" else null,
                enabled = group.id !in inIt && sso == null,
                onClick = {
                    onDismiss()
                    state.addMemberToGroup(userId, name, group)
                },
                modifier = Modifier.testTag("group-menu-${group.id}"),
            )
        }
        if (own.isNotEmpty()) group(label = "Groups of ${state.workspaceName}") { own.forEach { groupItem(it) } }
        if (organizationGroups.isNotEmpty()) group(label = "${state.organization?.name ?: "Organization"} groups") { organizationGroups.forEach { groupItem(it) } }
        if (own.isEmpty() && organizationGroups.isEmpty()) group { item(text = "No groups yet", enabled = false, onClick = {}) }
    }
}

@Composable
private fun BlockedRow(state: MembersGroupsState, blocked: BlockedSummary, index: Int, count: Int, now: Long) {
    val name = blocked.name.ifBlank { blocked.username }
    val organizationBlock = state.isOrganizationBlock(blocked.userId)
    val by = blocked.blockedByName?.let { " by ${firstName(it)}" }.orEmpty()
    val date = io.hiki.app.identity.dayAndMonth(blocked.blockedAt, io.hiki.app.identity.civilDate(now).first)
    val what = if (organizationBlock) "Blocked from all of ${state.organization?.name ?: "the organization"}$by, $date" else "Blocked$by, $date"
    ShareListRow(
        index = index,
        count = count,
        headline = name,
        tags = { PersonTags(you = false, guest = false, blocked = true) },
        supporting = AnnotatedString(
            listOfNotNull(
                "@${blocked.username}",
                what,
                // §1.1: "Engineering: group access ignored" (the server names the groups for the scope's admins only).
                blocked.groups.takeIf { it.isNotEmpty() }?.let { groups -> "${groups.joinToString(", ") { it.name }}: group access ignored" },
                blocked.note?.let { "“$it”" },
            ).joinToString(" · "),
        ),
        leading = { PersonAvatar(name) },
        trailing = {
            if (organizationBlock && state.organization?.administers != true) {
                io.hiki.app.sharing.ShareTooltip("Only ${state.organization?.name}’s owners and admins unblock this") {
                    Icon(GroupsSymbols.Lock, contentDescription = "Only ${state.organization?.name}’s owners and admins unblock this", modifier = Modifier.size(20.dp))
                }
            } else {
                RowTextButton("Unblock", { state.unblock(blocked.userId, name) }, Modifier.testTag("unblock-${blocked.username}"))
            }
        },
        tall = true,
        modifier = Modifier.testTag("blocked-${blocked.username}"),
    )
}

// ---------------------------------------------------------------------------------------------------------------
// Groups (§1.2)

@Composable
private fun GroupsTabContent(state: MembersGroupsState) {
    val response = state.groups
    if (response == null) {
        PageMessage(if (state.loadError != null) state.loadError!! else "Loading groups…", Modifier.testTag("groups-loading"), error = state.loadError != null)
        return
    }
    // ui-agents.md §1: New group sits in its section's head (Add, the page action, gives any group a role here).
    GroupHead("Groups of ${state.workspaceName}", Modifier.testTag("groups-own-head")) {
        if (response.canCreate) HeadTextButton("New group", GroupsSymbols.GroupAdd, { state.dialog = GroupsDialog.NewGroup }, Modifier.testTag("groups-new"))
    }
    if (response.own.isEmpty()) {
        PageMessage(if (response.canCreate) "No groups yet. New group makes one." else "No groups yet.", Modifier.padding(bottom = 8.dp).testTag("groups-own-empty"))
    } else {
        ConnectedList(Modifier.testTag("groups-own")) {
            response.own.forEachIndexed { index, group -> GroupListRow(state, group, index, response.own.size) }
        }
    }
    val organizationName = state.organization?.name ?: "Organization"
    Section {
        GroupHead("$organizationName groups with access here", modifier = Modifier.testTag("groups-organization-head"))
        if (response.organization.isEmpty()) {
            PageMessage("None yet. Add gives one of $organizationName’s groups a role here.", Modifier.testTag("groups-organization-empty"))
        } else {
            ConnectedList(Modifier.testTag("groups-organization")) {
                response.organization.forEachIndexed { index, group -> GroupListRow(state, group, index, response.organization.size) }
            }
        }
        InfoNote("$organizationName’s admins and each group’s managers change who’s in an $organizationName group. Add one here with Add.")
    }
}

@Composable
private fun GroupListRow(state: MembersGroupsState, group: GroupWithRole, index: Int, count: Int) {
    val sso = ssoProvider(group.group)
    val agents = state.mayAddAgents(group)
    ShareListRow(
        index = index,
        count = count,
        headline = group.group.name,
        tags = if (sso != null || agents) ({
            if (sso != null) SsoTag(sso)
            if (agents) AgentsTag()
        }) else null,
        supporting = AnnotatedString(groupRowSupport(group, state.workspaceName)),
        leading = { GroupAvatar() },
        trailing = { GroupRoleControl(state, group) },
        onClick = { state.openGroupPage(group.group.id) },
        tall = true,
        modifier = Modifier.testTag("group-row-${group.group.id}"),
    )
}

/**
 * A group's role here (ui-agents.md §1: every group row, workspace groups included): Admin, Editor, Viewer, No role,
 * the May add agents toggle, then Delete group… (a workspace group) or Remove from the workspace (the server's group).
 */
@Composable
internal fun GroupRoleControl(state: MembersGroupsState, group: GroupWithRole, modifier: Modifier = Modifier.endOverhang(4.dp)) {
    if (!state.canAdminister) {
        LevelButton(roleLabel(group.role), onClick = null, modifier = modifier)
        return
    }
    var open by remember { mutableStateOf(false) }
    val name = group.group.name
    val workspaceGroup = isWorkspaceGroup(group.group)
    Box(modifier) {
        LevelButton(roleLabel(group.role), onClick = { open = true }, testTag = "group-role-${group.group.id}")
        HikiMenu(expanded = open, onDismissRequest = { open = false }) {
            group(label = "$name in ${state.workspaceName}") {
                for (role in WorkspaceRoles + listOf<String?>(null)) {
                    item(
                        text = roleLabel(role),
                        supportingText = if (role == null) "Only the pages shared with $name" else roleDescription(role),
                        selected = role == group.role,
                        onClick = {
                            open = false
                            state.setGroupRole(group, role)
                        },
                        modifier = Modifier.testTag("group-role-${role ?: "none"}"),
                    )
                }
            }
            group {
                val admin = group.role == "admin"
                item(
                    text = "May add agents",
                    supportingText = if (admin) AGENTS_ALWAYS else "Its members’ own agents",
                    trailingText = if (state.mayAddAgents(group)) "On" else "Off",
                    enabled = !admin,
                    leadingIcon = { Icon(GroupsSymbols.SmartToy, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = {
                        open = false
                        state.setMayAddAgents(AccessHolder.Group(group.group.id), name, !state.mayAddAgents(group))
                    },
                    modifier = Modifier.testTag("group-agents-toggle"),
                )
            }
            group {
                if (workspaceGroup) {
                    item(
                        text = "Delete group…",
                        supportingText = "It exists only in ${state.workspaceName}",
                        danger = true,
                        leadingIcon = { Icon(GroupsSymbols.Delete, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = {
                            open = false
                            state.askDeleteGroup(group.group.id)
                        },
                        modifier = Modifier.testTag("group-delete-here"),
                    )
                } else {
                    // `DELETE /w/{id}/groups/{groupId}`: its role and every share and type grant here go (What changes first).
                    item(
                        text = "Remove from ${state.workspaceName}",
                        supportingText = "Its role and every page shared with it here",
                        danger = true,
                        leadingIcon = { Icon(GroupsSymbols.GroupRemove, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = {
                            open = false
                            state.askRemoveGroupHere(group)
                        },
                        modifier = Modifier.testTag("group-remove"),
                    )
                }
            }
        }
    }
}
