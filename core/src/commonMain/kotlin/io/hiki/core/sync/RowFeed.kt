package io.hiki.core.sync

import io.hiki.core.access.Scope
import io.hiki.core.access.scopeOf
import io.hiki.core.model.Block
import io.hiki.core.model.PageId
import io.hiki.core.model.Page
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.operations.RowKey
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The kinds of [FeedScope]. [storageName] is persisted (`row_versions.scope_kind`, `replica_scopes.scope_kind`) and on
 * the wire; it must never change.
 */
@Serializable
enum class FeedScopeKind(val storageName: String) {
    @SerialName("page")
    Page("page"),

    @SerialName("type")
    Type("type"),

    @SerialName("savedView")
    SavedView("savedView"),

    /** A page's property values and preview overrides (A16 "Property access per share", OPS_VERSION 16). */
    @SerialName("pageValues")
    PageValues("pageValues"),
    ;

    companion object {
        fun fromStorageName(name: String): FeedScopeKind =
            entries.firstOrNull { it.storageName == name } ?: throw IllegalArgumentException("Unknown scope kind: $name")
    }
}

/**
 * The unit the row feed delivers and removes (accounts.md A15, A18), as the feed stores and sends it: core's [Scope]
 * (M8.1) with its kind and id as text (`row_versions.scope_kind/scope_id`, `replica_scopes`, the `remove` line).
 * [toFeedScope] converts; [feedScopeOf] is [scopeOf], so there is one partition of rows into scopes.
 */
@Serializable
data class FeedScope(val kind: FeedScopeKind, val id: String) {
    companion object {
        fun page(pageId: PageId): FeedScope = FeedScope(FeedScopeKind.Page, pageId.value)
        fun type(typeId: TypeId): FeedScope = FeedScope(FeedScopeKind.Type, typeId.value)
        fun pageValues(pageId: PageId): FeedScope = FeedScope(FeedScopeKind.PageValues, pageId.value)
    }
}

/** [Scope] as the feed stores it. */
fun Scope.toFeedScope(): FeedScope = when (this) {
    is Scope.Page -> FeedScope.page(pageId)
    is Scope.PageValues -> FeedScope.pageValues(pageId)
    is Scope.Type -> FeedScope.type(typeId)
    is Scope.SavedView -> FeedScope(FeedScopeKind.SavedView, savedViewId.value)
}

/**
 * The scope of [row]: core's [scopeOf] (A15) for a caller whose page lookup suspends (the server reads it from
 * SQLite). [descriptionOf] tells which type a page describes (null: an ordinary page, or a page this replica doesn't
 * know); it is asked at most once, for the page the row lives on.
 */
suspend fun feedScopeOf(row: Row, descriptionOf: suspend (PageId) -> TypeId?): FeedScope {
    val hostPage = when (row) {
        is Block -> row.pageId
        is TypeMembership -> row.pageId
        is PropertyValueRow -> row.pageId
        is PagePreviewOverride -> row.pageId
        is io.hiki.core.model.CommentThreadRow -> row.pageId
        is io.hiki.core.model.CommentRow -> row.pageId
        is io.hiki.core.model.PageIterationRow -> row.pageId
        is Page, is TypeDefinition, is PropertyDefinition, is SavedView -> null
    }
    val described = hostPage?.let { descriptionOf(it) }
    return scopeOf(row) { pageId -> if (pageId == hostPage) described else null }.toFeedScope()
}

/** One `row_versions` entry (A18): a row, its scope now, and the server sequence of its last write. */
data class FeedRowVersion(val key: RowKey, val scope: FeedScope, val changedAt: Long)

/**
 * One `row_departures` entry (A18): the row [key] left [fromScope] at sequence [at]. [currentScope] is its scope now
 * (null: the row no longer exists).
 */
data class FeedDeparture(val key: RowKey, val fromScope: FeedScope, val at: Long, val currentScope: FeedScope?)

/**
 * What one feed sends (A18 step 4), decided from scopes alone so the server can stream rows through [sends] without
 * collecting them:
 *
 * - [added] = now − acknowledged: every row of these scopes is sent (the backfill).
 * - [removed] = acknowledged − now: the client deletes everything in them (the purge, A21).
 * - [kept] = now ∩ acknowledged: only rows written after [since] are sent.
 * - [removedRows]: rows that left a kept scope for one the replica won't hold (they are not re-sent elsewhere).
 */
