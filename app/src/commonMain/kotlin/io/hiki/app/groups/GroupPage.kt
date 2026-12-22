package io.hiki.app.groups

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.identity.IdentityText
import io.hiki.app.sharing.ConnectedList
import io.hiki.app.sharing.GroupHead
import io.hiki.app.sharing.LeadTile
import io.hiki.app.sharing.PersonAvatar
import io.hiki.app.sharing.PlaceAvatar
import io.hiki.app.sharing.ShareBanner
import io.hiki.app.sharing.ShareBannerTone
import io.hiki.app.sharing.ShareIconButton
import io.hiki.app.sharing.ShareListRow
import io.hiki.app.sharing.ShareText
import io.hiki.app.sharing.TileTone
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.accounts.GroupDetail
import io.hiki.core.accounts.GroupMemberSummary
import io.hiki.core.accounts.GroupWithRole

/*
 * A group's page in Settings (hiki/docs/ui-groups.md §1.3): the crumb back to Members & Groups, the group's name, its
 * scope and size; Add people and More (Rename, Make it an <organization> group…, Delete group) for managers; Members
 * (Remove with Undo), Managers (+ Add a manager), "Where <group> has access" with "And places you can't see", the
 * danger zone. SSO groups are read-only (the `sync_lock` banner); callers who don't manage it get the lock note.
 */

@Composable
internal fun GroupPage(state: MembersGroupsState, groupId: String, compact: Boolean) {
    LaunchedEffect(groupId) {
        state.ensureLoaded()
        state.loadGroup(groupId)
    }
    val detail = state.groupDetails[groupId]
    val error = state.pageErrors[groupId]
    val summary = detail?.summary ?: state.groupSummary(groupId)
    val name = summary?.name ?: "Group"
    val sso = summary?.let(::ssoProvider)
    val organizationGroup = summary != null && summary.scope.kind != "workspace"
    val scopeName = summary?.scope?.name ?: state.workspaceName
    GroupsPageHead(
        title = name,
        subtitle = summary?.let { group ->
            val base = when {
                sso != null -> "${group.scope.name} group from $sso · ${memberCount(group.memberCount)}"
                organizationGroup -> "${group.scope.name} group · ${memberCount(group.memberCount)}"
                else -> "Group in ${group.scope.name} · ${memberCount(group.memberCount)}"
            }
            // §1.3: "· created by Mira Kovač, 4 November" (not for SSO groups: the provider made them).
            val created = detail?.takeIf { sso == null }?.let { known ->
                val by = known.createdByName?.let { "created by $it" }
                val on = known.createdAt?.let { io.hiki.app.identity.dayAndMonth(it, io.hiki.app.identity.civilDate(kotlin.time.Clock.System.now().toEpochMilliseconds()).first) }
                when {
                    by != null && on != null -> "$by, $on"
                    by != null -> by
                    on != null -> "created $on"
                    else -> null
                }
            }
            listOfNotNull(base, created).joinToString(" · ")
        },
        compact = compact,
        crumb = state.pageName,
        onCrumb = state::backToList,
        actions = if (detail != null && (detail.canEditMembers || detail.canManage || detail.canDelete || detail.canPromote)) {
            { GroupActions(state, detail, sso != null) }
        } else {
            null
        },
    )
    when {
        error != null -> PageMessage(error, Modifier.testTag("group-error"), error = true)
        detail == null -> PageMessage("Loading…", Modifier.testTag("group-loading"))
        else -> GroupSections(state, detail, name, scopeName, sso, organizationGroup)
    }
}

