package io.hiki.app.properties

import io.hiki.core.model.EntityKind
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.properties.PagePreview
import io.hiki.core.properties.PageProperties
import io.hiki.core.properties.PageValueTree
import io.hiki.core.properties.isTagsPath
import io.hiki.core.properties.tagsOf
import io.hiki.core.properties.PrimitiveKind
import io.hiki.core.properties.PropertyUsage
import io.hiki.core.properties.TypeChoice as CoreTypeChoice
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.resolvePageProperties
import io.hiki.core.properties.resolvePreview
import io.hiki.core.properties.typeChoice
import io.hiki.storage.SqliteHikiStore
import io.hiki.app.data.storeChanges
import io.hiki.storage.databases.DatabaseEngine
import io.hiki.core.lang.ItemRef
import io.hiki.core.model.PropertyId
import io.hiki.core.query.ComputedSchema
import io.hiki.core.query.ComputedTrace
import io.hiki.core.query.ComputedValue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/*
 * The read side of the page-properties UI (hiki/docs/ui-properties.md, "Backend work required"): everything is read in
 * one go from the store ([StorePageProperties]); the writes are the core planners (planAddType, planKeepSeparate,
 * planSetTags, …), called by [PagePropertiesState] and submitted through the page editor as one operation each.
 */

/** A page's properties as read in one go. */
data class PagePropertiesSnapshot(
    val pageId: PageId,
    val properties: PageProperties,
    val registry: TypeRegistry,
    /** The page's value rows (live and deleted), for the planners and nested rows. */
    val rows: List<PropertyValueRow>,
    val memberships: List<TypeMembership>,
    /** The collapsed preview (B3): a line per type, then the own properties this page previews. */
    val preview: PagePreview,
    /** This page's preview overrides per path, nested ones included (B2, §1.8): true shows, false hides. */
    val pageOverrides: Map<ValuePath, Boolean>,
    /** The page's title ("Physics · grade" in the formula popover). */
    val pageTitle: String = "",
    /** D5: the computed formulas of the schema (result types for the rows' icons, the popover's formula); null: none. */
    val computedSchema: ComputedSchema? = null,
    /** D5: the page's computed values by `PropertyEntry.path` (`engine.observeComputed`), merged in by the state. */
    val computedValues: Map<ValuePath, ComputedValue> = emptyMap(),
) {
    /** The page's tags (B4), deduplicated, in order. */
    val tags: List<String> get() = properties.tags
}

/** A name used on other pages (B5), with the value type most often used for it there. */
data class NameSuggestion(val name: String, val usualType: TypeChoiceKey, val usualValueType: ValueType)

/** A choice in the add row's type dropdown: a primitive or one of the collection's types. */
sealed interface TypeChoiceKey {
    data class Primitive(val primitive: PropertyPrimitive) : TypeChoiceKey

    data class Type(val typeId: TypeId) : TypeChoiceKey
}

/**
 * The primitives an own property can be created with, in their fixed order ("Choose a type" → Primitives). [keywords]
 * are extra search words (common synonyms), lowercase: "choices" finds Select (ui-select.md).
 */
enum class PropertyPrimitive(val label: String, val description: String, val keywords: kotlin.collections.List<String> = emptyList()) {
    Text("Text", "Any text"),
    Number("Number", "A number"),
    Checkbox("Checkbox", "Yes or no"),
    Date("Date", "A day"),
    DateTime("Date & time", "A day and a time"),
    Select("Select", "One of a few choices", listOf("choices", "options", "dropdown", "enum")),
    Tag("Tag", "One of the workspace’s tags"),
    List("List", "Several text values"),
    Group("Group", "Nested properties without a type"),

    /** Types only (ui-types.md "Computed properties"): never offered for a page's own properties. */
    Computed("Computed", "Calculated by a formula; read-only on pages"),
}

/** The primitives a page's own property can have: all but Computed (computed properties live on types; VISION §4). */
val OwnPropertyPrimitives: List<PropertyPrimitive> = PropertyPrimitive.entries.filter { it != PropertyPrimitive.Computed }

/** The UI's key for a core dropdown entry (B5's ranking). */
val CoreTypeChoice.key: TypeChoiceKey
    get() = when (this) {
        is CoreTypeChoice.Type -> TypeChoiceKey.Type(typeId)
        is CoreTypeChoice.Primitive -> TypeChoiceKey.Primitive(
            when (kind) {
                PrimitiveKind.Text -> PropertyPrimitive.Text
                PrimitiveKind.Number -> PropertyPrimitive.Number
                PrimitiveKind.Checkbox -> PropertyPrimitive.Checkbox
                PrimitiveKind.Date -> PropertyPrimitive.Date
                PrimitiveKind.DateTime -> PropertyPrimitive.DateTime
                PrimitiveKind.Select -> PropertyPrimitive.Select
                PrimitiveKind.List -> PropertyPrimitive.List
                PrimitiveKind.Group -> PropertyPrimitive.Group
                PrimitiveKind.Computed -> PropertyPrimitive.Computed
                PrimitiveKind.Tag -> PropertyPrimitive.Tag
            },
        )
    }

/** The dropdown entry a value type belongs to (a list is "List", an instance its type). */
val ValueType.choiceKey: TypeChoiceKey get() = typeChoice.key

/** What the properties UI reads; implemented over the local store by [StorePageProperties]. */
interface PagePropertiesSource {
    /** Reads everything the section shows for [pageId]. */
    suspend fun load(pageId: PageId): PagePropertiesSnapshot

