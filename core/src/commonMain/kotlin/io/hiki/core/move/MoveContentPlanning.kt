package io.hiki.core.move

import io.hiki.core.accounts.TypeChoiceReasons
import io.hiki.core.accounts.TypeChoices
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.TreeReader
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TemplateBundle
import io.hiki.core.properties.TemplateType
import io.hiki.core.properties.planImportTemplate

/*
 * Moving and copying pages to another workspace, the content part (docs/move-across-workspaces.md §2.2, §3.1,
 * decisions 1, 3 and 6 of 2026-11-24). Pure planners over rows read from the source; the server pushes the resulting
 * changes into the target as the mover's own operations, so the target's writer authorizes every one of them like a
 * client push (A19): page.create needs Edit on the parent (or CreateTopLevel), type.create needs EditSchema, values
 * need Edit on the page.
 */

/** The rows of the moved subtrees as they are in the source: pages top-down, then their live rows. */
data class MoveExport(
    val roots: List<PageId>,
    /** Every page of the subtrees, parents first, trashed descendants included. */
    val pages: List<Page>,
    val blocks: List<Block>,
    val memberships: List<TypeMembership>,
    val values: List<PropertyValueRow>,
    val previews: List<PagePreviewOverride>,
    /** The live comment threads of the pages (docs/comments.md §4.2 "Move a page across workspaces"). */
    val commentThreads: List<io.hiki.core.model.CommentThreadRow> = emptyList(),
    /** Every comment of [commentThreads], deleted ones included (a deleted first comment stays "Comment deleted"). */
    val comments: List<io.hiki.core.model.CommentRow> = emptyList(),
) {
    val pageIds: Set<PageId> by lazy { pages.map { it.id }.toSet() }

    /** The types the moved pages use: their memberships, `p:` values' properties and instance headers. */
    fun usedTypeIds(propertyTypes: Map<PropertyId, TypeId>): Set<TypeId> {
        val used = LinkedHashSet<TypeId>()
        memberships.forEach { used += it.typeId }
        for (row in values) {
            for (segment in row.path.segments) if (segment is PathSegment.Property) propertyTypes[segment.propertyId]?.let { used += it }
            (row.value as? PropertyValue.Instance)?.let { used += it.typeId }
        }
        return used
    }

    /** Rough size of the rows, for the quota check and the size limit. */
    val bytes: Long by lazy {
        pages.sumOf { 64L + it.title.length } + blocks.sumOf { 64L + it.text.length } + values.sumOf { 96L + it.path.storageKey.length } +
            memberships.size * 64L + previews.size * 64L + commentThreads.size * 256L + comments.sumOf { 128L + it.body.length }
    }
}

/**
 * Reads [roots] and their subtrees from [view]: the pages (trashed descendants included; the caller refuses trashed
 * roots), their live blocks, live memberships, live values and preview overrides. Description pages never appear (they
 * aren't in the page tree).
 */
suspend fun exportSubtrees(view: TreeReader, roots: List<PageId>): MoveExport {
    val pages = ArrayList<Page>()
    val queue = ArrayDeque<PageId>()
    for (root in roots) {
        val page = view.page(root) ?: continue
        pages += page
        queue += root
    }
    while (queue.isNotEmpty()) {
        val parent = queue.removeFirst()
        for (child in view.childPages(parent).sortedBy { it.position }) {
            if (child.descriptionOf != null) continue
            pages += child
            queue += child.id
        }
    }
    val blocks = ArrayList<Block>()
    val memberships = ArrayList<TypeMembership>()
    val values = ArrayList<PropertyValueRow>()
    val previews = ArrayList<PagePreviewOverride>()
    val threads = ArrayList<io.hiki.core.model.CommentThreadRow>()
    val comments = ArrayList<io.hiki.core.model.CommentRow>()
    for (page in pages) {
        blocks += view.blocksOfPage(page.id).filter { !it.deleted }.sortedBy { it.position }
        memberships += view.membershipsOfPage(page.id).filter { !it.deleted }
        values += view.valuesOfPage(page.id).filter { !it.deleted }.sortedBy { it.path.depth }
        previews += view.previewOverridesOfPage(page.id).filter { it.show != null }
        for (thread in view.commentThreadsOfPage(page.id).filter { !it.deleted }.sortedBy { it.createdAt }) {
            threads += thread
            comments += view.commentsOfThread(thread.id).sortedBy { it.createdAt }
        }
    }
    return MoveExport(roots, pages, blocks, memberships, values, previews, threads, comments)
}

