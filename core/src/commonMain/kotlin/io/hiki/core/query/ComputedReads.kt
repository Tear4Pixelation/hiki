package io.hiki.core.query

import io.hiki.core.databases.ComputedResult
import io.hiki.core.lang.Analysis
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.HikiLanguage
import io.hiki.core.lang.ItemRef
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.compareTitles
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.lang.queryShape
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId

/**
 * A draft formula to preview without saving it (D5.4; ui-types.md "Formula field", preview "On Physics ▾ → 2.3").
 * [typeId] owns the property; [editing] is the property (null for one not created yet); [item] the page (or embedded
 * instance) to preview on, null = the first of [FormulaPreview.pages]; [all]: also the value on every item.
 */
data class FormulaPreviewRequest(
    val typeId: TypeId,
    val editing: PropertyId?,
    val text: String,
    val item: ItemRef? = null,
    val all: Boolean = false,
)

/** An item the preview picker offers: a page of the type, or an embedded instance of it ([holder]: "review"). */
data class FormulaPreviewPage(val item: ItemRef, val title: String, val holder: String?)

/**
 * The preview (D5.4). [analysis]: the draft checked in its place (the field's error, "Returns Number"); [item] the item
 * previewed on and [value] its value there (null: the formula doesn't work, or there is nothing to preview on);
 * [perPage] every item's value when asked for (the picker's hints); [pages] what the picker lists, by title. States of
 * ui-types.md: [Analysis.empty] "Write a formula…", no [pages] "No Subject pages…", an error "No preview until…".
 */
data class FormulaPreview(
    val analysis: Analysis,
    val item: ItemRef?,
    val value: ComputedResult?,
    val perPage: List<Pair<ItemRef, ComputedResult>>,
    val pages: List<FormulaPreviewPage>,
)

/** The context a draft of [request] is checked in: `this` = an item of its type, `editing` its property (D5.1). */
fun previewContext(index: QueryIndex, request: FormulaPreviewRequest): LangContext =
    LangContext(index.computed.langSchema, setOf(request.typeId), editing = request.editing, place = FormulaPlace.Computed)

/** What the index must hold to preview [request] (D4.2): the type itself, what the draft reads and their computed reads. */
fun previewRequirements(index: QueryIndex, request: FormulaPreviewRequest, language: HikiLanguage = hikiLanguage()): ViewEvaluator.Requirements {
    val types = LinkedHashSet<TypeId>()
    val pages = LinkedHashSet<PageId>()
    types += request.typeId
    val program = language.analyze(request.text, previewContext(index, request)).program
    if (program != null) {
        val shape = program.queryShape()
        types += shape.readTypes
        pages += shape.pageIds
        if (shape.readsChildren) {
            val holders = index.pagesHolding(request.typeId)
            pages += index.allPages.filter { it.parentId in holders }.map { it.id }
        }
    }
    val computed = index.computed.schema()
    types += computed.typesNeededBy(types)
    val registry = index.registry
    for (typeId in types.toList()) types += registry.embeddedTransitively(typeId)
    val allPages = program?.queryShape()?.readsAllPages == true ||
        types.any { typeId -> registry.liveDefinitions(typeId).any { it.isComputed && computed.effective(it.id).readsAllPages } }
    return ViewEvaluator.Requirements(types, pages, allPages)
}

/** Evaluates [request]'s draft on the index (which holds [previewRequirements]); nothing is saved or cached. */
fun previewFormula(index: QueryIndex, request: FormulaPreviewRequest, language: HikiLanguage = hikiLanguage()): FormulaPreview {
    val analysis = language.analyze(request.text, previewContext(index, request))
    val registry = index.registry
    val pages = index.allItems(setOf(request.typeId)).map { item ->
        val holder = if (item.path.isRoot) null else item.path.segments.lastOrNull { it is PathSegment.Property }
            ?.let { registry.property((it as PathSegment.Property).propertyId)?.name }
        FormulaPreviewPage(item, index.title(item), holder)
    }.sortedWith { first, second -> compareTitles(first.title, second.title).takeIf { it != 0 } ?: first.item.pageId.value.compareTo(second.item.pageId.value) }
    val item = request.item ?: pages.firstOrNull()?.item
    val value = item?.let { index.computed.preview(analysis, it, request.typeId) }
    val perPage = if (request.all && analysis.isValid && analysis.error == null) {
        pages.mapNotNull { page -> index.computed.preview(analysis, page.item, request.typeId)?.let { page.item to it } }
    } else {
        emptyList()
    }
    return FormulaPreview(analysis, item, value, perPage, pages)
}

/**
 * What the computed values of [pageId] read (D5.4 `observeComputed`): the index must hold them, and a change to them
 * re-reads the page's values. [dependencies] for matching index deltas, like a view's.
 */
fun pageComputedRequirements(index: QueryIndex, pageId: PageId): Pair<ViewEvaluator.Requirements, ViewDependencies> {
    val computed = index.computed.schema()
    val registry = index.registry
    val types = LinkedHashSet<TypeId>()
    val pages = LinkedHashSet<PageId>()
    pages += pageId
    var today = false
    var children = false
    var anyChildren = false
    var allPages = false
    val ownTypes = index.itemsOnPage(pageId).mapNotNullTo(LinkedHashSet()) { it.typeId }
    for (typeId in ownTypes) {
        for (property in registry.liveDefinitions(typeId)) {
            if (!property.isComputed) continue
            val effective = computed.effective(property.id)
            types += effective.types
            pages += effective.pages
            today = today || effective.readsToday
            children = children || effective.readsChildren
            anyChildren = anyChildren || effective.nestedChildren
            allPages = allPages || effective.readsAllPages
        }
    }
    types += computed.typesNeededBy(types)
    for (typeId in types.toList()) types += registry.embeddedTransitively(typeId)
    if (children || anyChildren) pages += index.allPages.filter { it.parentId == pageId }.map { it.id }
    val dependencies = ViewDependencies.of(types, pages, pageId.takeIf { children }, today, registry, anyChildren = anyChildren, allPages = allPages)
    return ViewEvaluator.Requirements(types, pages, allPages) to dependencies
}
