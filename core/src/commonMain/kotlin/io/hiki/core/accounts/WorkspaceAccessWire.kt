package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * The JSON of M9.2 and M9.3 (docs/accounts.md "Decided by the user, 2026-11-19", items 15–18; ui-agents.md §1, §2):
 * one Add for people and groups with a role and "May add agents", its Undo, and the personal workspace's "Who has
 * access" listing. Roles are `admin`, `editor`, `viewer`, or null for **No role** ("Only pages shared with them").
 */

/**
 * The workspace-level access of one person or group: what an Add gives, and what its Undo restores.
 * [kind] is [SubjectKinds.USER] or [SubjectKinds.GROUP]; [id] the user's or group's id.
 * [role] `admin`, `editor`, `viewer`, or null for No role (a person keeps only the pages shared with them; a group keeps
 * its page entries); [mayAddAgents] their own "May add agents" switch (Admins have it anyway).
 */
@Serializable
data class WorkspaceAccessChange(
    val kind: String,
    val id: String,
    val role: String? = null,
    val mayAddAgents: Boolean = false,
)

/**
 * `POST /api/v1/w/{id}/members/add` (workspace Admins of a **shared** workspace; ui-agents.md §1 "One Add"): gives every
 * picked person ([people], user ids from the picker) and group ([groups]: this workspace's groups and the server
 * organization's) [role] (null: No role) and [mayAddAgents], **as one** batch. For people outside the organization the
 * rules of `POST …/members` apply: they join as its guests (403 `readOnly` + `guestsNotAllowed` when it allows none;
 * making them members is People → Make member / Add people, 2026-12-01). Nobody gets an invitation. At most [WorkspaceAccessLimits.MAX_SUBJECTS_PER_ADD] subjects.
 *
 * Answers [AddToWorkspaceResponse]. Refusals: 404 for an unknown or unusable person or group (or a caller who isn't a
 * member); 403 `readOnly` + `needsWorkspaceAdmin`; 409 `notPossible` + `personalWorkspace` in a personal workspace
 * (accounts.md 15: no Add there); 400 `invalidRole` / `invalidRequest`. Audited (`workspace.memberAdded`,
 * `group.roleSet`, `workspace.mayAddAgentsSet`).
 *
 * The owner and the organization's implicit Admins keep their implicit role (they are skipped, listed in
 * [AddToWorkspaceResponse.skipped]).
 */
@Serializable
data class AddToWorkspaceRequest(
    val people: List<String> = emptyList(),
    val groups: List<String> = emptyList(),
    val role: String? = null,
    val mayAddAgents: Boolean = false,
)

/**
 * The answer of [AddToWorkspaceRequest]: the members list after it ([members]), what each subject has now ([applied])
 * and the **Undo** ([undo]): what each had before, to send back unchanged to `POST /api/v1/w/{id}/members/set`
 * ([SetWorkspaceAccessRequest]; previewable with `POST …/members/set/preview`). [skipped] are user ids left alone
 * (the owner, implicit Admins).
 */
@Serializable
data class AddToWorkspaceResponse(
    val members: MembersResponse,
    val applied: List<WorkspaceAccessChange>,
    val undo: List<WorkspaceAccessChange>,
    val skipped: List<String> = emptyList(),
)

/**
 * `POST /api/v1/w/{id}/members/set` (workspace Admins of a shared workspace): sets exactly these roles and switches **as
 * one** batch (the Add's Undo; also usable to change several rows at once). A person with role null loses their stored
 * role (their page shares stay); a group with role null loses its workspace role (its page entries stay). Answers
 * [MembersResponse]; refusals as [AddToWorkspaceRequest]. People outside the organization are not admitted here (Undo
 * only lowers): giving one a role answers 404.
 */
@Serializable
data class SetWorkspaceAccessRequest(val changes: List<WorkspaceAccessChange>)

/**
 * `POST /api/v1/w/{id}/members/add/preview` [AddToWorkspaceRequest] and `POST /api/v1/w/{id}/members/set/preview`
 * [SetWorkspaceAccessRequest] answer `AccessPreviewResponse` (What changes, counted within the caller's view): the
 * caller's own row and one row per affected person (the people picked and the members of the groups picked).
 */
