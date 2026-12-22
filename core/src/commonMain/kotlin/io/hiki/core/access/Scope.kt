package io.hiki.core.access

import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership

/**
 * What a row belongs to for delivery, purging and the row audit (docs/accounts.md A15): every row is in exactly one
 * scope, a page, a type or a saved view.
 */
sealed interface Scope {
    data class Page(val pageId: PageId) : Scope

    /**
     * A page's property values (every value row but the tags) and its preview overrides (A16 "Property access per
     * share", 2026-11-21): delivered only to principals whose property access on the page is at least Read, so a
     * Hidden share never receives a value. Its level is View (Read) or Edit (Edit).
     */
    data class PageValues(val pageId: PageId) : Scope

    data class Type(val typeId: TypeId) : Scope

    data class SavedView(val savedViewId: SavedViewId) : Scope
}

/**
 * The scope of [row] (docs/accounts.md A15). [descriptionOf] tells which pages are type description pages (a page id
 * doesn't say so): such a page and everything on it belongs to its type. Exhaustive over the sealed [Row] hierarchy,
 * so a new row kind doesn't compile without a scope.
 */
fun scopeOf(row: Row, descriptionOf: (PageId) -> TypeId?): Scope = when (row) {
    is Page -> row.descriptionOf?.let { Scope.Type(it) } ?: Scope.Page(row.id)
    is Block -> pageScope(row.pageId, descriptionOf)
    is TypeMembership -> pageScope(row.pageId, descriptionOf)
    // The tags stay in the page's scope: visible with any property access (A16, 2026-11-21).
    is PropertyValueRow -> if (row.path.isTags) pageScope(row.pageId, descriptionOf) else valuesScope(row.pageId, descriptionOf)
    is PagePreviewOverride -> valuesScope(row.pageId, descriptionOf)
    is TypeDefinition -> Scope.Type(row.id)
    is PropertyDefinition -> Scope.Type(row.typeId)
    is SavedView -> Scope.SavedView(row.id)
    // Comments are side data of their page (docs/comments.md §8): whoever sees the page sees its threads.
    is io.hiki.core.model.CommentThreadRow -> pageScope(row.pageId, descriptionOf)
    is io.hiki.core.model.CommentRow -> pageScope(row.pageId, descriptionOf)
    // Iterations too (docs/iterations.md §13): View on the page sees the list; contents are redacted at read time.
    is io.hiki.core.model.PageIterationRow -> pageScope(row.pageId, descriptionOf)
}

/** The scope of rows that live on [pageId]: the page's, or its type's for a description page. */
fun pageScope(pageId: PageId, descriptionOf: (PageId) -> TypeId?): Scope =
    descriptionOf(pageId)?.let { Scope.Type(it) } ?: Scope.Page(pageId)

/** The scope of a page's property values: [Scope.PageValues], or its type's for a description page. */
fun valuesScope(pageId: PageId, descriptionOf: (PageId) -> TypeId?): Scope =
    descriptionOf(pageId)?.let { Scope.Type(it) } ?: Scope.PageValues(pageId)

/** True for the tags' rows: the list at `n:tags` and its elements (docs/properties.md B4). */
val io.hiki.core.model.ValuePath.isTags: Boolean
    get() = (segments.firstOrNull() as? io.hiki.core.model.PathSegment.Name)?.name == io.hiki.core.properties.ReservedProperties.TAGS