// ---------------------------------------------------------------------------------------------------------------
// Types (decision 6)

/**
 * How one type of the moved pages lands in the target.
 *
 * - [TypeChoices.BRING_COPY]: the definition is inserted with its **own ids** (types and properties are unique per
 *   file, so the same ids are free in the target; a move and later moves back find it again). If the target already
 *   has the type id (an earlier move brought it), that copy is reused and nothing is created.
 * - [TypeChoices.USE_THEIRS]: [propertyMap] re-keys values to [targetTypeId]'s properties, [choiceMap] select choices by
 *   label; unmapped values become own properties.
 * - [TypeChoices.KEEP_AS_PROPERTIES]: no membership; every value becomes an own property.
 */
data class TypeResolution(
    val typeId: TypeId,
    val name: String,
    val choice: String,
    val defaultChoice: String,
    val options: Map<String, String?>,
    val targetTypeId: TypeId? = null,
    val targetTypeName: String? = null,
    val propertyMap: Map<PropertyId, PropertyId> = emptyMap(),
    val choiceMap: Map<ChoiceId, ChoiceId> = emptyMap(),
    /** Used properties without a match in "use theirs" (by name). */
    val unmatched: List<String> = emptyList(),
    /** For BRING_COPY: true when the target already has this type id (nothing to create). */
    val reused: Boolean = false,
) {
    val lossy: Boolean get() = choice == TypeChoices.KEEP_AS_PROPERTIES || (choice == TypeChoices.USE_THEIRS && unmatched.isNotEmpty())
}

/**
 * Resolves each type of [source] (the bundle of the used types, closed over value types) against the target's live
 * types [target] (by name, case-insensitive) and type ids [targetTypeIds]. Defaults per decision 6: the target's type
 * when the name matches and every used property matches by name and kind (select: every used choice by label); else
 * bring a copy when [mayEditSchema]; else keep as page properties. [overrides] (typeId → choice) are honored when
 * available, else the default stands.
 */
fun planTypeResolution(
    source: TemplateBundle,
    usedProperties: Set<PropertyId>,
    usedChoices: Set<ChoiceId>,
    target: List<TemplateType>,
    targetTypeIds: Set<TypeId>,
    mayEditSchema: Boolean,
    overrides: Map<TypeId, String> = emptyMap(),
): List<TypeResolution> = source.types.map { template ->
    val type = template.type
    val used = template.properties.filter { it.id in usedProperties }
    val theirs = target.firstOrNull { it.type.id != type.id && it.type.name.equals(type.name, ignoreCase = true) }
    val match = theirs?.let { matchProperties(used, it, usedChoices) }
    val reused = type.id in targetTypeIds
    val options = linkedMapOf(
        TypeChoices.USE_THEIRS to (if (theirs != null) null else TypeChoiceReasons.NO_SUCH_TYPE),
        TypeChoices.BRING_COPY to (if (reused || mayEditSchema) null else TypeChoiceReasons.NEEDS_SCHEMA_EDIT),
        TypeChoices.KEEP_AS_PROPERTIES to null,
    )
    val default = when {
        reused -> TypeChoices.BRING_COPY
        match != null && match.unmatched.isEmpty() -> TypeChoices.USE_THEIRS
        mayEditSchema -> TypeChoices.BRING_COPY
        else -> TypeChoices.KEEP_AS_PROPERTIES
    }
    val choice = overrides[type.id]?.takeIf { it in options && options[it] == null } ?: default
    TypeResolution(
        typeId = type.id,
        name = type.name,
        choice = choice,
        defaultChoice = default,
        options = options,
        targetTypeId = if (choice == TypeChoices.USE_THEIRS) theirs?.type?.id else if (choice == TypeChoices.BRING_COPY) type.id else null,
        targetTypeName = if (choice == TypeChoices.USE_THEIRS) theirs?.type?.name else null,
        propertyMap = if (choice == TypeChoices.USE_THEIRS) match?.properties.orEmpty() else emptyMap(),
        choiceMap = if (choice == TypeChoices.USE_THEIRS) match?.choices.orEmpty() else emptyMap(),
        unmatched = match?.unmatched.orEmpty(),
        reused = reused,
    )
}

