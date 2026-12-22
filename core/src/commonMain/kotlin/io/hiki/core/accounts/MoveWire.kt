package io.hiki.core.accounts

import kotlinx.serialization.Serializable

/*
 * JSON wire types of moving and copying pages to another workspace of the same server (docs/move-across-workspaces.md,
 * the API in docs/move-api.md). Shared by the server's routes and the app's `MoveBackend` seam.
 *
 * The flow, as the Move dialog runs it:
 *
 * 1. `GET /api/v1/move-targets?from=<sourceWorkspaceId>&roots=<id,id>` → [MoveTargetsResponse]: the workspace dropdown
 *    (only workspaces the caller may add pages to), and whether the picks may be moved or only copied.
 * 2. `GET /api/v1/w/{targetWorkspaceId}/moves/destinations` → [MoveDestinationsResponse]: the destination list in a
 *    workspace that isn't open on the device (only pages the caller can see there).
 * 3. `POST /api/v1/w/{sourceWorkspaceId}/moves/preview` with [MovePreviewRequest] → [MovePreview]: conflicts (the
 *    pop-ups), the review's lists and the type choices, plus a `planToken`.
 * 4. `POST /api/v1/w/{sourceWorkspaceId}/moves` with [MoveCommitRequest] → [MoveResult]: the snackbar (and the type
 *    toast). Refusals: 409 `moveChanged` (preview again), 409 `conflictsUnresolved`, 413 `quotaExceeded`, 413
 *    `moveTooLarge`, 503 `busy` (another move is running; retry), 403 `readOnly` + reason, 404 as everywhere (A19).
 * 5. `POST /api/v1/moves/{moveId}/undo` → [MoveUndoResult]: the snackbar's Undo, the mover only, within 10 minutes.
 * 6. `GET /api/v1/pages/{pageId}/location` → [PageLocation]: link forwarding ("Open in Ontic Labs").
 *
 * Every answer is computed for the caller within what the caller may see. A workspace, page, person or group the caller
 * can't see never appears, and hidden and missing read the same (404).
 */

/** Values of [MovePreviewRequest.mode], [MovePreview.mode] and [MoveResult.mode]. */
object MoveModes {
    /** The rows leave the source and enter the target with the same ids; undoable for 10 minutes. */
    const val MOVE: String = "move"

    /** A copy with new ids is created in the target; the original stays. No undo (the copy is an ordinary subtree). */
    const val COPY: String = "copy"
}

/**
 * Why moving (or copying) isn't offered for the picks or a target ([MoveTargetsResponse.moveUnavailable],
 * [MoveTargetsResponse.copyUnavailable], refusal reasons of 403 answers). The UI words them; the server never says
 * more than these.
 */
object MoveRefusalReasons {
    /** Not Full on a root or on a page of its subtree (the same words whether that subpage is visible or not). */
    const val NEEDS_FULL_ACCESS: String = "needsFullAccess"

    /** A shared workspace: only its Admins move pages out. Members may copy instead ([MoveModes.COPY]). */
    const val ADMINS_ONLY_MOVE_OUT: String = "adminsOnlyMoveOut"

    /** The destination doesn't take new pages from the caller (no Edit on the parent, no CreateTopLevel). */
    const val CANNOT_ADD_HERE: String = "cannotAddHere"

    /** A root is trashed, a description page, or a picked page sits inside another pick. */
    const val NOT_MOVABLE: String = "notMovable"

    /** Moves need a connection (the app answers this itself while offline). */
    const val OFFLINE: String = "offline"
}

/** Values of [MovePreviewRequest]'s and refusals' error codes beyond the usual `readOnly`/`notPossible`. */
object MoveErrors {
    /** 409: something relevant changed since the preview; preview again and show "Something changed: check again". */
    const val MOVE_CHANGED: String = "moveChanged"

    /** 409: [MoveCommitRequest] left a conflict without a resolution. */
    const val CONFLICTS_UNRESOLVED: String = "conflictsUnresolved"

    /** 413: the target lacks the room ([MovePreview.bytes] below its quota, no grace). */
    const val QUOTA_EXCEEDED: String = "quotaExceeded"

    /** 413: more than [MoveLimits.MAX_PAGES] pages or [MoveLimits.MAX_BYTES] bytes: "Move fewer pages at once". */
    const val MOVE_TOO_LARGE: String = "moveTooLarge"

