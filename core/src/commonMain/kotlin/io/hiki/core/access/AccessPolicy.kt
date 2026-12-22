package io.hiki.core.access

import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Footprint
import io.hiki.core.operations.Need

/**
 * Every capability of one principal in one workspace, derived in one place (docs/accounts.md A14): callers ask the
 * policy and never re-derive levels themselves. Pure; built over an [AccessTree] snapshot, so build a new policy after
 * the tree changes. Levels of all pages are resolved once, on first use ([resolveAll]).
 *
 * The UI uses it to disable what would be refused (a view-only page, a page-only editor's schema menus), the client
 * to pre-check an operation before queueing it ([check]), and the server's writer to authorize every change.
 *
 * Example:
 * ```
 * val policy = AccessPolicy(PrincipalFacts(setOf(Subject.User(guest)), workspaceRole = null), tree)
 * policy.canView(pageId)                 // true if shared with the guest at View or more
 * policy.canEdit(pageId)                 // false on a view-only page: the editor goes read-only
 * policy.canEditSchema(bookTypeId)       // false for a page-only editor: "Only people who can edit the type Book…"
 * policy.check(change.footprint(view))   // FootprintVerdict.Allowed, or Refused(NotFound / ReadOnly)
 * ```
 */
class AccessPolicy(
    val facts: PrincipalFacts,
    val tree: AccessTree,
    /**
     * Where [tree] and [facts] come from: the server's own state ([AccessBasis.AUTHORITATIVE]) or a device's local
     * replica of its grants, which may be stale while offline. The answers are the same either way; the basis only
     * says how far to trust them (offline editing is first-class: the UI never waits for an online check).
     */
    val basis: AccessBasis = AccessBasis.AUTHORITATIVE,
) {
    /**
     * True when the answers come from a replica that may be behind the server (offline, or not yet synced since the
     * last access change). The UI still enables what the policy allows; a refused change is explained afterwards
     * ([explainRefusedChange]). Example: show "Access as of 10:42" in the share dialog when true.
     */
    val isPossiblyStale: Boolean get() = !basis.current
    /** Every page's level for this principal. */
    val accessMap: AccessMap by lazy { resolveAll(facts, tree) }

    /** Every page's property access for this principal (A16 "Property access per share"), resolved once. */
    private val propertyAccessMap: Map<PageId, PropertyAccess> by lazy { resolvePropertyAccessAll(facts, tree, accessMap) }

    private val closure: Set<TypeId> by lazy { if (facts.isMember) emptySet() else schemaClosure(facts, tree, accessMap) }

    private val savedViews: Set<SavedViewId>? by lazy { visibleSavedViews(facts, tree, accessMap) }

    /**
     * The principal's level on [pageId] (A14): None for pages that don't exist or are hidden, Full for workspace
     * Admins. Example: `policy.level(page) == AccessLevel.View` → show the page read-only.
     */
    fun level(pageId: PageId): AccessLevel = accessMap.levelOf(pageId)

    /** May open and read the page (level ≥ View). A hidden page and a missing one both answer false (A23). */
    fun canView(pageId: PageId): Boolean = level(pageId) >= AccessLevel.View

    /** May comment (level ≥ Comment). Reserved until comments exist (G2). */
    fun canComment(pageId: PageId): Boolean = level(pageId) >= AccessLevel.Comment

    /** May change the page's title, blocks, values and memberships (level ≥ Edit). */
    fun canEdit(pageId: PageId): Boolean = level(pageId) >= AccessLevel.Edit

    /**
     * May change the page's access list (level Full): open the share dialog in edit mode, add or remove people,
     * change levels. Example: `if (!policy.canShare(page)) shareButton.readOnly()`.
     */
    fun canShare(pageId: PageId): Boolean = facts.agent == null && level(pageId) >= AccessLevel.Full

    /**
     * True if the principal has workspace access (a member, or an agent of one): property access never limits it, and
     * it may change pages' types and own properties where it can edit (A16, 2026-11-21).
     */
    val hasWorkspaceAccess: Boolean get() = facts.resolvable && facts.hasWorkspaceAccess

    /**
     * What the principal may do with [pageId]'s property values (A16 "Property access per share", 2026-11-21): Hidden
     * on pages it can't see; for members it follows the level (View → Read, Edit or Full → Edit).
     * Example: `if (policy.propertyAccess(page) == PropertyAccess.Hidden) propertyPanel.showTypesAndTagsOnly()`.
     */
    fun propertyAccess(pageId: PageId): PropertyAccess = propertyAccessMap[pageId] ?: PropertyAccess.Hidden

    /** May see the page's property values (tags are visible to everyone who sees the page). */
    fun canViewPropertyValues(pageId: PageId): Boolean = propertyAccess(pageId) >= PropertyAccess.Read

    /** May change the page's property values and tags (Edit on the page and property access Edit). */
    fun canEditPropertyValues(pageId: PageId): Boolean = canEdit(pageId) && propertyAccess(pageId) >= PropertyAccess.Edit

    /**
     * May add, remove or reorder the page's types and create own (ad-hoc) properties on it: Edit on the page and
     * workspace access. Never for guests, link holders and organization members outside the workspace.
     */
    fun canEditPageTypes(pageId: PageId): Boolean = hasWorkspaceAccess && canEdit(pageId)

    /** Whether the principal holds a workspace-wide [capability] (role based, A9). Inactive principals hold none. */
    fun has(capability: WorkspaceCapability): Boolean {
        facts.agent?.let { return agentHas(facts, it, capability) }
        return facts.resolvable && roleHas(facts.workspaceRole, capability, facts.settings)
    }

    /** May create pages at the top level of the tree (role Admin or Editor). Guests create only under pages they edit. */
    val canCreateTopLevel: Boolean get() = has(WorkspaceCapability.CreateTopLevel)

    /** May create and edit saved views (role Admin or Editor). */
    val canEditSavedViews: Boolean get() = has(WorkspaceCapability.EditSavedViews)

    /** May create new types (a type grant can't cover a type that doesn't exist yet, A20). */
    val canCreateTypes: Boolean get() = has(WorkspaceCapability.EditSchema)

    /**
     * May change type grants, members and roles (workspace Admins, A13). Example: hide the "Share type" entry when
     * false.
     */
    val canAdministerWorkspace: Boolean get() = facts.resolvable && facts.agent == null && facts.workspaceRole == WorkspaceRole.Admin

    /**
     * The principal's level on [typeId]'s definition (A16): Edit (rename, properties, choices, formulas), View (the
     * definition is visible, values editable on editable pages), or None (outside a guest's schema closure).
     */
    fun schemaLevel(typeId: TypeId): SchemaLevel = resolveSchemaLazily(facts, typeId, tree) { closure }

    /** May see the type's definition. */
    fun canViewSchema(typeId: TypeId): Boolean = schemaLevel(typeId) >= SchemaLevel.View

    /**
     * May edit the type's definition, including adding a select choice (A16: "Only people who can edit the type Book
     * can add choices"). Example: `addChoiceButton.enabled = policy.canEditSchema(property.typeId)`.
     */
    fun canEditSchema(typeId: TypeId): Boolean = schemaLevel(typeId) >= SchemaLevel.Edit

    /** May see the saved view: members all of them, others those shown on pages they can see (A16). */
    fun canViewSavedView(savedViewId: SavedViewId): Boolean = savedViews?.contains(savedViewId) ?: facts.resolvable

    /**
     * Everything the principal may do on one page, for a page header or editor. Example:
     * `val can = policy.capabilitiesOn(page); editor.readOnly = !can.edit; shareButton.visible = can.view`.
     */
    fun capabilitiesOn(pageId: PageId): PageCapabilities {
        val level = level(pageId)
        return PageCapabilities(
            level = level,
            view = level >= AccessLevel.View,
            comment = level >= AccessLevel.Comment,
            edit = level >= AccessLevel.Edit,
            share = level >= AccessLevel.Full,
            createSubpages = level >= AccessLevel.Edit && tree.descriptionOf(pageId) == null,
            possiblyStale = isPossiblyStale,
            propertyAccess = propertyAccess(pageId),
            viewPropertyValues = canViewPropertyValues(pageId),
            editPropertyValues = canEditPropertyValues(pageId),
            editPageTypes = canEditPageTypes(pageId),
        )
    }

    /**
     * Whether one [need] of a footprint is met, and if not, how a refusal reads (A19, proposed (35)): a need on
     * something the principal can't see is [Refusal.NotFound] (no detail), one it can see but not meet is
     * [Refusal.ReadOnly].
     */
    fun check(need: Need): NeedVerdict = when (need) {
        is Need.Page -> when {
            level(need.pageId) >= need.level -> NeedVerdict.Met
            canView(need.pageId) -> NeedVerdict.Unmet(Refusal.ReadOnly)
            else -> NeedVerdict.Unmet(Refusal.NotFound)
        }
        is Need.PageValues -> when {
            canEditPropertyValues(need.pageId) -> NeedVerdict.Met
            canView(need.pageId) -> NeedVerdict.Unmet(Refusal.ReadOnly)
            else -> NeedVerdict.Unmet(Refusal.NotFound)
        }
        is Need.PageShape -> when {
            canEditPageTypes(need.pageId) -> NeedVerdict.Met
            canView(need.pageId) -> NeedVerdict.Unmet(Refusal.ReadOnly)
            else -> NeedVerdict.Unmet(Refusal.NotFound)
        }
        is Need.Schema -> {
            val schema = schemaLevel(need.typeId)
            when {
                schema >= need.level -> NeedVerdict.Met
                schema >= SchemaLevel.View -> NeedVerdict.Unmet(Refusal.ReadOnly)
                else -> NeedVerdict.Unmet(Refusal.NotFound)
            }
        }
        is Need.Workspace -> if (has(need.capability)) NeedVerdict.Met else NeedVerdict.Unmet(Refusal.ReadOnly)
        is Need.SavedView -> if (canViewSavedView(need.savedViewId)) NeedVerdict.Met else NeedVerdict.Unmet(Refusal.NotFound)
        is Need.Missing -> NeedVerdict.Unmet(Refusal.NotFound)
        Need.SystemOnly -> NeedVerdict.Unmet(Refusal.SystemOnly)
        is Need.Author -> if (isAuthor(need.author)) NeedVerdict.Met else NeedVerdict.Unmet(Refusal.ReadOnly)
        Need.Person -> if (facts.agent == null && personId != null) NeedVerdict.Met else NeedVerdict.Unmet(Refusal.ReadOnly)
        is Need.AnyOf -> {
            var worst: Refusal? = null
            var met = false
            for (alternative in need.alternatives) {
                val refusal = alternative.mapNotNull { (check(it) as? NeedVerdict.Unmet)?.refusal }.minByOrNull { it.ordinal }
                if (refusal == null) {
                    met = true
                    break
                }
                // The alternative that came closest (the most revealing refusal) explains the refusal.
                if (worst == null || refusal.ordinal > worst.ordinal) worst = refusal
            }
            if (met) NeedVerdict.Met else NeedVerdict.Unmet(worst ?: Refusal.ReadOnly)
        }
    }

    /** The person this principal is (its `User` subject), or null for an agent, an anonymous link holder or nobody. */
    val personId: UserId?
        get() = if (facts.agent != null) null else facts.subjects.firstNotNullOfOrNull { (it as? Subject.User)?.userId }

    /** True when [author] names this principal (docs/comments.md §5). */
    fun isAuthor(author: io.hiki.core.comments.CommentAuthorRef): Boolean = when (author) {
        is io.hiki.core.comments.CommentAuthorRef.Person -> personId?.value == author.userId
        is io.hiki.core.comments.CommentAuthorRef.Agent ->
            facts.agent?.let { it.agentId.value == author.agentId && it.ownerUserId.value == author.ownerUserId } == true
        is io.hiki.core.comments.CommentAuthorRef.Link, io.hiki.core.comments.CommentAuthorRef.System -> false
    }

    /**
     * Whether every need of [footprint] is met (A19). When several are unmet, the refusal that reveals least wins:
     * [Refusal.SystemOnly], then [Refusal.NotFound], then [Refusal.ReadOnly]. Example: before queueing an operation,
     * `operation.changes.all { policy.check(it.footprint(view)) == FootprintVerdict.Allowed }`; the server evaluates
     * each change against the state just before it.
     */
    fun check(footprint: Footprint): FootprintVerdict {
        var worst: Pair<Refusal, Need>? = null
        for (need in footprint.needs) {
            val verdict = check(need) as? NeedVerdict.Unmet ?: continue
            if (worst == null || verdict.refusal.ordinal < worst.first.ordinal) worst = verdict.refusal to need
        }
        return worst?.let { FootprintVerdict.Refused(it.first, it.second) } ?: FootprintVerdict.Allowed
    }
}