private class PropertyMatch(val properties: Map<PropertyId, PropertyId>, val choices: Map<ChoiceId, ChoiceId>, val unmatched: List<String>)

private fun matchProperties(used: List<PropertyDefinition>, theirs: TemplateType, usedChoices: Set<ChoiceId>): PropertyMatch {
    val properties = LinkedHashMap<PropertyId, PropertyId>()
    val choices = LinkedHashMap<ChoiceId, ChoiceId>()
    val unmatched = ArrayList<String>()
    for (property in used) {
        val other = theirs.properties.firstOrNull { it.name.equals(property.name, ignoreCase = true) && it.parentId == null == (property.parentId == null) }
        if (other == null || kindOf(other.valueType) != kindOf(property.valueType) || property.valueType.containsTypeRef()) {
            unmatched += property.name
            continue
        }
        val mine = selectChoices(property.valueType)
        val theirChoices = selectChoices(other.valueType)
        var allChoices = true
        for (choice in mine.filter { it.id in usedChoices }) {
            val counterpart = theirChoices.firstOrNull { it.label.equals(choice.label, ignoreCase = true) }
            if (counterpart == null) allChoices = false else choices[choice.id] = counterpart.id
        }
        if (!allChoices) {
            unmatched += property.name
            continue
        }
        properties[property.id] = other.id
    }
    return PropertyMatch(properties, choices, unmatched)
}

internal fun kindOf(type: ValueType): String = when (type) {
    is ValueType.ListOf -> "list(" + kindOf(type.element) + ")"
    else -> type::class.simpleName ?: "?"
}

internal fun ValueType.containsTypeRef(): Boolean = when (this) {
    is ValueType.TypeRef -> true
    is ValueType.ListOf -> element.containsTypeRef()
    else -> false
}

internal fun selectChoices(type: ValueType): List<io.hiki.core.model.SelectChoice> = when (type) {
    is ValueType.Select -> type.choices
    is ValueType.ListOf -> selectChoices(type.element)
    else -> emptyList()
}

/**
 * The changes that create the types resolved as [TypeChoices.BRING_COPY] (and not [TypeResolution.reused]) with their
 * own ids, "Book 2" when the target has another type named Book ([targetTypeNames]). Reuses
 * [planImportTemplate]'s ordering and naming with an id supply that hands back each definition's own id.
 */
fun planBroughtTypes(source: TemplateBundle, resolutions: List<TypeResolution>, targetTypeNames: Set<String>): Pair<List<Change>, Map<TypeId, String>> {
    val brought = resolutions.filter { it.choice == TypeChoices.BRING_COPY && !it.reused }.map { it.typeId }.toSet()
    if (brought.isEmpty()) return emptyList<Change>() to emptyMap()
    val bundle = TemplateBundle(source.formatVersion, source.types.filter { it.type.id in brought })
    val ids = ArrayDeque(bundle.types.map { it.type.id.value } + bundle.types.flatMap { it.properties }.map { it.id.value })
    val plan = planImportTemplate(bundle, targetTypeNames) { ids.removeFirst() }
    return plan.changes to plan.createdTypes
}

// ---------------------------------------------------------------------------------------------------------------
// Content

/**
 * Where the subtrees go and with which ids: [parentId] the destination (null: top level), [rootPositions] one position
 * per root (computed by the server among the destination's children), [pageIds] / [blockIds] the id each source row
 * gets in the target (the same id unless it clashes, decision 1, or the mode is copy, decision 3).
 */
data class MovePlacement(
    val parentId: PageId?,
    val rootPositions: Map<PageId, FractionalIndex>,
    val pageIds: Map<PageId, PageId>,
    val blockIds: Map<BlockId, BlockId>,
)