    /** 503: another move is running on this server; retry in a moment. */
    const val BUSY: String = "busy"

    /** 409 on undo: the 10 minutes are over, or the pages changed so much they can't go back ("Move back" instead). */
    const val UNDO_EXPIRED: String = "undoExpired"
}

/** Server limits of one move or copy (design §2.2, proposed and measured in B2). */
object MoveLimits {
    const val MAX_PAGES: Int = 2_000
    const val MAX_BYTES: Long = 64L * 1024 * 1024

    /** How long the snackbar's Undo works (decision 7). */
    const val UNDO_WINDOW_MILLIS: Long = 10L * 60 * 1000
}

// ---------------------------------------------------------------------------------------------------------------
// 1. The workspace dropdown

/**
 * `GET /api/v1/move-targets?from=<sourceWorkspaceId>&roots=<id,id>`: where the picks may go.
 *
 * [targets] lists only workspaces of the caller's own `GET /workspaces` where they may add pages somewhere (a page
 * with Edit, or the top level), excluding the source and **excluding other people's personal workspaces** (decision
 * 10). The caller's own personal workspace is listed when it isn't the source.
 *
 * Which mode applies is decided by the source and the picks, not the target: [moveUnavailable] null means "Move"
 * works, [copyUnavailable] null means "Copy to…" works. In a shared workspace a non-admin with Full gets
 * `moveUnavailable = adminsOnlyMoveOut` and `copyUnavailable = null`: the dialog then says "Copy to…".
 * Both non-null: the dropdown shows only "This workspace" with the reason as its note.
 *
 * Example: `{"targets":[{"workspaceId":"…","name":"Ontic Labs","role":"editor"}],"moveUnavailable":"adminsOnlyMoveOut"}`
 */
@Serializable
data class MoveTargetsResponse(
    /** The source workspace as the picker's first group shows it ("This workspace"), with the caller's role there. */
    val source: MoveTarget,
    val targets: List<MoveTarget>,
    /** Null when the picks may be moved; else a [MoveRefusalReasons] value. */
    val moveUnavailable: String? = null,
    /** Null when the picks may be copied; else a [MoveRefusalReasons] value. */
    val copyUnavailable: String? = null,
    /**
     * Roots that can't go anywhere (`{rootId, reason}`), for the bulk dialog's "1 of 4 is skipped" line. Only roots
     * the caller can see; ids of the request only.
     */
    val skippedRoots: List<SkippedRoot> = emptyList(),
)

/** One workspace in the dropdown. */
@Serializable
data class MoveTarget(
    val workspaceId: String,
    val name: String,
    /** The caller's own personal workspace (the "Personal" tag). */
    val personal: Boolean = false,
    /** The caller's role there for the trailing label: `owner` (their personal workspace), `admin`, `editor`, …. */
    val role: String? = null,
    val icon: WorkspaceIcon? = null,
    val organizationName: String? = null,
    /** False when the caller may add pages only under some shared page there (no top level). */
    val canCreateTopLevel: Boolean = false,
    /** False when "Agents allowed" is off there (decision 4): the dialog may hint before the preview. */
    val agentsAllowed: Boolean = true,
)

/** A pick that can't be moved or copied, with a [MoveRefusalReasons] value. */
@Serializable
data class SkippedRoot(val rootId: String, val reason: String)

// ---------------------------------------------------------------------------------------------------------------
// 2. The destination list in the target

/**
 * `GET /api/v1/w/{targetWorkspaceId}/moves/destinations`: the pages the caller can **see** in the target, as the
 * sidebar shows them to them (a visible page whose parent is hidden is a root, A15). Only for workspaces listed in
 * [MoveTargetsResponse.targets]; others answer 404.
 */
@Serializable
data class MoveDestinationsResponse(
    /** Whether "Top level" is a valid destination. */
    val canCreateTopLevel: Boolean,
    /** In tree order (parents before children, siblings by position). Trashed and description pages are absent. */
    val pages: List<MoveDestination>,
)

/** One row of the destination list. */
@Serializable
data class MoveDestination(
    val pageId: String,
    /** Null for a top-level page **or** a page whose parent the caller can't see. */
    val parentId: String? = null,
    val title: String,
    val icon: String? = null,
    /** The page's `n:tags` for the tag filter. */
    val tags: List<String> = emptyList(),
    /** Edit or more here: the page can take the moved pages as subpages. Rows without it are shown, not choosable. */
    val canAddSubpages: Boolean = false,
)

