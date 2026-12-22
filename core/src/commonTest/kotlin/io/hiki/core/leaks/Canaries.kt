package io.hiki.core.leaks

import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.Scope
import io.hiki.core.access.scopeOf
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.renderSavedViewConfig
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.RowCodec
import io.hiki.core.ordering.FractionalIndex

/**
 * The canary helpers of the leak suites (docs/accounts.md A35, suite 2). A generated workspace carries a unique canary
 * string in every title, block, value, type and property name, select choice, formula text, saved-view name and
 * description page; each canary is recorded with the scope it lives in. Later milestones scan **every byte** a
 * principal can obtain (feeds, push answers, socket messages, history, the share dialog API, error pages) with
 * [scanForCanaries] against the scopes that principal may see. M8.1 provides the generator, the scanner and the
 * reference projection ([visibleRows]); the feed (M8.2, M8.3) must never deliver more than that projection.
 */
class CanaryWorkspace private constructor(
    val state: InMemoryStateView,
    /** Every canary string, with the scope it belongs to. */
    val canaries: Map<String, Scope>,
    val pages: List<PageId>,
    val types: List<TypeId>,
    val savedViews: List<SavedViewId>,
) {
    companion object {
        private fun uuid(group: String, number: Int) = "00000000-0000-7000-$group-" + number.toString(16).padStart(12, '0')

        /** A canary: unmistakable, unique, and unlikely to appear by accident in ids or JSON. */
        fun canary(number: Int, where: String): String = "CANARY${number}x${where}Z"

        /**
         * A workspace of [pageCount] pages in a tree (page i's parent is page i / 2), [typeCount] types each with a
         * select property (canary choices) and a computed property (canary formula), a description page per type, a
         * saved view per type, memberships on every other page and a canary value on each.
         */
        fun generate(pageCount: Int = 12, typeCount: Int = 3): CanaryWorkspace {
            val canaries = LinkedHashMap<String, Scope>()
            var counter = 0
            fun next(where: String, scope: Scope) = canary(++counter, where).also { canaries[it] = scope }
            val position = FractionalIndex("a0")
            val rows = ArrayList<Row>()
            val pageRows = ArrayList<Page>()
            val blockRows = ArrayList<Block>()
            val types = (1..typeCount).map { TypeId(uuid("9000", it)) }
            val pages = (1..pageCount).map { PageId(uuid("8000", it)) }
            val savedViews = types.indices.map { SavedViewId(uuid("a000", it + 1)) }
            for ((index, typeId) in types.withIndex()) {
                val typeScope = Scope.Type(typeId)
                rows += TypeDefinition(typeId, next("typeName", typeScope))
                val choices = listOf(SelectChoice(ChoiceId(uuid("9200", index * 10 + 1)), next("choice", typeScope)))
                rows += PropertyDefinition(PropertyId(uuid("9100", index * 10 + 1)), typeId, next("propertyName", typeScope), ValueType.Select(choices), position = position)
                rows += PropertyDefinition(
                    PropertyId(uuid("9100", index * 10 + 2)), typeId, next("computedName", typeScope), ValueType.Computed,
                    position = position, formula = StoredCode("\"${next("formula", typeScope)}\""),
                )
                val descriptionPage = descriptionPageIdOf(typeId)
                pageRows += Page(descriptionPage, null, position, "", descriptionOf = typeId)
                blockRows += Block(BlockId(uuid("8100", 1_000 + index)), descriptionPage, position, next("description", typeScope))
                val savedViewScope = Scope.SavedView(savedViews[index])
                rows += SavedView(savedViews[index], renderSavedViewConfig(ViewConfig(next("savedView", savedViewScope))))
            }
            for ((index, pageId) in pages.withIndex()) {
                val pageScope = Scope.Page(pageId)
                val parent = if (index == 0) null else pages[(index + 1) / 2 - 1]
                pageRows += Page(pageId, parent, position, next("title", pageScope))
                blockRows += Block(BlockId(uuid("8100", index + 1)), pageId, position, next("block", pageScope))
                rows += PropertyValueRow(pageId, ValuePath.of(PathSegment.Name("note")), PropertyValue.Text(next("value", pageScope)))
                if (index % 2 == 0) rows += TypeMembership(pageId, types[index % types.size])
            }
            return CanaryWorkspace(InMemoryStateView(pageRows, blockRows, rows), canaries, pages, types, savedViews)
        }
    }

    /** Whether [policy]'s principal may see [scope]. */
    fun canSee(policy: AccessPolicy, scope: Scope): Boolean = when (scope) {
        is Scope.Page -> policy.canView(scope.pageId)
        is Scope.PageValues -> policy.canViewPropertyValues(scope.pageId)
        is Scope.Type -> policy.canViewSchema(scope.typeId)
        is Scope.SavedView -> policy.canViewSavedView(scope.savedViewId)
    }

    /**
     * The reference projection: every row whose scope [policy]'s principal may see (A15). What a correct feed delivers
     * at quiescence, minus the projection of detached roots' parents (A15, a feed concern).
     */
    fun visibleRows(policy: AccessPolicy): List<Row> {
        val snapshot = state.snapshot()
        val descriptions: (PageId) -> TypeId? = { snapshot.pages[it]?.descriptionOf }
        val all: List<Row> = snapshot.pages.values + snapshot.blocks.values + snapshot.types.values + snapshot.properties.values +
            snapshot.memberships.values + snapshot.values.values + snapshot.previews.values + snapshot.savedViews.values
        return all.filter { canSee(policy, scopeOf(it, descriptions)) }
    }

    /** The bytes of [rows] as the client stores them (the persisted row codec). */
    fun encode(rows: Collection<Row>): String = rows.joinToString("\n") { RowCodec.encode(it) }
}

/** The canaries found in [bytes] whose scope is not in what [mayContain] allows: each one is a leak. */
fun scanForCanaries(bytes: String, canaries: Map<String, Scope>, mayContain: (Scope) -> Boolean): List<String> =
    canaries.filter { (canary, scope) -> !mayContain(scope) && bytes.contains(canary) }.keys.toList()