/** What a principal may do on one page ([AccessPolicy.capabilitiesOn]). */
data class PageCapabilities(
    val level: AccessLevel,
    val view: Boolean,
    val comment: Boolean,
    val edit: Boolean,
    val share: Boolean,
    /** Edit, and not a type description page (those have no subpages). */
    val createSubpages: Boolean,
    /** Decided from a local replica that may be stale ([AccessPolicy.isPossiblyStale]); edits stay enabled. */
    val possiblyStale: Boolean = false,
    /** What the principal may do with the page's property values (A16, 2026-11-21); members: from the level. */
    val propertyAccess: PropertyAccess = if (edit) PropertyAccess.Edit else if (view) PropertyAccess.Read else PropertyAccess.Hidden,
    /** Property values are visible (tags always are, with [view]). */
    val viewPropertyValues: Boolean = propertyAccess >= PropertyAccess.Read,
    /** Property values and tags may be changed. */
    val editPropertyValues: Boolean = edit && propertyAccess >= PropertyAccess.Edit,
    /** Types may be added, removed, reordered and own properties created (members with Edit only). */
    val editPageTypes: Boolean = edit,
)

/**
 * Where an [AccessPolicy]'s inputs come from. [current] is true for the server's own state, and for a device's
 * replica while it is connected and has applied every access change the server announced; [asOf] is when the replica
 * last confirmed its access state with the server (null if never, or for the server itself).
 */