/** Add people (tonal) and the 40 dp More menu (§1.3). */
@Composable
private fun GroupActions(state: MembersGroupsState, detail: GroupDetail, sso: Boolean) {
    val name = detail.summary.name
    if (detail.canEditMembers && !sso) {
        PageAction("Add people", GroupsSymbols.PersonAdd, { state.dialog = GroupsDialog.AddPeople(detail.summary.id, name) }, Modifier.testTag("group-add-people"))
    }
    val renamable = detail.canManage && !sso
    // GR-M7: a provider-linked group's managers see the edits disabled, each with the reason (ui-groups.md §1.3, §3.2).
    if (sso && (detail.canManage || detail.canDelete)) {
        val provider = ssoProvider(detail.summary) ?: "the identity provider"
        var open by remember { mutableStateOf(false) }
        Box {
            ShareIconButton(GroupsSymbols.MoreVert, "More", { open = true }, modifier = Modifier.testTag("group-more"))
            HikiMenu(expanded = open, onDismissRequest = { open = false }) {
                group(label = "Synced from $provider") {
                    item(text = "Rename", supportingText = "From $provider: change it there", enabled = false, onClick = {}, modifier = Modifier.testTag("group-rename-locked"))
                    item(text = "Add people", supportingText = "From $provider: add them there", enabled = false, onClick = {}, modifier = Modifier.testTag("group-add-locked"))
                    item(
                        text = "Delete group",
                        supportingText = "Linked to $provider: it can't be deleted while it syncs",
                        enabled = false,
                        onClick = {},
                        leadingIcon = { Icon(GroupsSymbols.Delete, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        modifier = Modifier.testTag("group-delete-locked"),
                    )
                }
            }
        }
        return
    }
    if (renamable || detail.canPromote || detail.canDelete) {
        var open by remember { mutableStateOf(false) }
        Box {
            ShareIconButton(GroupsSymbols.MoreVert, "More", { open = true }, modifier = Modifier.testTag("group-more"))
            HikiMenu(expanded = open, onDismissRequest = { open = false }) {
                group {
                    if (renamable) {
                        item(text = "Rename", onClick = {
                            open = false
                            state.dialog = GroupsDialog.Rename(detail.summary.id, name)
                        }, modifier = Modifier.testTag("group-rename"))
                    }
                    if (detail.canPromote && detail.summary.scope.kind == "workspace") {
                        item(
                            text = "Make it an ${state.organization?.name ?: "organization"} group…",
                            supportingText = "Anyone in ${state.organization?.name ?: "the organization"} can then share with it",
                            onClick = {
                                open = false
                                state.promoteGroup(detail.summary.id)
                            },
                            modifier = Modifier.testTag("group-promote"),
                        )
                    }
                }
                if (detail.canDelete) {
                    group {
                        item(
                            text = "Delete group",
                            danger = true,
                            leadingIcon = { Icon(GroupsSymbols.Delete, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = {
                                open = false
                                state.askDeleteGroup(detail.summary.id)
                            },
                            modifier = Modifier.testTag("group-delete"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupSections(state: MembersGroupsState, detail: GroupDetail, name: String, scopeName: String, sso: String?, organizationGroup: Boolean) {
    val groupId = detail.summary.id
    if (sso != null) {
        ShareBanner(
            "$name comes from $sso. Its name and members change there; who it reaches is set in Hiki.",
            GroupsSymbols.SyncLock,
            ShareBannerTone.Info,
            modifier = Modifier.padding(bottom = 24.dp).testTag("group-sso-banner"),
        )
    }
    // ui-agents.md §1: the group's role here and May add agents (shared workspaces; a personal one has no roles).
    if (!state.personal) {
        val here = state.groups?.let { response -> (response.own + response.organization).firstOrNull { it.group.id == groupId } }
            ?: GroupWithRole(detail.summary, role = null)
        Section(first = true) {
            GroupHead("In ${state.workspaceName}", Modifier.testTag("group-here-head"))
            ConnectedList(Modifier.testTag("group-here")) {
                ShareListRow(
                    index = 0,
                    count = 2,
                    headline = "Role",
                    supporting = AnnotatedString(here.role?.let(::roleDescription) ?: "Only the pages shared with $name"),
                    leading = { LeadTile(GroupsSymbols.Badge) },
                    trailing = { GroupRoleControl(state, here) },
                    modifier = Modifier.testTag("group-here-role"),
                )
                AgentsSwitchRow(
                    1, 2,
                    admin = here.role == "admin",
                    on = state.mayAddAgents(here),
                    onToggle = if (state.canAdminister) ({ state.setMayAddAgents(AccessHolder.Group(groupId), name, !state.mayAddAgents(here)) }) else null,
                    support = "${name}’s members’ own AI agents can be invited to pages they can edit",
                    withTile = true,
                    modifier = Modifier.testTag("group-agents"),
                )
            }
            InfoNote("Every member of $name gets these, unless they have more in other ways.")
        }
    }
    val members = detail.members
    Section(first = state.personal) {
        if (sso != null) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = 26.dp).padding(start = 16.dp, end = 16.dp, bottom = 6.dp)) {
                Text("Members", style = IdentityText.groupHeader(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(" · from $sso", style = IdentityText.note(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            GroupHead("Members", Modifier.testTag("group-members-head"))
        }
        when {
            members == null -> PageMessage("Only ${name}’s managers and the admins see who’s in it.", Modifier.testTag("group-members-hidden"))
            members.isEmpty() -> PageMessage("Nobody yet." + if (detail.canEditMembers && sso == null) " Add people puts someone in it." else "", Modifier.testTag("group-members-empty"))
            else -> ConnectedList(Modifier.testTag("group-members")) {
                members.forEachIndexed { index, member ->
                    GroupMemberRow(state, detail, member, index, members.size, removable = detail.canEditMembers && sso == null)
                }
            }
        }
    }
    val managers = detail.managers
    if (sso == null && managers != null) {
        Section {
            GroupHead("Managers")
            val canChange = detail.canManage
            val count = managers.size + if (canChange) 1 else 0
            ConnectedList(Modifier.testTag("group-managers")) {
                managers.forEachIndexed { index, manager ->
                    val managerName = manager.name.ifBlank { manager.username }
                    val you = manager.username == state.myUsername
                    ShareListRow(
                        index = index,
                        count = count,
                        headline = managerName,
                        tags = if (you) ({ PersonTags(you = true, guest = false) }) else null,
                        supporting = AnnotatedString("@${manager.username}"),
                        leading = { PersonAvatar(managerName) },
                        trailing = if (canChange && !you) ({ RowTextButton("Remove", { state.removeManager(groupId, manager.userId) }, Modifier.testTag("group-manager-remove-${manager.username}")) }) else null,
                        tall = true,
                        modifier = Modifier.testTag("group-manager-${manager.username}"),
                    )
                }
                if (canChange) {
                    ShareListRow(
                        index = count - 1,
                        count = count,
                        headline = "Add a manager",
                        leading = { LeadTile(GroupsSymbols.PersonAdd) },
                        onClick = { state.dialog = GroupsDialog.AddPeople(groupId, name, managers = true) },
                        modifier = Modifier.testTag("group-add-manager"),
                    )
                }
            }
            InfoNote(
                if (organizationGroup) "Managers add and remove members. Owners and admins of $scopeName always can."
                else "Managers add and remove members. Admins of $scopeName always can.",
            )
        }
    }
    val reach = state.groupReaches[groupId]
    if (reach != null) {
        Section {
            GroupHead("Where $name has access")
            val count = reach.entries.size + if (reach.hidden) 1 else 0
            if (count == 0) {
                PageMessage("Nowhere yet. Share a page with $name, or give it a role.", Modifier.testTag("group-reach-empty"))
            } else {
                ConnectedList(Modifier.testTag("group-reach")) {
                    reach.entries.forEachIndexed { index, entry ->
                        val text = reachText(entry, if (organizationGroup) "" else state.workspaceName)
                        ShareListRow(
                            index = index,
                            count = count,
                            headline = text.headline,
                            supporting = AnnotatedString(text.support),
                            leading = {
                                when (entry.kind) {
                                    "role" -> PlaceAvatar(entry.workspaceName)
                                    "type" -> LeadTile(GroupsSymbols.Category, corner = 12.dp)
                                    else -> LeadTile(GroupsSymbols.Description, corner = 12.dp)
                                }
                            },
                            trailing = { Text(text.level, style = ShareText.label(), color = MaterialTheme.colorScheme.onSurfaceVariant) },
                            tall = true,
                            modifier = Modifier.testTag("group-reach-$index"),
                        )
                    }
                    if (reach.hidden) {
                        ShareListRow(
                            index = count - 1,
                            count = count,
                            headline = "And places you can’t see",
                            leading = { LeadTile(GroupsSymbols.Lock) },
                            modifier = Modifier.testTag("group-reach-hidden"),
                        )
                    }
                }
            }
            InfoNote("Each member gets the highest level of all their routes: their own shares, their groups and their role.")
        }
    }
    if (!detail.canEditMembers && !detail.canManage && sso == null) {
        InfoNote(
            "Only ${name}’s managers and ${scopeName}’s admins change who’s in it.",
            Modifier.padding(top = 16.dp).testTag("group-lock-note"),
            icon = GroupsSymbols.Lock,
        )
    }
    if (detail.canDelete) {
        Section {
            ConnectedList(Modifier.testTag("group-danger")) {
                ShareListRow(
                    index = 0,
                    count = 1,
                    headline = "Delete group",
                    supporting = AnnotatedString("Everything shared with $name goes away. This can’t be undone"),
                    leading = { LeadTile(GroupsSymbols.Delete, TileTone.Error) },
                    onClick = { state.askDeleteGroup(groupId) },
                    tall = true,
                    modifier = Modifier.testTag("group-delete-row"),
                )
            }
        }
    }
}

@Composable
private fun GroupMemberRow(state: MembersGroupsState, detail: GroupDetail, member: GroupMemberSummary, index: Int, count: Int, removable: Boolean) {
    val memberName = member.name.ifBlank { member.username }
    val you = member.username == state.myUsername
    val groupName = detail.summary.name
    val blockedWhere = if (state.isOrganizationBlock(member.userId)) "all of ${state.organization?.name}" else state.workspaceName
    ShareListRow(
        index = index,
        count = count,
        headline = memberName,
        tags = if (you || member.isGuestHere || member.blocked) ({ PersonTags(you = you, guest = member.isGuestHere, blocked = member.blocked) }) else null,
        supporting = AnnotatedString(
            if (member.blocked) "@${member.username} · Blocked from $blockedWhere: $groupName gives ${firstName(memberName)} nothing there" else "@${member.username}",
        ),
        leading = { PersonAvatar(memberName) },
        trailing = if (removable) ({ RowTextButton("Remove", { state.removeFromGroup(detail.summary.id, member.userId, memberName, groupName) }, Modifier.testTag("group-member-remove-${member.username}")) }) else null,
        onClick = if (state.member(member.userId) != null) ({ state.openMemberPage(member.userId) }) else null,
        tall = true,
        modifier = Modifier.testTag("group-member-${member.username}"),
    )
}