    /**
     * Emits once when subscribed (the first load: it then misses no change, see [io.hiki.app.data.storeChanges]), then
     * when a page's properties may have changed (a commit touching properties, or a rebase).
     */
    val invalidations: Flow<Unit>

    /** B5: own names and value types across the collection; loaded once when the add row opens. */
    suspend fun propertyUsage(): PropertyUsage

    /** B6: whether [pageId]'s properties were left expanded on this device (pages open collapsed). */
    suspend fun isExpanded(pageId: PageId): Boolean

    /** B6: remembers [expanded] for [pageId] on this device (local state, not an operation). */
    suspend fun setExpanded(pageId: PageId, expanded: Boolean)

    /** The tags used on live pages (B4), for the editor's `#tag` menu (docs/editor.md §12); loaded when it opens. */
    suspend fun workspaceTags(): List<WorkspaceTag> = emptyList()

    /** D5: [pageId]'s computed values, live (`engine.observeComputed`), by the slot path of each computed property. */
    fun observeComputed(pageId: PageId): Flow<Map<ValuePath, ComputedValue>> = emptyFlow()

    /** D5: the formula popover's value and inputs of [propertyId] on [item] (`engine.traceComputed`); null: unknown. */
    suspend fun traceComputed(item: ItemRef, propertyId: PropertyId): ComputedTrace? = null
}

/** A tag used in the workspace, and on how many live pages. */
data class WorkspaceTag(val name: String, val pageCount: Int)

/**
 * The distinct tags of the live [pages] (not in the trash, not under a trashed page) among [values]: deduplicated
 * case-insensitively (the most common spelling wins, then the first in page order), each with its page count.
 * Pure; computed in the app from every value row until the store has a query for it (follow-up, docs/editor.md §12).
 */
fun collectWorkspaceTags(pages: Collection<Page>, values: Collection<PropertyValueRow>): List<WorkspaceTag> {
    val pagesById = pages.associateBy { it.id }
    val liveCache = HashMap<PageId, Boolean>()
    fun isLive(pageId: PageId): Boolean = liveCache.getOrPut(pageId) {
        val page = pagesById[pageId] ?: return@getOrPut false
        !page.deleted && (page.parentId?.let(::isLive) ?: true)
    }
    val spellings = LinkedHashMap<String, MutableMap<String, Int>>()
    val tagRows = values.filter { !it.deleted && isTagsPath(it.path) }.groupBy { it.pageId }
    for ((pageId, rows) in tagRows) {
        if (!isLive(pageId)) continue
        for (tag in tagsOf(PageValueTree(pageId, rows))) {
            val counts = spellings.getOrPut(tag.lowercase()) { LinkedHashMap() }
            counts[tag] = (counts[tag] ?: 0) + 1
        }
    }
    return spellings.values.map { counts ->
        WorkspaceTag(counts.maxBy { it.value }.key, counts.values.sum())
    }
}

/** [PagePropertiesSource] over the local store. */
class StorePageProperties(
    private val store: SqliteHikiStore,
    /** The session's query engine: computed values (D5); null where they aren't needed. */
    private val engine: DatabaseEngine? = null,
) : PagePropertiesSource {
    override suspend fun load(pageId: PageId): PagePropertiesSnapshot {
        val view = store.stateView
        val registry = store.loadTypeRegistry()
        val memberships = view.membershipsOfPage(pageId)
        val rows = view.valuesOfPage(pageId)
        val overrides = view.previewOverridesOfPage(pageId)
        val properties = resolvePageProperties(pageId, memberships, rows, registry)
        val hasComputed = properties.entries.any { it.computed }
        return PagePropertiesSnapshot(
            pageId = pageId,
            properties = properties,
            registry = registry,
            rows = rows,
            memberships = memberships,
            preview = resolvePreview(properties, overrides, registry),
            pageOverrides = overrides.filter { it.pageId == pageId && it.show != null }.associate { it.path to it.show!! },
            pageTitle = view.page(pageId)?.title.orEmpty(),
            computedSchema = if (hasComputed) engine?.let { current -> current.awaitApplied(); current.computedSchema() } else null,
        )
    }

    override fun observeComputed(pageId: PageId): Flow<Map<ValuePath, ComputedValue>> = engine?.observeComputed(pageId) ?: emptyFlow()

    override suspend fun traceComputed(item: ItemRef, propertyId: PropertyId): ComputedTrace? = engine?.traceComputed(item, propertyId)

    override val invalidations: Flow<Unit> =
        storeChanges(store.writer.events) { event -> event.rowWrites.any { it.entityKind in PropertyEntityKinds } }

    override suspend fun propertyUsage(): PropertyUsage = store.loadPropertyUsage()

    override suspend fun isExpanded(pageId: PageId): Boolean = store.isPropertiesExpanded(pageId)

    override suspend fun setExpanded(pageId: PageId, expanded: Boolean) {
        store.setPropertiesExpanded(pageId, expanded)
    }

    override suspend fun workspaceTags(): List<WorkspaceTag> = collectWorkspaceTags(store.loadAllPages(), store.loadAllValues())

    private companion object {
        val PropertyEntityKinds = setOf(EntityKind.Type, EntityKind.Property, EntityKind.Membership, EntityKind.Value, EntityKind.Preview)
    }
}
