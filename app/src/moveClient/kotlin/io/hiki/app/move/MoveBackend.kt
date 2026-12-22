package io.hiki.app.move

/*
 * This file and HttpMoveBackend.kt are Compose-free (source dir `app/src/moveClient`): the app's commonMain compiles them,
 * and so does the server's jvmTest, whose MoveClientEndToEndTest drives the real client against a hosted test server.
 *
 * The seam between the Move dialog and the cross-workspace move API (hiki/docs/move-across-workspaces.md §2.3, §3.3,
 * §4.4, §7, §8; decisions of 2026-11-24). The dialog, the snackbar, link forwarding and the workspace's "Agents allowed"
 * switch talk only to [MoveBackend]. Signed-in hosted workspaces get [HttpMoveBackend] (provided in `HikiApp`); local-only
 * workspaces and servers without accounts get none: [LocalMoveBackend] is null and the dialog offers only this
 * workspace. Tests use the in-memory `StubMoveBackend` (test sources).
 *
 * Moving inside the open workspace stays the outbox operation `page.move` (the shell's own actions, Ctrl+Z); only a
 * destination in another workspace goes through this seam.
 */

/** What leaving the open workspace is for the caller: Move (its admins and owners, a personal workspace's owner) or Copy (members). */
enum class MoveVerb { Move, Copy }

/** A workspace of the picker: the open one or one the caller may add pages to (never someone else's personal workspace). */
data class MoveWorkspace(
    val id: String,
    val name: String,
    /** A personal workspace (the field and menu show the **Personal** tag). */
    val personal: Boolean,
    /** The caller's role there, shown at the end of its menu item: `owner`, `admin` or `editor`. */
    val role: String,
)

/** The picker's content (`GET /api/v1/move-targets?from=…`). */
data class MoveTargets(
    val source: MoveWorkspace,
    /** Workspaces the picks may go to (where the caller can add pages), in the switcher's order. */
    val others: List<MoveWorkspace>,
    /** Move for admins and owners of the source (personal: its owner), Copy for members of a shared workspace. */
    val verbOut: MoveVerb,
    /** Other workspaces are offered online only (the server moves the pages). */
    val online: Boolean = true,
    /** Why no other workspace is offered for these picks (shown as the field's support line), or null. */
    val unavailableReason: String? = null,
)

/** One page of another workspace's destination list (`GET /w/{id}/moves/destinations`): only pages the caller can see. */
data class DestinationPage(
    val id: String,
    /** Null at the top level, and for a visible page whose parent is hidden (a root, as in the sidebar's projection). */
    val parentId: String?,
    val title: String,
    val iconKey: String?,
    /** The page's `n:tags`. */
    val tags: List<String> = emptyList(),
    /** Edit on the page: it may get subpages, so it is a destination. */
    val canAddSubpages: Boolean = true,
)

/** Another workspace's pages in tree order, whether the caller may add pages at its top level, and this device's recents there. */
data class DestinationTree(
    val pages: List<DestinationPage>,
    val canCreateTopLevel: Boolean,
    /** This device's recently opened pages of that workspace, newest first (device-local, for the Recently opened sort). */
    val recentPageIds: List<String> = emptyList(),
)

/** A move or copy of [rootPageIds] (with their subpages) under [parentId] (null: the top level) of [targetWorkspaceId]. */
data class MoveRequest(
    val sourceWorkspaceId: String,
    val rootPageIds: List<String>,
    val targetWorkspaceId: String,
    val parentId: String?,
    val verb: MoveVerb,
)

/** A subject on the moved pages as the share dialog shows it to the caller. */
data class MoveSubject(
    val id: String,
    val kind: SubjectKind,
    val name: String,
    /** The second line: "Member of Ontic", "Guest", "Ontic group · 12 people", "Jan’s agent · Reading list and 3 subpages". */
    val note: String,
    /** The level as the share dialog words it: "Can edit", "Can view", "Full access". */
    val level: String,
)

enum class SubjectKind { Person, Group, Link, Agent }