// ---------------------------------------------------------------------------------------------------------------
// 3. Preview

/** Where the pages go: [parentId] null is the top level; [afterPageId] null puts them first among the siblings. */
@Serializable
data class MoveDestinationRef(
    val workspaceId: String,
    val parentId: String? = null,
    val afterPageId: String? = null,
)

/** `POST /api/v1/w/{sourceWorkspaceId}/moves/preview`. */
@Serializable
data class MovePreviewRequest(
    /** [MoveModes]: `move` or `copy`. */
    val mode: String,
    /** The picked pages (one, or the roots of a multiselect). Each brings its whole subtree. */
    val roots: List<String>,
    val destination: MoveDestinationRef,
)

/**
 * The answer of a preview: everything the conflict pop-ups and the review need. Nothing has moved yet.
 *
 * - [conflicts]: entries that can't come along as they are. Each must get a resolution in [MoveCommitRequest] (the
 *   pop-ups do that: "Remove agents", "Remove shares"). Empty: straight to the review.
 * - [keeps], [gains], [loses]: the review's lists.
 * - [types]: one per type the moved pages use, with its default; the review shows only those whose default loses
 *   structure ([TypePlan.lossy]).
 * - [notes]: "Good to know" keys ([MoveNotes]).
 */
@Serializable
data class MovePreview(
    /** Sealed by the server; pass it back unchanged in [MoveCommitRequest]. */
    val planToken: String,
    val mode: String,
    /** The pages that will move or be copied, trashed descendants included, counting only pages the caller sees. */
    val pageCount: Int,
    /** Root titles for the headline ("Move “Reading list” to…"), in request order. */
    val rootTitles: List<String>,
    val targetName: String,
    /** The destination's title for the card ("Ontic Labs › Research"); null for the top level. */
    val destinationTitle: String? = null,
    /** False when "Agents allowed" is off in the target: the agents pop-up's headline "Agents aren't allowed in …". */
    val agentsAllowedInTarget: Boolean = true,
    val conflicts: List<MoveConflict> = emptyList(),
    /** People, groups, links and the members cap that come along unchanged (or re-interpreted: the members cap). */
    val keeps: List<MoveSubjectSummary> = emptyList(),
    /** Agents (and the Agents row) that come along. */
    val agents: List<MoveSubjectSummary> = emptyList(),
    /** Who gains access by the move (target members by role, its admins). Counts, never names of hidden people. */
    val gains: List<MoveGain> = emptyList(),
    /** Who loses access (source members, type grant holders), as counts within what the caller can see. */
    val loses: List<MoveLoss> = emptyList(),
    val types: List<TypePlan> = emptyList(),
    /**
     * The tab views of [savedViews] (those with `tabPages > 0`): how many become views of their block only when they
     * aren't copied (the switch off, or no right to create views there, [mayCopySavedViews] false).
     */
    val savedViewsBecomeLocal: Int = 0,
    /**
     * The review's "Saved views" (move-across-workspaces.md §3.2): the saved views the moved database blocks show as
     * tabs, then the self-contained saved views of the types that come along. Empty: the section isn't shown.
     */
    val savedViews: List<SavedViewPlan> = emptyList(),
    /** Whether the caller may add saved views in the target (`EditSavedViews`); false: "Bring copies" is off and disabled. */
    val mayCopySavedViews: Boolean = false,
    val notes: List<String> = emptyList(),
    /** What the move adds to the target's storage, as the quota check counts it: the rows, their images and their iterations. */
    val bytes: Long = 0,
    val skippedRoots: List<SkippedRoot> = emptyList(),
)

/** Values of [MoveConflict.kind]: what kind of entry can't come along. */
object MoveConflictKinds {
    /** An agent entry. [MoveConflict.reason] is one of [MoveAgentReasons]. Resolution: `remove`. */
    const val AGENT: String = "agent"

    /** The page's Agents row (cap) that the mover may not set there. Resolution: `remove`. */
    const val AGENTS_ROW: String = "agentsRow"

    /** A person, server group or "Everyone in <org>" the mover may not share with there. Resolution: `remove`. */
    const val CANNOT_SHARE: String = "cannotShare"

