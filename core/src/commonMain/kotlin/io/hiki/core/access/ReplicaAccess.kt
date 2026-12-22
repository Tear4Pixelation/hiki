package io.hiki.core.access

import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.ScopeLevel
import kotlin.time.Instant

/**
 * A device's replica of **its own** access in one workspace (docs/accounts.md A18 M8.3, A21; the UI-facing API's
 * "Offline is first-class"): the feed header's role, rights and `complete`, and its level on every scope it holds, as
 * the feed's `level` lines told it. It never holds anyone else's grants. The device decides locally from it what may be
 * edited ([policy]) and never waits for the server; the server judges every operation again (A19).
 *
 * Example (an editor screen):
 * ```
 * val access = syncStorage.replicaAccess()                       // null: local-only, or never synced: no limits known
 * val policy = access?.policy(pageParents, connected = sync.status.value.connected)
 * val can = policy?.capabilitiesOn(pageId)                       // null → everything enabled (local-only device)
 * editor.readOnly = can?.edit == false
 * if (can?.possiblyStale == true) header.note("Access as of ${access.confirmedAt}")
 * ```
 */
data class ReplicaAccessState(
    /** The feed's `complete`: sees everything (then the "Calculated from pages you can see" note never shows, A23). */
    val complete: Boolean,
    /** The principal's own workspace role; null for guests and link holders. */
    val role: WorkspaceRole?,
    /** The principal's own workspace rights (A9): new top-level pages, new types, saved views. */
    val capabilities: Set<WorkspaceCapability>,
    /** Every scope the device holds, with the principal's level on it. */
    val levels: Map<FeedScope, ScopeLevel>,
    /** When the device learned each level (the feed it came with): the "since" of an access change (A21). */
    val changedAt: Map<FeedScope, Instant> = emptyMap(),
    /** When the device last confirmed its access with the server (its last applied feed); null if never. */
    val confirmedAt: Instant? = null,
) {
    /** The level on [pageId] as delivered (a page the device holds); null for pages it doesn't hold or created itself. */
    fun pageLevel(pageId: PageId): ScopeLevel? = levels[FeedScope.page(pageId)]

    /**
     * The level on [pageId]'s property values as delivered (A16 "Property access per share"): Edit, View (Read), or
     * null (Hidden, or a page the device doesn't hold).
     */
    fun pageValuesLevel(pageId: PageId): ScopeLevel? = levels[FeedScope.pageValues(pageId)]

    /** The level on a type's definition as delivered; null if the device doesn't hold the type. */
    fun typeLevel(typeId: TypeId): ScopeLevel? = levels[FeedScope.type(typeId)]

    /**
     * The device's [AccessPolicy] (A14's one place for capabilities, over this replica): the same questions the server
     * asks, answered locally. [pageParents] is the device's page tree (every page it holds or created offline: a new
     * page inherits its parent's level, like on the server); [connected] says whether the device is live with the
     * server (else the answers may be stale: `isPossiblyStale`, "Access as of …").
     */
    fun policy(pageParents: Map<PageId, PageReplicaNode>, connected: Boolean): AccessPolicy {
        val settings = WorkspaceSettings(editorsMayShare = true, editorsMayEditSchema = WorkspaceCapability.EditSchema in capabilities)
        val subjects = LinkedHashSet<Subject>()
        subjects += SELF
        if (role != null) subjects += Subject.WorkspaceMembers
        val facts = PrincipalFacts(subjects, role, settings)
        return AccessPolicy(facts, ReplicaAccessTree(this, pageParents), AccessBasis.replica(connected, confirmedAt))
    }

    companion object {
        /** The subject the replica's own levels are written for (never sent anywhere). */
        internal val SELF: Subject = Subject.User(UserId("\u0000self"))
    }
}

/** A page of the device's tree as [ReplicaAccessState.policy] needs it. */
data class PageReplicaNode(val parentId: PageId?, val descriptionOf: TypeId?)

/**
 * The [AccessTree] of a device's replica: every page it holds or created ([pages]); on each page whose level was
 * delivered, explicit entries that give exactly that level (the principal's own entry, and the members' cap at the
 * same level, so a role baseline can't lift it); every delivered type as a type grant of its schema level; the delivered
 * saved views shown on every page. Pages without a delivered level (created offline) inherit from their parent, as on
 * the server. Pure; build a new one after a feed.
 */
class ReplicaAccessTree(private val state: ReplicaAccessState, private val pages: Map<PageId, PageReplicaNode>) : AccessTree {
    private val savedViews: Set<SavedViewId> =
        state.levels.keys.filter { it.kind == FeedScopeKind.SavedView }.mapTo(LinkedHashSet()) { SavedViewId(it.id) }
    private val types: Set<TypeId> = state.levels.keys.filter { it.kind == FeedScopeKind.Type }.mapTo(LinkedHashSet()) { TypeId(it.id) }

    override fun exists(pageId: PageId): Boolean = pageId in pages

    override fun parent(pageId: PageId): PageId? = pages[pageId]?.parentId

    override fun entries(pageId: PageId): Map<Subject, AccessLevel> {
        val level = state.pageLevel(pageId)?.accessLevel ?: return emptyMap()
        return if (state.role != null) mapOf(ReplicaAccessState.SELF to level, Subject.WorkspaceMembers to level) else mapOf(ReplicaAccessState.SELF to level)
    }

    /**
     * The device's own property access where its page level was delivered: from the page's values scope (none: Hidden).
     * Members' values follow their level anyway ([resolvePropertyAccessAll]).
     */
    override fun propertyAccessOf(pageId: PageId, subject: Subject): PropertyAccess? {
        if (subject != ReplicaAccessState.SELF || state.pageLevel(pageId) == null) return null
        return when (state.pageValuesLevel(pageId)) {
            null -> PropertyAccess.Hidden
            ScopeLevel.Edit, ScopeLevel.Full -> PropertyAccess.Edit
            ScopeLevel.View, ScopeLevel.Comment -> PropertyAccess.Read
        }
    }

    override fun liveTypesOf(pageId: PageId): Set<TypeId> = emptySet()

    override fun typeGrants(typeId: TypeId): Map<Subject, TypeGrant> {
        val level = state.typeLevel(typeId)?.schemaLevel ?: return emptyMap()
        return mapOf(ReplicaAccessState.SELF to TypeGrant(typeId, ReplicaAccessState.SELF, level, AccessLevel.None))
    }

    override fun descriptionOf(pageId: PageId): TypeId? = pages[pageId]?.descriptionOf

    override fun pageIds(): Collection<PageId> = pages.keys

    override fun typesWithGrants(): Collection<TypeId> = types

    override fun typesNamedOn(pageId: PageId): Set<TypeId> = emptySet()

    override fun savedViewsShownOn(pageId: PageId): Set<SavedViewId> = savedViews

    override fun typesNamedBy(savedViewId: SavedViewId): Set<TypeId> = emptySet()

    override fun valueTypesOf(typeId: TypeId): Set<TypeId> = emptySet()

    override fun typeIds(): Collection<TypeId> = types

    override fun savedViewIds(): Collection<SavedViewId> = savedViews
}