/** The agents pop-up (§4.4): every agent that can't come along. */
data class AgentConflict(
    /** The target's "Agents allowed" is off ("Agents aren’t allowed in X"); false: each agent has its own reason ("Agents can’t come along"). */
    val workspaceDisallows: Boolean,
    val agents: List<MoveSubject>,
)

/** The share pop-up (§7, edge case 32): the caller can't share in the target, so these entries can't come along. */
data class ShareConflict(val subjects: List<MoveSubject>)

/** A workspace or personal group on the moved pages (it doesn't exist in the target, §4.3). */
data class WorkspaceGroupShare(val group: MoveSubject, val memberCount: Int)

enum class GroupChoice { ShareWithEachPerson, Remove }

enum class TypeChoice { UseTheirs, BringCopy, KeepAsProperties }

/** One of the three choices for a type (§3.1); a choice the caller can't use is disabled with its reason. */
data class TypeOption(
    val choice: TypeChoice,
    /** The line under the group while this choice is picked ("Adds “Book 2” to Ontic Labs’s types, with its 4 properties."). */
    val explanation: String,
    val enabled: Boolean = true,
    val disabledReason: String? = null,
)

/** A type the moved pages use, with its choices and the recommended default (§3.1, D6). */
data class TypeResolution(
    val typeId: String,
    val name: String,
    val iconKey: String?,
    /** "2 pages use it · Ontic Labs has a type “Book” too". */
    val summary: String,
    val options: List<TypeOption>,
    val default: TypeChoice,
    /** The name a brought copy gets in the target ("Book 2"); null: [name]. */
    val copyName: String? = null,
    /** The target's type of the same name ("Use theirs"), as the target spells it; null: none. */
    val targetTypeName: String? = null,
)

enum class SavedViewKind { Table, Board }

/**
 * A saved view of the review's "Saved views" (§3.2, the wire's `SavedViewPlan`). [tabPages] > 0: moved database blocks
 * show it as a tab (the first on [tabPageTitle]), [otherPages] pages staying here show it too; 0: a view of the type
 * [typeId] that comes along only when that type's choice isn't Keep as page properties.
 */
data class MoveSavedView(
    val id: String,
    val name: String,
    val kind: SavedViewKind,
    val tabPages: Int = 0,
    val tabPageTitle: String? = null,
    val otherPages: Int = 0,
    val typeId: String? = null,
    val typeName: String? = null,
) {
    val isTypeView: Boolean get() = tabPages == 0
}

enum class GainKind { Members, Admins, Owner }

/** Who gains access in the target (the review's "Gain access"). */
data class MoveGain(val kind: GainKind, val title: String, val supporting: String, val level: String)

enum class NoteKind { Database, Links, Undo, Info }

/** A "Good to know" line of the review; `**bold**` parts are drawn in `onSurface`. */
data class MoveNote(val kind: NoteKind, val text: String)

/** `POST …/moves/preview` (§2.3): everything the conflict pop-ups and the review show. */
data class MovePreview(
    /** Sealed by the server; the commit answers [MoveCall.Changed] when anything relevant changed since. */
    val planToken: String,
    /** The destination card's second line: "“Reading list” and its 3 subpages · links to them keep working". */
    val summary: String,
    val agentConflict: AgentConflict? = null,
    val shareConflict: ShareConflict? = null,
    /** People, server groups and links that keep their access. */
    val keeps: List<MoveSubject> = emptyList(),
    val workspaceGroups: List<WorkspaceGroupShare> = emptyList(),
    /** Agents that come along. */
    val agents: List<MoveSubject> = emptyList(),
    val gains: List<MoveGain> = emptyList(),
    val types: List<TypeResolution> = emptyList(),
    /** The review's "Saved views" (hidden when empty). */
    val savedViews: List<MoveSavedView> = emptyList(),
    /** The caller may add saved views in the target: "Bring copies of saved views" can be on. */
    val mayCopySavedViews: Boolean = false,
    val notes: List<MoveNote> = emptyList(),
)