    /** A server guest, and the target doesn't allow guests. Resolution: `remove`. */
    const val GUESTS_OFF: String = "guestsOff"

    /** A share link whose audience isn't allowed there, or the mover may not create links there. Resolution: `remove`. */
    const val LINK: String = "link"

    /** The members cap the mover may not set there ("Visible to every member of …"). Resolution: `remove`. */
    const val MEMBERS_CAP: String = "membersCap"

    /**
     * A workspace or personal group that doesn't exist in the target (decision 5). Resolutions: `shareWithEach`
     * (default) or `remove`. Members who can't be shared with show as their own [CANNOT_SHARE]/[GUESTS_OFF] conflicts.
     */
    const val WORKSPACE_GROUP: String = "workspaceGroup"
}

/** Values of [MoveConflict.reason] for [MoveConflictKinds.AGENT]. */
object MoveAgentReasons {
    /** "Agents allowed" is off in the target (decision 4). */
    const val AGENTS_OFF: String = "agentsOff"

    /** The agent's owner may not add agents there. */
    const val OWNER_MAY_NOT_ADD: String = "ownerMayNotAdd"

    /** The destination's inherited Agents row is No access. */
    const val AGENTS_ROW_NONE: String = "agentsRowNone"

    /** The agent's level would be above its owner's there. */
    const val ABOVE_OWNER: String = "aboveOwner"

    /** The owner has no access there at all: the entry would be inert. */
    const val OWNER_NO_ACCESS: String = "ownerNoAccess"
}

/** Values of [MoveChoice.resolution]. */
object MoveResolutions {
    const val REMOVE: String = "remove"
    const val SHARE_WITH_EACH: String = "shareWithEach"
}

/**
 * One conflict, for the pop-ups. [subject] is shown as the share dialog would show it to the caller on the source
 * page. [pageCount] is how many moved pages carry the entry ("Reading list and 3 subpages").
 */
@Serializable
data class MoveConflict(
    val kind: String,
    val subject: MoveSubjectSummary,
    /** [MoveAgentReasons] for agents; null otherwise. */
    val reason: String? = null,
    val pageCount: Int = 1,
    /** [MoveResolutions] the caller may pick, first = default. */
    val resolutions: List<String> = listOf(MoveResolutions.REMOVE),
    /** For [MoveConflictKinds.WORKSPACE_GROUP]: how many members would get their own entry. */
    val memberCount: Int? = null,
)

/**
 * A subject as the caller may see it. [kind] and [id] are the [SubjectRef] (pass them back in [MoveChoice]);
 * [name] is the display name, [detail] a second line ("Jan's agent", "Guest", "Anyone with the link").
 */
@Serializable
data class MoveSubjectSummary(
    val subject: SubjectRef,
    val name: String,
    val detail: String? = null,
    /** The level the entry carries (`view`, `edit`, `full`, `none`). */
    val level: String,
)

/** Values of [MoveGain.kind] and [MoveLoss.kind]. */
object MoveAudienceKinds {
    /** Target members by role ("Members of Ontic Labs can edit"). [MoveGain.level] is their baseline. */
    const val TARGET_MEMBERS: String = "targetMembers"

    /** Target admins ("Admins of Ontic Labs can always see and manage it"). */
    const val TARGET_ADMINS: String = "targetAdmins"

    /** Source members who see it through the workspace (count of people the caller can see in the members list). */
    const val SOURCE_MEMBERS: String = "sourceMembers"

    /** Holders of type grants in the source ("4 people who see every Book lose these pages"). */
    const val TYPE_GRANT_HOLDERS: String = "typeGrantHolders"

    /** Agents with a workspace-level grant only in the source. */
    const val WORKSPACE_AGENTS: String = "workspaceAgents"
}

/** Who gains access. [count] null when not countable for the caller (e.g. admins). */
@Serializable
data class MoveGain(val kind: String, val level: String? = null, val count: Int? = null)

/** Who loses access, as a count within what the caller may see. */
@Serializable
data class MoveLoss(val kind: String, val count: Int)

/** Values of [TypePlan.choice], [TypeOption.choice] and [TypeOutcome.outcome] (decision 6). */
object TypeChoices {
    /** The target has a type of that name: values are re-keyed to it by property name and kind. */
    const val USE_THEIRS: String = "useTheirs"

