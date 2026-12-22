package io.hiki.core.sync

import io.hiki.core.access.AccessDisclosure
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AccessTree
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.WorkspaceCapability
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A principal's level on one scope as the feed sends it (docs/accounts.md A18, M8.3): on a page its [AccessLevel]
 * (View … Full), on a type its [SchemaLevel] (View, Edit), on a saved view View or Edit (Edit: may change saved views).
 * [storageName] is persisted (`replica_scopes.level`, the client's `access_levels`) and on the wire; it never changes.
 */
@Serializable
enum class ScopeLevel(val storageName: String) {
    @SerialName("view")
    View("view"),

    @SerialName("comment")
    Comment("comment"),

    @SerialName("edit")
    Edit("edit"),

    @SerialName("full")
    Full("full"),
    ;

    /** The page level this scope level stands for. */
    val accessLevel: AccessLevel
        get() = when (this) {
            View -> AccessLevel.View
            Comment -> AccessLevel.Comment
            Edit -> AccessLevel.Edit
            Full -> AccessLevel.Full
        }

    /** The schema level this scope level stands for (on a type scope: View or Edit). */
    val schemaLevel: SchemaLevel get() = if (this >= Edit) SchemaLevel.Edit else SchemaLevel.View

    companion object {
        fun fromStorageName(name: String): ScopeLevel? = entries.firstOrNull { it.storageName == name }

        /** A visible page's level; null for None (not visible). */
        fun of(level: AccessLevel): ScopeLevel? = when (level) {
            AccessLevel.None -> null
            AccessLevel.View -> View
            AccessLevel.Comment -> Comment
            AccessLevel.Edit -> Edit
            AccessLevel.Full -> Full
        }

        /** A visible type's level; null for None. */
        fun of(level: SchemaLevel): ScopeLevel? = when (level) {
            SchemaLevel.None -> null
            SchemaLevel.View -> View
            SchemaLevel.Edit -> Edit
        }
    }
}

/**
 * What one principal may hold, scope by scope, with its level (docs/accounts.md A15, A16, A18): the single answer the
 * row feed, the [io.hiki.core.sync] gate on the server and the per-replica notifications all use. Computed by
 * [feedVisibility] from the server's access snapshot at the feed's sequence (G28).
 *
 * - **pages**: every page the principal can view ([AccessPolicy.canView]), except type description pages (their rows
 *   belong to their type's scope, A15);
 * - **page values**: those of the pages whose property values the principal may see
 *   ([AccessPolicy.canViewPropertyValues], A16 "Property access per share"): Edit where it may change them, else View;
 * - **types**: every type whose definition they can see ([AccessPolicy.canViewSchema]: members all, guests and link
 *   holders the schema closure, A16), deleted ones included for members (their tombstones are rows);
 * - **saved views**: members all, others those shown on pages they can see (A16).
 */
class FeedVisibility(
    /** The feed header's `complete` (see [AccessDisclosure.COMPLETE_MEANS_ADMIN]). */
    val complete: Boolean,
    /** The principal's workspace role, null for guests and link holders. Sent in the header (it is their own). */
    val role: WorkspaceRole?,
    /** The workspace-wide rights the principal holds (A9), sent in the header for the device's local checks. */
    val capabilities: Set<WorkspaceCapability>,
    /** Every visible scope with the principal's level on it. */
    val levels: Map<FeedScope, ScopeLevel>,
) {
    /** The scopes a replica of this principal may hold (before its replica mode narrows them, A18). */
    val scopes: Set<FeedScope> get() = levels.keys

    /** True if the principal may receive the rows of [scope]. */
    fun admits(scope: FeedScope): Boolean = scope in levels

    /**
     * [page] as this principal receives it (A15): a page whose parent isn't visible to them is **projected** to the top
     * level (`parentId = null`, position kept), so the hidden parent's id never reaches the device.
     */
    fun project(page: Page): Page {
        val parentId = page.parentId ?: return page
        return if (admits(FeedScope.page(parentId))) page else page.copy(parentId = null)
    }

    override fun equals(other: Any?): Boolean =
        other is FeedVisibility && complete == other.complete && role == other.role && capabilities == other.capabilities && levels == other.levels

    override fun hashCode(): Int = levels.hashCode()

    override fun toString(): String = "FeedVisibility(complete=$complete, role=$role, ${levels.size} scopes)"

    companion object {
        /** A principal who may hold nothing (inactive, or unknown). */
        val NOTHING: FeedVisibility = FeedVisibility(complete = false, role = null, capabilities = emptySet(), levels = emptyMap())
    }
}

/**
 * The [FeedVisibility] of [facts]' principal over [tree] (docs/accounts.md A18 step 3): one [AccessPolicy], so one
 * `resolveAll` (O(pages × subjects)) and one schema closure. Pure.
 *
 * Example (the server's feed, M8.3): `val visibility = feedVisibility(facts, snapshot)`, then
 * `DeviceGate.forVisibility(principalKey, visibility)` and the feed statement with `visibility.scopes`.
 */
fun feedVisibility(facts: PrincipalFacts, tree: AccessTree): FeedVisibility = feedVisibility(facts, tree, emptySet())

/**
 * [feedVisibility] with the principal's **hidden pages** subtracted (docs/accounts.md §7a GR5, "Shared with me" → Hide):
 * each page of [hidden] and the pages reached only under it (its descendants, unless one of them or a page between it
 * and the hidden one names one of the principal's subjects itself: a share of its own lands it again) leave the page
 * scopes; the schema closure and the saved views shown on pages are recomputed from what is left. The hidden set is
 * only ever **subtracted**: `feedVisibility(facts, tree, hidden).levels ⊆ feedVisibility(facts, tree).levels` for every
 * [hidden] (the property of GR3), and each kept scope keeps its level. Pure.
 *
 * Only a **guest's** hidden pages count (GR5: hidden pages are Shared with me, pages of workspaces where the user is not
 * a member; a member's pages are in their tree and can't be hidden). A member's hidden set, e.g. one kept from before the
 * user joined, is ignored. This also keeps [FeedVisibility.complete] true to its word: an Admin (complete) always holds
 * every scope, so the server's complete fast path, which reads every scope and so never sends a removal, stays exact
 * (FilteredSyncSimulation seed 693: an Admin's own page, hidden, stayed on the device that held it).
 */
fun feedVisibility(facts: PrincipalFacts, tree: AccessTree, hidden: Set<PageId>): FeedVisibility {
    if (!facts.resolvable) return FeedVisibility.NOTHING // inactive, or blocked (§7a GR13: the workspace is lost)
    val policy = AccessPolicy(facts, tree)
    val removed = if (hidden.isEmpty() || facts.isMember) emptySet() else hiddenSubtrees(facts, tree, policy.accessMap, hidden)
    val accessMap = if (removed.isEmpty()) policy.accessMap else io.hiki.core.access.AccessMap(policy.accessMap.asMap - removed)
    val levels = LinkedHashMap<FeedScope, ScopeLevel>()
    for ((pageId, level) in accessMap.asMap) {
        if (tree.descriptionOf(pageId) != null) continue
        val scopeLevel = ScopeLevel.of(level) ?: continue
        levels[FeedScope.page(pageId)] = scopeLevel
        // Property values only with property access Read or Edit (A16, 2026-11-21): a Hidden share gets none.
        if (policy.canViewPropertyValues(pageId)) {
            levels[FeedScope.pageValues(pageId)] = if (policy.canEditPropertyValues(pageId)) ScopeLevel.Edit else ScopeLevel.View
        }
    }
    // Members see every schema and saved view by role; a guest's closure and saved views follow the pages left.
    val narrowed = removed.isNotEmpty() && !facts.isMember
    val closure = if (narrowed) io.hiki.core.access.schemaClosure(facts, tree, accessMap) else emptySet()
    for (typeId in tree.typeIds()) {
        val schema = policy.schemaLevel(typeId)
        val level = if (narrowed && schema == SchemaLevel.View && typeId !in closure && tree.typeGrants(typeId).keys.none { it in facts.subjects }) SchemaLevel.None else schema
        val scopeLevel = ScopeLevel.of(level) ?: continue
        levels[FeedScope.type(typeId)] = scopeLevel
    }
    val savedViewLevel = if (policy.canEditSavedViews) ScopeLevel.Edit else ScopeLevel.View
    val shownViews = if (narrowed) io.hiki.core.access.visibleSavedViews(facts, tree, accessMap) else null
    for (savedViewId in tree.savedViewIds()) {
        if (policy.canViewSavedView(savedViewId) && (shownViews == null || savedViewId in shownViews)) levels[savedViewScope(savedViewId)] = savedViewLevel
    }
    val capabilities = WorkspaceCapability.entries.filterTo(LinkedHashSet()) { policy.has(it) }
    val complete = if (AccessDisclosure.COMPLETE_MEANS_ADMIN) {
        facts.workspaceRole == WorkspaceRole.Admin
    } else {
        levels.size == 2 * tree.pageIds().count { tree.descriptionOf(it) == null } + tree.typeIds().size + tree.savedViewIds().size
    }
    return FeedVisibility(complete, facts.workspaceRole, capabilities, levels)
}

/**
 * The visible pages [hidden] takes away: each hidden page, and each page under one whose path up to it names none of
 * the principal's subjects (a page shared with them itself, or under such a page, stays). Only visible pages.
 */
private fun hiddenSubtrees(facts: PrincipalFacts, tree: AccessTree, visible: io.hiki.core.access.AccessMap, hidden: Set<PageId>): Set<PageId> {
    val removed = HashSet<PageId>()
    for (pageId in visible.visiblePages) {
        if (pageId in hidden) {
            removed += pageId
            continue
        }
        var current: PageId? = pageId
        var steps = 0
        while (current != null && steps <= io.hiki.core.operations.OperationLimits.MAX_TREE_DEPTH) {
            if (current in hidden) {
                removed += pageId
                break
            }
            // A share of its own (any level, None included: a restriction is the person's own choice too) lands it again.
            if (tree.entries(current).keys.any { it in facts.subjects }) break
            current = tree.parent(current)
            steps++
        }
    }
    return removed
}

/** A role as the feed header names it (`admin`, `editor`, `commenter`, `viewer`). */
val WorkspaceRole.wireName: String get() = name.replaceFirstChar { it.lowercase() }

/** A capability as the feed header names it (`createTopLevel`, `editSchema`, `editSavedViews`). */
val WorkspaceCapability.wireName: String get() = name.replaceFirstChar { it.lowercase() }

/** The role a feed header names; null for none or an unknown name (a newer server's role: treated as no role). */
fun workspaceRoleOfWire(name: String?): WorkspaceRole? = WorkspaceRole.entries.firstOrNull { it.wireName == name }

/** The capabilities a feed header names; unknown names are ignored. */
fun capabilitiesOfWire(names: Collection<String>): Set<WorkspaceCapability> =
    WorkspaceCapability.entries.filterTo(LinkedHashSet()) { it.wireName in names }

/** Whether [facts]' principal is complete ([AccessDisclosure.COMPLETE_MEANS_ADMIN]); see [FeedVisibility.complete]. */
fun isCompletePrincipal(facts: PrincipalFacts, tree: AccessTree): Boolean =
    if (AccessDisclosure.COMPLETE_MEANS_ADMIN) facts.resolvable && facts.workspaceRole == WorkspaceRole.Admin else feedVisibility(facts, tree).complete

/** The scope of a saved view as the feed stores it. */
fun savedViewScope(savedViewId: SavedViewId): FeedScope = FeedScope(FeedScopeKind.SavedView, savedViewId.value)

/** The page id of a page scope, the type id of a type scope (null for other kinds). */
val FeedScope.pageId: PageId? get() = if (kind == FeedScopeKind.Page) PageId(id) else null
val FeedScope.typeId: TypeId? get() = if (kind == FeedScopeKind.Type) TypeId(id) else null