class FeedPlan(
    val added: Set<FeedScope>,
    val removed: Set<FeedScope>,
    val kept: Set<FeedScope>,
    val since: Long,
    val removedRows: List<RowKey>,
    /**
     * Rows of kept scopes sent again although unchanged (M8.3): the page rows whose **projection** changed because their
     * parent became visible or hidden (A15, A18 step 4).
     */
    val resent: Set<RowKey> = emptySet(),
) {
    /** True if a row [key] of [scope] last written at [changedAt] belongs in this feed. */
    fun sends(scope: FeedScope, changedAt: Long, key: RowKey? = null): Boolean =
        scope in added || (scope in kept && (changedAt > since || (key != null && key in resent)))

    /** The scope set the replica holds once it applied this feed (the next generation of its CVR, A18 step 5). */
    val now: Set<FeedScope> get() = added + kept

    /** True if the replica's scope set changes with this feed (a new CVR generation must be stored). */
    val changesScopes: Boolean get() = added.isNotEmpty() || removed.isNotEmpty()
}

/**
 * Plans a feed (A18): [acknowledged] is the replica's CVR generation named by its cursor (empty for a new replica or an
 * unreadable cursor), [now] the scopes it may hold now, [since] the cursor's sequence (0 without one), [departures]
 * the row departures after [since]. Pure.
 *
 * Since M8.3 [now] is the principal's visible scopes ([FeedVisibility.scopes]: `resolveAll`, the schema closure, the
 * visible saved views), and [parentOf] (the access snapshot's page tree) adds the kept page rows whose projection
 * changed (A15) to what is sent again ([FeedPlan.resent]).
 */
fun planFeed(
    acknowledged: Set<FeedScope>,
    now: Set<FeedScope>,
    since: Long,
    departures: List<FeedDeparture>,
    parentOf: (PageId) -> PageId? = { null },
): FeedPlan {
    val added = now - acknowledged
    val removed = acknowledged - now
    val kept = now intersect acknowledged
    val removedRows = LinkedHashSet<RowKey>()
    for (departure in departures) {
        if (departure.at <= since || departure.fromScope !in kept) continue
        val current = departure.currentScope
        // Still in a scope the replica holds: the row is re-sent there (a move writes it), nothing to remove.
        if (current != null && current in now) continue
        removedRows += departure.key
    }
    return FeedPlan(added, removed, kept, since, removedRows.toList(), reprojectedPages(added, removed, kept, parentOf))
}

/**
 * The kept page scopes whose page row must be sent again because its parent became visible ([added]) or hidden
 * ([removed]): its projection (A15: `parentId` null under a hidden parent) changed though the row didn't.
 */
fun reprojectedPages(added: Set<FeedScope>, removed: Set<FeedScope>, kept: Set<FeedScope>, parentOf: (PageId) -> PageId?): Set<RowKey> {
    if (added.none { it.kind == FeedScopeKind.Page } && removed.none { it.kind == FeedScopeKind.Page }) return emptySet()
    val resent = LinkedHashSet<RowKey>()
    for (scope in kept) {
        if (scope.kind != FeedScopeKind.Page) continue
        val parentId = parentOf(PageId(scope.id)) ?: continue
        val parentScope = FeedScope.page(parentId)
        if (parentScope in added || parentScope in removed) resent += RowKey(io.hiki.core.model.EntityKind.Page, scope.id)
    }
    return resent
}

/** What a feed delivers, as data (for tests and in-memory models; the server streams it instead). */
data class FeedDiff(
    val addedScopes: Set<FeedScope>,
    val removedScopes: Set<FeedScope>,
    /** Rows to send, in the order of the given row versions. */
    val rows: List<RowKey>,
    val removedRows: List<RowKey>,
)

/**
 * The pure feed diff (accounts.md §11.4: `computeFeed(acked, now, changed, departures)`): [rowVersions] are the
 * current `row_versions` entries (at least those of [now]'s scopes); the result is what a replica that acknowledged
 * [acknowledged] at [since] receives. See [planFeed].
 */
fun computeFeed(
    acknowledged: Set<FeedScope>,
    now: Set<FeedScope>,
    since: Long,
    rowVersions: List<FeedRowVersion>,
    departures: List<FeedDeparture>,
): FeedDiff {
    val plan = planFeed(acknowledged, now, since, departures)
    val rows = rowVersions.filter { plan.sends(it.scope, it.changedAt, it.key) }.map { it.key }
    return FeedDiff(plan.added, plan.removed, rows, plan.removedRows)
}