    /** The definition is inserted in the target (same ids on a move, new ids on a copy; "Book 2" on a name clash). */
    const val BRING_COPY: String = "bringCopy"

    /** Memberships are dropped; every value becomes an own property of the page. */
    const val KEEP_AS_PROPERTIES: String = "keepAsProperties"
}

/** Values of [TypeOption.unavailable]. */
object TypeChoiceReasons {
    /** "Only people who can edit types in <target> can bring a type". */
    const val NEEDS_SCHEMA_EDIT: String = "needsSchemaEdit"

    /** The target has no type of that name. */
    const val NO_SUCH_TYPE: String = "noSuchType"
}

/**
 * One type the moved pages use (closed over value types), with the default choice per decision 6 and the options.
 * [lossy] true when the default drops structure (some values become own properties): the review lists it.
 */
@Serializable
data class TypePlan(
    val typeId: String,
    val name: String,
    val icon: String? = null,
    val pageCount: Int,
    /** The default choice (decision 6). */
    val choice: String,
    val options: List<TypeOption>,
    /** The target's type of the same name, if any ("Ontic Labs has a type “Book” too"). */
    val targetTypeName: String? = null,
    /** The name a brought copy gets there ("Book 2" when another "Book" exists). */
    val copyName: String? = null,
    /** How many properties the type brings (the explanation "with its 4 properties"). */
    val propertyCount: Int = 0,
    /** Properties of this type that have no match in the target's type (for "Use theirs"): "Rating has no match". */
    val unmatchedProperties: List<String> = emptyList(),
    val lossy: Boolean = false,
)

/**
 * One saved view of the review's "Saved views". [tabPages]: moved pages whose database blocks show it as a tab (0: it
 * comes only as a view of [typeId]); [otherPages]: pages staying in the source that show it too ("and 2 other pages").
 * The outcome follows the commit: with [MoveCommitRequest.bringSavedViews] (and [MovePreview.mayCopySavedViews]) a copy
 * goes to the target, the source keeps its own; else a tab view becomes a view of its block only and a type's view
 * stays. A type's view comes along only when [typeId]'s choice isn't [TypeChoices.KEEP_AS_PROPERTIES].
 */
@Serializable
data class SavedViewPlan(
    val savedViewId: String,
    val name: String,
    /** `table` or `board` ([io.hiki.core.databases.ViewKind]'s serial names). */
    val kind: String,
    val tabPages: Int = 0,
    /** The first moved page showing it as a tab ("a tab on “Reading list”"); null for a type's view. */
    val tabPageTitle: String? = null,
    val otherPages: Int = 0,
    /** For a type's view (and a tab view that reads one type): the type whose choice decides whether it can come. */
    val typeId: String? = null,
    /** The name of [typeId] ("a view of Book"). */
    val typeName: String? = null,
)

/** One option of a [TypePlan]; [unavailable] null when the caller may pick it, else a [TypeChoiceReasons] value. */
@Serializable
data class TypeOption(val choice: String, val unavailable: String? = null)

/** Values of [MovePreview.notes] ("Good to know"). */
object MoveNotes {
    /** A moved database block's query names types by name; it now shows the target's pages of that type. */
    const val DATABASE_QUERIES_RERESOLVE: String = "databaseQueriesReresolve"

    /** Links between the moved pages and the source keep working only for people who can see both. */
    const val LINKS_FORWARD: String = "linksForward"

    /** Undo moves it back; Ctrl+Z doesn't. (Move only.) */
    const val UNDO_NOT_CTRL_Z: String = "undoNotCtrlZ"

    /** A workspace group was expanded: later group changes won't apply. */
    const val GROUP_EXPANDED: String = "groupExpanded"

    /** Copy: the copy gets new ids; links to the originals keep pointing at the originals. */
    const val COPY_NEW_IDS: String = "copyNewIds"
}

// ---------------------------------------------------------------------------------------------------------------
// 4. Commit

/** One conflict's resolution: the conflict's subject and a [MoveResolutions] value. */
@Serializable
data class MoveChoice(val subject: SubjectRef, val resolution: String)

/** The caller's pick for one type: a [TypeChoices] value. */
@Serializable
data class TypeChoiceRequest(val typeId: String, val choice: String)

