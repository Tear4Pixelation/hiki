package io.hiki.app.groups

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.sharing.ConnectedList
import io.hiki.app.sharing.GroupAvatar
import io.hiki.app.sharing.GroupHead
import io.hiki.app.sharing.InlineTextButton
import io.hiki.app.sharing.PersonAvatar
import io.hiki.app.sharing.ShareBanner
import io.hiki.app.sharing.ShareBannerTone
import io.hiki.app.sharing.ShareListRow
import io.hiki.app.sharing.ShareTag
import io.hiki.app.sharing.TagTone

/*
 * Settings → Who has access, the page of a personal workspace in place of Members & Groups (hiki/docs/ui-agents.md
 * §2, M9.2): the banner "Personal workspace: you share pages, not the whole workspace." with Create a shared
 * workspace, then People, Groups (the server's and the owner's own, New group) and Agents (hidden while there are
 * none) with their page counts. No role buttons: a row opens the Pages dialog; the owner's own group opens its page.
 */

@Composable
internal fun WhoHasAccessPage(state: MembersGroupsState, compact: Boolean) {
    val access = state.whoHasAccess
    GroupsPageHead(
        title = MembersGroupsState.WHO_HAS_ACCESS,
        subtitle = whoHasAccessSubtitle(state.workspaceName, access),
        compact = compact,
    )
    ShareBanner(
        "Personal workspace: you share pages, not the whole workspace.",
        GroupsSymbols.LockPerson,
        ShareBannerTone.Info,
        modifier = Modifier.padding(bottom = 24.dp).testTag("who-banner"),
        actions = { InlineTextButton("Create a shared workspace", state::createSharedWorkspace, Modifier.testTag("who-create-shared")) },
    )
    when {
        access == null && state.loadError != null -> PageMessage(state.loadError!!, Modifier.testTag("who-error"), error = true)
        access == null -> PageMessage("Loading…", Modifier.testTag("who-loading"))
        else -> WhoHasAccessSections(state, access)
    }
}

@Composable
private fun WhoHasAccessSections(state: MembersGroupsState, access: WhoHasAccess) {
    Section(first = true) {
        GroupHead("People", Modifier.testTag("who-people-head"))
        if (access.people.isEmpty()) {
            PageMessage("Nobody yet. Share a page from its Share button.", Modifier.testTag("who-people-empty"))
        } else {
            ConnectedList(Modifier.testTag("who-people")) {
                access.people.forEachIndexed { index, person ->
                    val name = person.name.ifBlank { person.username }
                    ShareListRow(
                        index = index,
                        count = access.people.size,
                        headline = name,
                        tags = if (person.guest) ({ PersonTags(you = false, guest = true) }) else null,
                        supporting = AnnotatedString("@${person.username} · ${pagesWithEditable(person.pagesVisible, person.pagesEditable)}"),
                        leading = { PersonAvatar(name) },
                        trailing = { Icon(GroupsSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { state.openPages(AccessHolder.Person(person.userId), name) },
                        tall = true,
                        modifier = Modifier.testTag("who-person-${person.username}"),
                    )
                }
            }
        }
    }
    Section {
        GroupHead("Groups", Modifier.testTag("who-groups-head")) {
            if (state.groups?.canCreate != false) HeadTextButton("New group", GroupsSymbols.GroupAdd, { state.dialog = GroupsDialog.NewGroup }, Modifier.testTag("who-new-group"))
        }
        if (access.groups.isEmpty()) {
            PageMessage("No groups yet. New group makes one of your own, like Family.", Modifier.testTag("who-groups-empty"))
        } else {
            ConnectedList(Modifier.testTag("who-groups")) {
                access.groups.forEachIndexed { index, entry ->
                    val group = entry.group
                    val own = isWorkspaceGroup(group)
                    val sso = ssoProvider(group)
                    ShareListRow(
                        index = index,
                        count = access.groups.size,
                        headline = group.name,
                        tags = if (sso != null) ({ SsoTag(sso) }) else null,
                        supporting = AnnotatedString(listOf(personalScopeName(group), memberCount(group.memberCount), pageCount(entry.pageCount)).joinToString(" · ")),
                        leading = { GroupAvatar() },
                        trailing = { Icon(GroupsSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        // The owner's own group opens its page; the server's group lists its pages here.
                        onClick = { if (own) state.openGroupPage(group.id) else state.openPages(AccessHolder.Group(group.id), group.name) },
                        tall = true,
                        modifier = Modifier.testTag("who-group-${group.id}"),
                    )
                }
            }
        }
        groupsNote(access)?.let { InfoNote(it, Modifier.testTag("who-groups-note")) }
    }
    if (access.agents.isNotEmpty()) {
        Section {
            GroupHead("Agents", Modifier.testTag("who-agents-head"))
            ConnectedList(Modifier.testTag("who-agents")) {
                access.agents.forEachIndexed { index, agent ->
                    ShareListRow(
                        index = index,
                        count = access.agents.size,
                        headline = agent.name,
                        tags = { ShareTag("Agent", TagTone.Secondary) },
                        supporting = AnnotatedString("${agentOwnerText(agent)} · ${agentReachText(agent)}"),
                        leading = { AgentAvatar() },
                        trailing = { Icon(GroupsSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { state.openPages(AccessHolder.Agent(agent.agentId), agent.name) },
                        tall = true,
                        modifier = Modifier.testTag("who-agent-${agent.agentId}"),
                    )
                }
            }
            InfoNote("Only your own agents reach a personal workspace. Manage them and their keys in Account → Agents.", icon = GroupsSymbols.SmartToy)
        }
    }
    InfoNote("Change who has a page from its Share button.", Modifier.padding(top = 16.dp).testTag("who-share-note"), icon = GroupsSymbols.Share)
}

/**
 * The note under Groups: the server's groups follow their membership ("Engineering follows Ontic’s membership: people
 * who join it get your pages, people who leave lose them."), the owner's own are theirs alone.
 */
internal fun groupsNote(access: WhoHasAccess): String? {
    val server = access.groups.map { it.group }.filter { !isWorkspaceGroup(it) }
    val own = access.groups.map { it.group }.filter(::isWorkspaceGroup)
    val parts = buildList {
        server.firstOrNull()?.let { first ->
            val names = if (server.size == 1) first.name else "${first.name} and the server’s other groups"
            add("$names ${if (server.size == 1) "follows" else "follow"} ${first.scope.name}’s membership: people who join get your pages, people who leave lose them.")
        }
        if (own.isNotEmpty()) add("${own.joinToString(" and ") { it.name }} ${if (own.size == 1) "is" else "are"} yours alone.")
    }
    return parts.joinToString(" ").ifEmpty { null }
}