data class AccessBasis(val current: Boolean, val asOf: kotlin.time.Instant? = null) {
    companion object {
        /** The server's writer: its own state is the truth. */
        val AUTHORITATIVE: AccessBasis = AccessBasis(current = true)

        /**
         * A device's local replica of its grants. Example: `AccessBasis.replica(connected = sync.isLive, asOf =
         * sync.lastAccessConfirmation)`.
         */
        fun replica(connected: Boolean, asOf: kotlin.time.Instant?): AccessBasis = AccessBasis(current = connected && asOf != null, asOf = asOf)
    }
}

/** How a refused change or command reads to its author (docs/accounts.md A19, proposed (35)). Ordered: most hiding first. */
enum class Refusal {
    /** Only the server may do this. */
    SystemOnly,

    /** Something it names is hidden from the principal, or doesn't exist; the answer carries no detail. */
    NotFound,

    /** Visible, but view-only for the principal (or a workspace right is missing). */
    ReadOnly,

    /** Well-formed but not allowed in itself (a link with Full, too many entries); an access command only. */
    Invalid,
}

sealed interface NeedVerdict {
    data object Met : NeedVerdict

    data class Unmet(val refusal: Refusal) : NeedVerdict
}

sealed interface FootprintVerdict {
    data object Allowed : FootprintVerdict

    /** [need] is the first need with the reported [refusal]; never shown to the author (it may name hidden ids). */
    data class Refused(val refusal: Refusal, val need: Need) : FootprintVerdict
}