/**
 * `POST /api/v1/w/{sourceWorkspaceId}/moves`. [roots], [mode] and [destination] must equal the preview's; [planToken]
 * is the preview's. Every conflict needs a [MoveChoice]; types without a [TypeChoiceRequest] take their default.
 */
@Serializable
data class MoveCommitRequest(
    val planToken: String,
    val mode: String,
    val roots: List<String>,
    val destination: MoveDestinationRef,
    val choices: List<MoveChoice> = emptyList(),
    val types: List<TypeChoiceRequest> = emptyList(),
    /** The agents pop-up's "Remove agents": every `agent` and `agentsRow` conflict is resolved `remove`. */
    val removeAgents: Boolean = false,
    /** The share pop-up's "Remove shares": every `cannotShare`, `guestsOff`, `link` and `membersCap` conflict is resolved `remove`. */
    val removeShares: Boolean = false,
    /** The review's "Bring copies of saved views" ([SavedViewPlan]); ignored (false) without [MovePreview.mayCopySavedViews]. */
    val bringSavedViews: Boolean = true,
)

/**
 * The answer of a done move or copy: the snackbar ("Moved “Reading list” to Ontic Labs" · Open · Undo) and the type
 * toast ([types]).
 */
@Serializable
data class MoveResult(
    /** The undo token for [MoveModes.MOVE]; also the audit's move id. */
    val moveId: String,
    val mode: String,
    val targetWorkspaceId: String,
    val targetWorkspaceName: String = "",
    /** The roots' ids **in the target** (new ids for a copy, or for a clashing page): "Open" opens the first. */
    val rootIds: List<String>,
    val pageCount: Int,
    /** What happened per type, for the toast ("Book: used Ontic Labs' type"; "Rating: kept as a page property"). */
    val types: List<TypeOutcome> = emptyList(),
    /** Entries removed by the caller's choices, by [MoveConflictKinds] kind. */
    val removed: Map<String, Int> = emptyMap(),
    /** Moved pages whose id already existed in the target and got a new one (decision 1); usually 0. */
    val renumberedPages: Int = 0,
    /** Epoch millis until which [moveId] can be undone (a move goes back; a copy goes to the target's trash). */
    val undoUntil: Long? = null,
    /** Saved views copied into the target, and tab views that became views of their block only. */
    val savedViewsCopied: Int = 0,
    val savedViewsMadeLocal: Int = 0,
)

/** One type's outcome: a [TypeChoices] value; [targetTypeName] the type the pages now have there ("Book 2"). */
@Serializable
data class TypeOutcome(
    val typeId: String,
    val name: String,
    val outcome: String,
    val targetTypeId: String? = null,
    val targetTypeName: String? = null,
    /** Values that became own properties ("Rating"). */
    val releasedProperties: List<String> = emptyList(),
)

// ---------------------------------------------------------------------------------------------------------------
// 5. Undo

/**
 * `POST /api/v1/moves/{moveId}/undo`, within [MoveLimits.UNDO_WINDOW_MILLIS], the mover only (others and unknown ids
 * read 404; too late 409 [MoveErrors.UNDO_EXPIRED]). A **move** goes back to its old parent and position and gets back
 * what the move removed (agents, shares, links); entries that can't be set any more aren't restored: [notRestored]
 * counts them ("Moved back; 1 share couldn't be restored"). A **copy** goes to the target's trash ("Deleted the copy").
 */
@Serializable
data class MoveUndoResult(
    val sourceWorkspaceId: String,
    val rootIds: List<String>,
    val restored: Int,
    val notRestored: Int = 0,
)

// ---------------------------------------------------------------------------------------------------------------
// 6. Link forwarding

/**
 * `GET /api/v1/pages/{pageId}/location`: the workspace where the caller can view the page ("Open in Ontic Labs").
 * 404 (byte-identical to a page that doesn't exist) when they can't view it anywhere. Rate limited.
 */
@Serializable
data class PageLocation(val workspaceId: String, val workspaceName: String)

// ---------------------------------------------------------------------------------------------------------------
// 7. "Agents allowed" (decision 4)

/**
 * `GET /api/v1/w/{id}/settings/agents` (members) and `PUT` the same body (Admins; 403 `readOnly` +
 * `needsWorkspaceAdmin` otherwise): whether agents may have access in the workspace at all.
 */
@Serializable
data class AgentsAllowedSetting(val allowed: Boolean)