/** What [planMoveContent] produced: the changes and, per released type, the own properties its values became. */
data class MoveContentPlan(val changes: List<Change>, val released: Map<TypeId, List<String>>)

/**
 * The changes that recreate [export] in the target under [placement], with values re-keyed by [resolutions] (by
 * source type id) and [propertyTypes] (each source property's type and definition). Order: pages top-down, blocks,
 * memberships, own declarations, values parents first, previews, then `page.delete` for trashed pages (they stay in
 * the target's trash). Links `hiki:page/<id>` in the blocks to pages that got a new id are rewritten.
 */
fun planMoveContent(
    export: MoveExport,
    placement: MovePlacement,
    resolutions: Map<TypeId, TypeResolution>,
    properties: Map<PropertyId, PropertyDefinition>,
): MoveContentPlan {
    val changes = ArrayList<Change>()
    val rootSet = export.roots.toSet()
    fun pageIdOf(source: PageId): PageId = placement.pageIds[source] ?: source
    for (page in export.pages) {
        val parent = if (page.id in rootSet) placement.parentId else page.parentId?.let(::pageIdOf)
        val position = if (page.id in rootSet) placement.rootPositions.getValue(page.id) else page.position
        changes += Change.PageCreate(pageIdOf(page.id), parent, position, page.title)
    }
    val renamedPages = placement.pageIds.filter { (from, to) -> from != to }
    for (block in export.blocks) {
        changes += Change.BlockCreate(placement.blockIds[block.id] ?: block.id, pageIdOf(block.pageId), block.position, rewriteLinks(block.text, renamedPages))
    }
    for (membership in export.memberships) {
        val resolution = resolutions[membership.typeId] ?: continue
        val targetType = when (resolution.choice) {
            TypeChoices.BRING_COPY -> membership.typeId
            TypeChoices.USE_THEIRS -> resolution.targetTypeId
            else -> null
        } ?: continue
        changes += Change.PageAddType(pageIdOf(membership.pageId), targetType)
    }
    val released = LinkedHashMap<TypeId, MutableList<String>>()
    val ownNames = export.values.groupBy { it.pageId }.mapValues { (_, rows) ->
        rows.mapNotNull { (it.path.segments.firstOrNull() as? PathSegment.Name)?.name?.lowercase() }.toMutableSet()
    }.toMutableMap()
    val releasedNames = HashMap<Pair<PageId, PropertyId>, String>()
    val declared = HashSet<Pair<PageId, String>>()
    val valueChanges = ArrayList<Change>()
    // `value.declare` needs its row: every declaration goes after the values (a move of 2026-11-25 failed on "no value at n:status").
    val declarations = ArrayList<Change>()
    for (row in export.values) {
        val rewrite = rewritePath(row.path, resolutions, properties) { propertyId ->
            releasedNames.getOrPut(row.pageId to propertyId) {
                val definition = properties[propertyId]
                val base = definition?.name ?: propertyId.value
                val taken = ownNames.getOrPut(row.pageId) { mutableSetOf() }
                var name = base
                var suffix = 2
                while (name.lowercase() in taken) name = "$base (${suffix++})"
                taken += name.lowercase()
                definition?.let { released.getOrPut(it.typeId) { mutableListOf() }.let { list -> if (base !in list) list += base } }
                name
            }
        } ?: continue
        val pageId = pageIdOf(row.pageId)
        // An own value that came from a typed one keeps its kind (a select its choices): declared after the values.
        for ((path, type) in rewrite.declarations) {
            if (declared.add(pageId to path.storageKey)) declarations += Change.ValueDeclare(pageId, path, type)
        }
        row.declaredType?.let { type ->
            if (rewrite.path.segments.size == 1 && declared.add(pageId to rewrite.path.storageKey)) declarations += Change.ValueDeclare(pageId, rewrite.path, type)
        }
        val value = rewriteValue(row.value, rewrite.released, resolutions)
        valueChanges += Change.ValueSet(pageId, rewrite.path, value, row.position)
    }
    changes += valueChanges
    changes += declarations
    for (preview in export.previews) {
        val rewrite = rewritePath(preview.path, resolutions, properties) { null } ?: continue
        if (rewrite.released) continue
        changes += Change.PageSetPreview(pageIdOf(preview.pageId), rewrite.path, preview.show)
    }
    for (page in export.pages) {
        if (page.deleted) changes += Change.PageDelete(pageIdOf(page.id))
    }
    return MoveContentPlan(changes, released)
}

