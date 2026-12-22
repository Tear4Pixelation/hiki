package io.hiki.app.groups

import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.WorkspaceAccessChange

/*
 * The app-side models of M9.2 and M9.3 (hiki/docs/accounts.md "Decided by the user, 2026-11-19" 15–18; screens in
 * hiki/docs/ui-agents.md §1–§2): who may add agents, the one Add for people and groups, and Who has access of a
 * personal workspace. The screens read only these: `HttpGroupsBackend` maps the server's DTOs (core
 * `WorkspaceAccessWire.kt`, `mayAddAgents` on members, groups and invite links) onto them, the test stub fills them
 * directly.
 */

/** Someone or something with access here: a person, a group, or (M9.4) an agent. */
sealed interface AccessHolder {
    data class Person(val userId: String) : AccessHolder
    data class Group(val groupId: String) : AccessHolder
    data class Agent(val agentId: String) : AccessHolder
}

/**
 * Who may add their own agents in this workspace ("May add agents", decision 17), besides its Admins, who always may
 * (the screens show them on without asking): people and groups by id, and the invite links that give it.
 */
data class AgentPermissions(
    val people: Set<String> = emptySet(),
    val groups: Set<String> = emptySet(),
    val inviteLinks: Set<String> = emptySet(),
)

/** One pick of the Add dialog (ui-agents.md §1): a person (by id, or an exact [username] to look up) or a group. */
sealed interface AddPick {
    val name: String

    /** [guest]: not in the server's organization yet (the Guest tag). */
    data class Person(val userId: String?, val username: String, override val name: String, val guest: Boolean = false) : AddPick

    data class Group(val group: GroupSummary) : AddPick {
        override val name: String get() = group.name
    }
}

/**
 * The Add dialog's request: everyone in [picks] gets [role] here (`admin`, `editor`, `viewer`; null: No role, "only
 * pages shared with them") and, unless it is Admin, [mayAddAgents].
 */
data class AddRequest(val picks: List<AddPick>, val role: String?, val mayAddAgents: Boolean)

/**
 * What an Add did, for its Undo: [undo] is the server's list of what each person and group had before (sent back
 * unchanged through [GroupsBackend.setWorkspaceAccess]); null when the backend gives none (the screens then undo call by
 * call).
 */
data class AddResult(val undo: List<WorkspaceAccessChange>? = null)

/**
 * An agent with access in this workspace (M9.4/M9.6; empty until agents exist): a member page's "<name>’s agents
 * here" and the Agents of Who has access. [level] is its highest level (`edit`, `view`); [wholeWorkspace] for an
 * owner's agent with workspace-level access in a personal workspace; [onlyPageTitle] names the page when it has one;
 * [ownerUserId] is whose it is (M9.6: the agents seam answers it, so a member page can pick that member's agents).
 */
data class AgentHere(
    val agentId: String,
    val name: String,
    val ownerName: String,
    val yours: Boolean,
    val level: String?,
    val pageCount: Int,
    val wholeWorkspace: Boolean = false,
    val onlyPageTitle: String? = null,
    val ownerUserId: String? = null,
)

/** A person with access to pages of a personal workspace ("3 pages, 1 editable"; [guest]: not on the server's organization). */
data class PersonWithAccess(val userId: String, val username: String, val name: String, val guest: Boolean, val pagesVisible: Int, val pagesEditable: Int)

/** A group with access to pages of a personal workspace: the server's groups and the owner's own ("Family"). */
data class GroupWithAccess(val group: GroupSummary, val pageCount: Int)

/** Who has access of a personal workspace (ui-agents.md §2): people, groups and agents with access to any page. */
data class WhoHasAccess(
    val people: List<PersonWithAccess> = emptyList(),
    val groups: List<GroupWithAccess> = emptyList(),
    val agents: List<AgentHere> = emptyList(),
)

/** The refusal reason a backend answers where its server has no route yet (the agents parts until M9.4). */
internal const val NOT_AVAILABLE_YET: String = "notAvailableYet"

/** True for a group of this workspace (in a personal workspace: the owner's own group, "Your group"). */
internal fun isWorkspaceGroup(group: GroupSummary): Boolean = group.scope.kind == "workspace"