/** The caller's answers: conflicts removed (else the pop-ups cancel the move), group and type choices. */
data class MoveChoices(
    val removeAgents: Boolean = false,
    val removeShares: Boolean = false,
    val groups: Map<String, GroupChoice> = emptyMap(),
    val types: Map<String, TypeChoice> = emptyMap(),
    /** "Bring copies of saved views" (the commit's `bringSavedViews`); false whenever the preview doesn't allow it. */
    val bringSavedViews: Boolean = true,
)

/** What happened to one type (the snackbar says it: used theirs / brought a copy / kept as page properties). */
data class TypeOutcome(val name: String, val choice: TypeChoice)

/** A finished move or copy (`MoveResult`). */
data class MoveResult(
    val moveId: String,
    val verb: MoveVerb,
    val targetWorkspaceId: String,
    val targetWorkspaceName: String,
    /** The roots in the target (a copy's new ids); Open opens the first. */
    val rootPageIds: List<String>,
    val typeOutcomes: List<TypeOutcome> = emptyList(),
    /** Undo is offered until then (10 minutes after the move, decided 2026-11-24). */
    val undoUntilEpochMillis: Long,
)

/** Where a page lives when it isn't in the open workspace (link forwarding, §3.3). */
data class PageLocation(val workspaceId: String, val workspaceName: String)

/** A call's outcome. */
sealed interface MoveCall<out Value> {
    data class Done<Value>(val value: Value) : MoveCall<Value>

    /** 409 `moveChanged`: preview again ("Something changed: check again"). */
    data object Changed : MoveCall<Nothing>

    /** The target has no room (§3.5): "Not enough storage in Ontic Labs (needs 3.2 MB)". */
    data class QuotaExceeded(val needed: String?) : MoveCall<Nothing>

    /** No connection: nothing was moved. */
    data object Offline : MoveCall<Nothing>

    /** Refused (403/404 as A19, too many pages, undo too late): [message] is shown as it is. */
    data class Refused(val message: String) : MoveCall<Nothing>
}

/** The cross-workspace move API as the UI needs it. Every function is safe to call from the UI's coroutine scope. */
interface MoveBackend {
    /** The picker for moving [rootPageIds] out of the open workspace named [sourceWorkspaceName] (`GET /move-targets`). */
    suspend fun moveTargets(sourceWorkspaceName: String, rootPageIds: List<String>): MoveTargets

    /** The `n:tags` of the open workspace's pages, by page id (the Tags filter over this workspace). */
    suspend fun localPageTags(): Map<String, List<String>>

    /** Another workspace's destination list (`GET /w/{id}/moves/destinations`) with this device's recents there. */
    suspend fun destinations(workspaceId: String): MoveCall<DestinationTree>

    /** What moving would change (`POST …/moves/preview`); the app flushes its outbox first. */
    suspend fun preview(request: MoveRequest): MoveCall<MovePreview>

    /** Moves or copies (`POST …/moves`) with the preview's [planToken] and the caller's [choices]. */
    suspend fun commit(request: MoveRequest, planToken: String, choices: MoveChoices): MoveCall<MoveResult>

    /** The snackbar's Undo (`POST …/moves/{id}/undo`): moves it back (a copy: deletes the copy), within 10 minutes. */
    suspend fun undo(moveId: String): MoveCall<Unit>

    /** Link forwarding (`GET /api/v1/pages/{id}/location`): the workspace where the caller can open [pageId], or null (hidden and missing alike). */
    suspend fun locate(pageId: String): PageLocation?

    /** Switches to [workspaceId] and opens [pageId] there (the snackbar's Open, "Open in <workspace>"). */
    suspend fun openIn(workspaceId: String, pageId: String)

    /**
     * The name of [workspaceId] from the account's workspace list (the "Moved to <workspace>" notice), or null when it
     * isn't known (the notice then says "another workspace").
     */
    suspend fun workspaceName(workspaceId: String): String? = null

    /** [workspaceId]'s "Agents allowed" (`GET /w/{id}/settings/agents`, §4.4); null: unknown (offline, no route, another server). */
    suspend fun agentsAllowed(workspaceId: String): Boolean?

    /** Turns [workspaceId]'s "Agents allowed" on or off (its Admins only). */
    suspend fun setAgentsAllowed(workspaceId: String, allowed: Boolean): MoveCall<Unit>
}