object WorkspaceAccessLimits {
    /** People and groups in one Add or Set. */
    const val MAX_SUBJECTS_PER_ADD: Int = 50
}

/** One page someone or something holds in "Who has access" (the row's **Pages** dialog). */
@Serializable
data class HolderPage(
    val pageId: String,
    /** The page's title; null for a page without one ("Untitled"). */
    val title: String? = null,
    /** Their resolved level on it: `view`, `comment`, `edit`, `full`. */
    val level: String,
    /** True when an entry on this page names them (or their group) itself; false when inherited from a parent page. */
    val explicit: Boolean = false,
)

/**
 * A person in "Who has access" (ui-agents.md §2 People: "3 pages, 1 editable"). [guest] tags someone outside the
 * server's organization. [pages] lists what they reach, for the Pages dialog.
 */
@Serializable
data class HolderPerson(
    val userId: String,
    val username: String,
    val name: String,
    val pageCount: Int,
    val editableCount: Int,
    val guest: Boolean = false,
    /** The groups through which they reach pages here ("via Engineering"); empty for direct shares only. */
    val viaGroups: List<GroupRef> = emptyList(),
    val pages: List<HolderPage> = emptyList(),
)

/**
 * A group in "Who has access" (ui-agents.md §2 Groups): the server's groups ("Engineering · Ontic · 12 members ·
 * 2 pages", [GroupSummary.scope] kind `org`) and the owner's personal groups ("Family · Your group", kind `workspace`).
 * [pageCount] and [editableCount] are what the group itself reaches (its entries and what they inherit down).
 * [memberCount] is always given; [GroupSummary] says nothing about members beyond the count (GR7: the member list is the
 * group page's, `GET /api/v1/groups/{id}`, for those who may see it).
 */
@Serializable
data class HolderGroup(
    val group: GroupSummary,
    val pageCount: Int,
    val editableCount: Int,
    val pages: List<HolderPage> = emptyList(),
)

/**
 * An agent in "Who has access" (ui-agents.md §2 Agents: "Claude · Your agent · Can edit on 4 pages", "Sorting bot ·
 * Whole workspace"). Filled since M9.4.
 */
@Serializable
data class HolderAgent(
    val agentId: String,
    val name: String,
    val ownerUserId: String,
    val ownerName: String,
    val pageCount: Int,
    val editableCount: Int,
    /** A role-like workspace-level grant (the owner's own agents only, accounts.md 15). */
    val wholeWorkspace: Boolean = false,
    /** The workspace-level grant's level (`view`, `edit`) when [wholeWorkspace] (M9.4). */
    val wholeWorkspaceLevel: String? = null,
    /** The pages it reaches, after every cap, for the Pages dialog (M9.4). */
    val pages: List<HolderPage> = emptyList(),
    /** True for the caller's own agent ("Your agent"). */
    val yours: Boolean = false,
)

/**
 * `GET /api/v1/w/{id}/access/holders` (workspace Admins: in a personal workspace its owner; ui-agents.md §2 "Who has
 * access"): the people, groups and agents with access to any page here, each with the number of pages and how many are
 * editable. Members by role are not listed (that is `GET …/members`); in a personal workspace nobody but the owner has
 * one. Answers 404 to non-members, 403 `readOnly` + `needsWorkspaceAdmin` to other members.
 *
 * Sharing personal pages with the server's groups always works (accounts.md 16; M9.7 removed M9.2's setting that could
 * turn it off, and with it the field `personalGroupSharing`).
 */
@Serializable
data class AccessHoldersResponse(
    val people: List<HolderPerson>,
    val groups: List<HolderGroup>,
    val agents: List<HolderAgent> = emptyList(),
    val personal: Boolean = false,
)

/**
 * `GET /api/v1/w/{id}/access/holders/users/{userId}/pages` and `…/access/holders/groups/{groupId}/pages` (who may read
 * [AccessHoldersResponse]): one holder's **Pages** dialog, the same rows as [HolderPerson.pages] / [HolderGroup.pages].
 * 404 for someone or a group with no page here. Agents' pages come with M9.4.
 */
@Serializable
data class HolderPagesResponse(val pages: List<HolderPage>, val pageCount: Int, val editableCount: Int)

