package io.hiki.core.operations

import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.Scope
import io.hiki.core.access.WorkspaceCapability
import io.hiki.core.access.scopeOf
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath

/** One row a change wrote that its author had no right to write (docs/accounts.md A19, "Row audit"). */
data class AuditViolation(val write: RowWrite, val scope: Scope?, val reason: String)

/**
 * The row audit, the runtime catch-all of docs/accounts.md A19: after one change applied, every row it wrote must be
 * writable by the author, so a wrong footprint can refuse a legitimate edit but never let an unauthorized write
 * through. Evaluated against [policy] and [before], both for the state just before the change.
 *
 * A row is writable when:
 * - **page scope** (before and after image): Edit on the page; or, for a value or preview row of a set-based change
 *   ([Footprint.setBasedReach]), the row is on a container of the reached type and the author has Schema Edit on it
 *   (any type for [SetBasedReach.AllContainers] with `EditSchema`);
 * - **placement** ([isPlacement]): a page row that is new, changes parent or changes position also needs Edit on its
 *   (new) parent (top level:
 *   `CreateTopLevel`); a new page itself is then covered by its parent;
 * - **type scope** (types, properties, description pages and their blocks): Schema Edit on the type;
 * - **saved-view scope**: `EditSavedViews`.
 *
 * Returns the violations; empty means the change may commit. The writer rejects the operation on any violation
 * (`internalError`) and logs `footprintViolation(kind)`.
 */
suspend fun auditRowWrites(
    footprint: Footprint,
    rowWrites: List<RowWrite>,
    policy: AccessPolicy,
    before: RowReader,
): List<AuditViolation> {
    val violations = ArrayList<AuditViolation>()
    val descriptions = HashMap<PageId, TypeId?>()
    suspend fun descriptionOf(pageId: PageId): TypeId? =
        if (descriptions.containsKey(pageId)) descriptions[pageId] else before.page(pageId)?.descriptionOf.also { descriptions[pageId] = it }
    for (write in rowWrites) {
        val after = write.after
        val beforeRow = write.before
        // Page rows: placement under the new parent, and (for existing pages) the page's own scope.
        if (after is Page && after.descriptionOf == null && isPlacement(beforeRow as Page?, after)) {
            val parentId = after.parentId
            val placed = if (parentId == null) policy.has(WorkspaceCapability.CreateTopLevel) else policy.canEdit(parentId)
            if (!placed) violations += AuditViolation(write, parentId?.let { Scope.Page(it) }, "placement under a parent the author can't edit")
        }
        val scopes = LinkedHashSet<Scope>()
        for (row in listOfNotNull(beforeRow, after)) {
            val known = descriptionsFor(row) { descriptionOf(it) }
            scopes += scopeOf(row) { known[it] }
        }
        for (scope in scopes) {
            val allowed = when (scope) {
                is Scope.Page -> when {
                    after is Page && beforeRow == null -> true // a new page: covered by its placement
                    // The tags are value rows in the page's scope: they need property access Edit too (A16).
                    (after is PropertyValueRow || beforeRow is PropertyValueRow) -> policy.canEditPropertyValues(scope.pageId)
                    // Comments need Comment (docs/comments.md §5); whose comment it is, the footprint checks (Need.Author).
                    after is io.hiki.core.model.CommentThreadRow || after is io.hiki.core.model.CommentRow -> policy.canComment(scope.pageId)
                    policy.canEdit(scope.pageId) -> true
                    else -> setBasedCovered(write, footprint, policy, before)
                }
                // Values and preview overrides: property access Edit too (A16, 2026-11-21).
                is Scope.PageValues -> policy.canEditPropertyValues(scope.pageId) || setBasedCovered(write, footprint, policy, before)
                is Scope.Type -> policy.canEditSchema(scope.typeId)
                is Scope.SavedView -> policy.has(WorkspaceCapability.EditSavedViews)
            }
            if (!allowed) violations += AuditViolation(write, scope, "write outside the author's rights")
        }
    }
    return violations
}

/**
 * Whether a page row write places the page among its parent's children: a new page, a new parent, or a new position
 * (reordering among siblings changes the parent's list of children, so it needs Edit on the parent like a move).
 */
fun isPlacement(before: Page?, after: Page): Boolean =
    before == null || before.parentId != after.parentId || before.position != after.position

/** The description lookups [scopeOf] needs for [row], resolved ahead (scopeOf's lookup isn't suspending). */
private suspend fun descriptionsFor(row: Row, descriptionOf: suspend (PageId) -> TypeId?): Map<PageId, TypeId?> {
    val pageId = when (row) {
        is io.hiki.core.model.Block -> row.pageId
        is io.hiki.core.model.TypeMembership -> row.pageId
        is PropertyValueRow -> row.pageId
        is PagePreviewOverride -> row.pageId
        is io.hiki.core.model.CommentThreadRow -> row.pageId
        is io.hiki.core.model.CommentRow -> row.pageId
        else -> return emptyMap()
    }
    return mapOf(pageId to descriptionOf(pageId))
}

/** Whether [write] is a set-based effect covered by [footprint]'s reach (see [auditRowWrites]). */
private suspend fun setBasedCovered(write: RowWrite, footprint: Footprint, policy: AccessPolicy, before: RowReader): Boolean {
    val reach = footprint.setBasedReach ?: return false
    val (pageId, path) = when (val row = write.after) {
        is PropertyValueRow -> row.pageId to row.path
        is PagePreviewOverride -> row.pageId to row.path
        else -> return false
    }
    return when (reach) {
        SetBasedReach.AllContainers -> policy.has(WorkspaceCapability.EditSchema)
        is SetBasedReach.ContainersOf ->
            policy.canEditSchema(reach.typeId) && isContainer(pageId, path, reach.typeId, write, before)
    }
}

/**
 * Whether the row at [path] on [pageId] is on a container of [typeId]: the page has a membership of it, or the path
 * runs through (or is) an embedded instance of it, before or after the write.
 */
internal suspend fun isContainer(pageId: PageId, path: ValuePath, typeId: TypeId, write: RowWrite, before: RowReader): Boolean {
    if (before.membership(pageId, typeId) != null) return true
    val instance = PropertyValue.Instance(typeId)
    if ((write.before as? PropertyValueRow)?.value == instance || (write.after as? PropertyValueRow)?.value == instance) return true
    var prefix: ValuePath? = path
    while (prefix != null && !prefix.isRoot) {
        if (before.value(pageId, prefix)?.value == instance) return true
        prefix = prefix.parent
    }
    return false
}