private class PathRewrite(val path: ValuePath, val released: Boolean, val declarations: List<Pair<ValuePath, ValueType>>)

/**
 * [path] in the target: `p:` segments of brought types stay, of "use theirs" types map to their counterpart, else
 * become own `n:` segments named by [releasedName] (null: drop the row). Shared segments stay only when every type is
 * brought along; otherwise they become own segments of their name.
 */
private fun rewritePath(
    path: ValuePath,
    resolutions: Map<TypeId, TypeResolution>,
    properties: Map<PropertyId, PropertyDefinition>,
    releasedName: (PropertyId) -> String?,
): PathRewrite? {
    val allBrought = resolutions.values.all { it.choice == TypeChoices.BRING_COPY }
    val segments = ArrayList<PathSegment>()
    var released = false
    val declarations = ArrayList<Pair<ValuePath, ValueType>>()
    for (segment in path.segments) {
        when (segment) {
            is PathSegment.Property -> {
                val definition = properties[segment.propertyId]
                val resolution = definition?.let { resolutions[it.typeId] }
                if (definition?.valueType is ValueType.Computed) return null
                val mapped = when (resolution?.choice) {
                    TypeChoices.BRING_COPY -> segment
                    TypeChoices.USE_THEIRS -> resolution.propertyMap[segment.propertyId]?.let { PathSegment.Property(it) }
                    else -> null
                }
                if (mapped != null) {
                    segments += mapped
                } else {
                    val name = releasedName(segment.propertyId) ?: return null
                    segments += PathSegment.Name(name)
                    released = true
                    definition?.valueType?.takeIf { !it.containsTypeRef() && it !is ValueType.Group }?.let { declarations += ValuePath(segments.toList()) to it }
                }
            }
            is PathSegment.Shared -> if (allBrought) segments += segment else {
                segments += PathSegment.Name(segment.name)
                released = true
            }
            else -> segments += segment
        }
    }
    return PathRewrite(ValuePath(segments), released, declarations)
}

private fun rewriteValue(value: PropertyValue, released: Boolean, resolutions: Map<TypeId, TypeResolution>): PropertyValue = when (value) {
    is PropertyValue.Select -> {
        val mapped = resolutions.values.firstNotNullOfOrNull { it.choiceMap[value.choiceId] }
        if (mapped != null && !released) PropertyValue.Select(mapped) else value
    }
    is PropertyValue.Instance -> {
        val resolution = resolutions[value.typeId]
        when (resolution?.choice) {
            TypeChoices.BRING_COPY -> value
            TypeChoices.USE_THEIRS -> resolution.targetTypeId?.let { PropertyValue.Instance(it) } ?: PropertyValue.Group
            else -> PropertyValue.Group
        }
    }
    else -> value
}

private val PAGE_LINK = Regex("hiki:page/([0-9a-fA-F-]{36})")

/** [text] with every `hiki:page/<id>` link to a key of [renamed] pointing at its new id. */
fun rewriteLinks(text: String, renamed: Map<PageId, PageId>): String {
    if (renamed.isEmpty() || !text.contains("hiki:page/")) return text
    return PAGE_LINK.replace(text) { match ->
        val target = renamed[PageId(match.groupValues[1].lowercase())]
        if (target == null) match.value else "hiki:page/${target.value}"
    }
}

/** The pages' own changes that take [roots] out of a workspace: trash the roots, then purge every page (purges alone). */
fun planRemoval(export: MoveExport): Pair<List<Change>, List<Change>> =
    export.roots.map { Change.PageDelete(it) } to export.pages.reversed().map { Change.PagePurge(it.id) }
