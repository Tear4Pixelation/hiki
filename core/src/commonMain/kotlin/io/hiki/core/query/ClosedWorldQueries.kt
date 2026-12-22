package io.hiki.core.query

import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath

/**
 * Queries over a closed set of pages (docs/publish.md §2.1, "computed values only from published pages"): an [index]
 * that holds only the set's pages, with their memberships, values and previews. Pages outside it don't exist for
 * evaluation: `page(id)` of one is empty, `pages()`, `children()` and type sources skip it, so relations to it drop
 * out, rollups, counts and footers count only the set, and no title or value of another page reaches a result.
 *
 * A snapshot for one publish, not kept current. Not thread-safe (the index memoizes): one caller at a time.
 *
 * Example: `ClosedWorldQueries.of(types, properties, pages, memberships, previews, values, today, sitePages)
 * .computedValues(pageId)` → the page's rollups over the site's pages only.
 */
class ClosedWorldQueries(val index: QueryIndex) {
    private val views = ViewEvaluator()
    private val inlineFormulas = InlineFormulaEvaluator()

    /** [request]'s view over the closed set (rows, computed cells, groups and footers). */
    fun evaluate(request: ViewRequest): ViewResult = views.evaluate(index, request)

    /** An inline formula's value over the closed set; a linked property of a page outside it is broken. */
    fun evaluateInlineFormula(request: InlineFormulaRequest): InlineFormulaResult = inlineFormulas.evaluate(index, request)

    /** [pageId]'s computed values over the closed set, keyed as [ComputedProperties.valuesOfPage] keys them. */
    fun computedValues(pageId: PageId): Map<ValuePath, ComputedValue> = index.computed.valuesOfPage(pageId)

    companion object {
        private const val MAX_DEPTH = 300

        /**
         * The closed world of [pageSet] over a workspace's rows ([pages], [memberships], [previews] and live [values]
         * may hold every page; only the set's are kept). A page of the set is left out too when it is deleted, under a
         * deleted page, or a type's description page; a kept page whose parent isn't kept becomes top-level (as the
         * agent index projects pages, so no other page is ever named). Every type counts as loaded: all the set's
         * values are in the index.
         */
        fun of(
            types: Collection<TypeDefinition>,
            properties: Collection<PropertyDefinition>,
            pages: Collection<Page>,
            memberships: Collection<TypeMembership>,
            previews: Collection<PagePreviewOverride>,
            values: Collection<PropertyValueRow>,
            today: String,
            pageSet: Set<PageId>,
        ): ClosedWorldQueries {
            val byId = pages.associateBy { it.id }
            fun live(page: Page): Boolean {
                var current: Page? = page
                var depth = 0
                while (current != null) {
                    if (current.deleted || depth > MAX_DEPTH) return false
                    current = current.parentId?.let(byId::get)
                    depth++
                }
                return true
            }
            val kept = pages.filter { it.id in pageSet && !it.isTypeDescription && live(it) }
            val keptIds = kept.mapTo(HashSet()) { it.id }
            val projected = kept.map { page -> if (page.parentId != null && page.parentId !in keptIds) page.copy(parentId = null) else page }
            val index = QueryIndex(
                types,
                properties,
                projected,
                memberships.filter { it.pageId in keptIds },
                today,
                previews.filter { it.pageId in keptIds },
            )
            index.loadAllValues(values.filter { it.pageId in keptIds && !it.deleted })
            for (type in types) index.loadType(type.id, emptyList(), emptyList())
            return ClosedWorldQueries(index)
        }
    }
}
