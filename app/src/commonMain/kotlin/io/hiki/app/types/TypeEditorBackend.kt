package io.hiki.app.types

import io.hiki.app.data.storeChanges
import io.hiki.app.editor.EditorStore
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.properties.ToGroupValues
import io.hiki.core.properties.ComputedRetypeValues
import io.hiki.core.properties.ExistingInstances
import io.hiki.core.properties.ToComputed
import io.hiki.core.properties.previewRetypeToComputed
import io.hiki.core.operations.UndoGrouping
import io.hiki.core.query.ComputedSchema
import io.hiki.core.query.FormulaPreview
import io.hiki.core.query.FormulaPreviewRequest
import io.hiki.storage.databases.DatabaseEngine
import io.hiki.core.properties.PropertyUsage
import io.hiki.core.properties.RetypePlan
import io.hiki.core.properties.TypeDeletionPreview
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.claimedContainers
import io.hiki.core.properties.planRetype
import io.hiki.core.properties.RemovePropertyPreview
import io.hiki.core.properties.TypeDuplication
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.TypePage
import io.hiki.storage.TypeSummary
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow

/*
 * The type editor's backend seam (hiki/docs/ui-types.md): what the screens read ([TypeEditorSource]) and where they
 * send their operations ([TypeEditorHost]). The reads are the store's type-editor queries (T1–T6, properties.md §8):
 * [TypeSummary] (T2), [TypePage] (T3), [RemovePropertyPreview] (T4), [TypeDuplication] (T5). Nothing here ever writes.
 */

/** What the type editor reads; implemented over the local store by [StoreTypeEditorSource]. */
interface TypeEditorSource {
    /**
     * Emits once when subscribed (the first load: it then misses no change, see [io.hiki.app.data.storeChanges]), then
     * when types or properties may have changed (a commit touching them, or a rebase).
     */
    val definitionChanges: Flow<Unit>

    /**
     * Emits once when subscribed (the first load), then when the pages using types may have changed (memberships,
     * values, pages; or a rebase).
     */
    val usageChanges: Flow<Unit>

    /** Every type and property (deleted ones included); they are few. */
    suspend fun registry(): TypeRegistry

    /**
     * D12 (G20): the `database.set`s that rewrite the database queries and footer formulas naming what [changes]
     * rename, to go into the same operation; [before] is the registry before them.
     */
    suspend fun formulaRewrites(changes: List<Change>, before: TypeRegistry): List<Change> = emptyList()

    /** T2: every live type with its counts and its description's first line, by name. */
    suspend fun summaries(): List<TypeSummary>

    /** T3: the live pages implementing [typeId], sorted by title, with whether the type is incomplete on each. */
    suspend fun pagesOfType(typeId: TypeId): List<TypePage>

    /** T4: the dry run of removing [propertyId] from its type. */
    suspend fun previewRemoveProperty(propertyId: PropertyId): RemovePropertyPreview

    /** How many values of [propertyId] are explicitly empty (turning "Can be empty" off makes their pages incomplete). */
    suspend fun explicitEmptyCount(propertyId: PropertyId): Int

    /**
     * T5: one operation creating a copy of [typeId] called [newName] (new ids, its properties and description, no
     * memberships); null if it would not fit one operation.
     */
    suspend fun planDuplicateType(typeId: TypeId, newName: String): TypeDuplication?

    /**
     * T1: the store the description editor of [typeId] writes through (its page is `descriptionPageIdOf(typeId)`): the
     * first block write also creates the hidden description page ([TypeDescriptionStore]).
     */
    suspend fun descriptionStore(typeId: TypeId): EditorStore

    /**
     * The retype dry run and its operation (`planRetype`): [toComputed] says what a retype to Computed does with the
     * stored values, [fromComputed] what the pages get when a computed property becomes stored (D5.7).
     */
    suspend fun planRetype(
        propertyId: PropertyId,
        newType: ValueType,
        toComputed: ToComputed = ToComputed.Keep,
        fromComputed: ExistingInstances = ExistingInstances.LeaveIncomplete,
    ): RetypePlan

    /** D5: how many pages and values a retype of [propertyId] to Computed releases ("4 pages have values for it"). */
    suspend fun previewRetypeToComputed(propertyId: PropertyId): ComputedRetypeValues = ComputedRetypeValues(0, 0)

    /**
     * D5: every computed formula of the current schema, inferred (`engine.computedSchema()`), once the engine has seen
     * every write so far: result types ("Computed · Number"), errors, cycles and each formula field's context. Null
     * without an engine.
     */
    suspend fun computedSchema(): ComputedSchema? = null

    /** D5: a draft formula evaluated without saving it (the field's preview and its page picker); null without an engine. */
    suspend fun previewFormula(request: FormulaPreviewRequest): FormulaPreview? = null

    /** What deleting [typeId] would affect (`previewTypeDeletion`). */
    suspend fun previewTypeDeletion(typeId: TypeId): TypeDeletionPreview

    /** Own names and value types across the collection (B5): the add row's suggestions and the type ranking. */
    suspend fun propertyUsage(): PropertyUsage

    /** The title of [pageId] as the sidebar shows it ("Untitled" if unknown). */
    fun pageTitle(pageId: PageId): String

    /**
     * The choices a conversion of [propertyId] to Group can plan (VISION §3 "Groups are containers"): all three, except
     * moving the values into a subproperty when the property is nested too deep to get one.
     */
    suspend fun groupValuesOptions(propertyId: PropertyId): Set<GroupValuesOption>

    /**
     * The retype of [propertyId] to Group with [choice] for its existing values (`planRetype(…, ValueType.Group,
     * toGroup)`): [RetypePlan.changes] are the one operation, [RetypePlan.toGroup] the dry run. Null if that choice
     * can't be planned.
     */
    suspend fun planConvertToGroup(propertyId: PropertyId, choice: GroupValuesChoice): RetypePlan?
}

/** The backend's option for [this] ([ToGroupValues]); moving gets a fresh subproperty id. */
fun GroupValuesChoice.toGroupValues(): ToGroupValues = when (this) {
    is GroupValuesChoice.MoveIntoSubproperty -> ToGroupValues.MoveIntoSubproperty(PropertyId.generate(), name)
    GroupValuesChoice.KeepAside -> ToGroupValues.KeepAside
    GroupValuesChoice.Delete -> ToGroupValues.Delete
}

/** The three ways a conversion to Group handles the property's existing values (VISION §3 "Groups are containers"). */
enum class GroupValuesOption { MoveIntoSubproperty, KeepAside, Delete }

/** What the user chose for the existing values when a property becomes a Group. */
sealed interface GroupValuesChoice {
    val option: GroupValuesOption

    /** Each value moves into a new subproperty called [name] (recommended). */
    data class MoveIntoSubproperty(val name: String) : GroupValuesChoice {
        override val option: GroupValuesOption get() = GroupValuesOption.MoveIntoSubproperty
    }

    /** The values stay as they are, unconverted: those pages become incomplete. */
    data object KeepAside : GroupValuesChoice {
        override val option: GroupValuesOption get() = GroupValuesOption.KeepAside
    }

    /** The values are deleted. */
    data object Delete : GroupValuesChoice {
        override val option: GroupValuesOption get() = GroupValuesOption.Delete
    }
}

/** Where the type editor sends its operations: the workspace's undo scope, one undo step each. */
interface TypeEditorHost {
    /** Queues [changes] as one operation; null if there was nothing to submit. */
    fun submit(changes: List<Change>): Deferred<SubmitResult>?

    /**
     * Queues [changes] as one operation joining the open editing group [grouping] (D10.1: every save of a computed
     * formula during one focus session of its field is one undo step).
     */
    fun submitEditing(changes: List<Change>, grouping: UndoGrouping.Editing): Deferred<SubmitResult>? = submit(changes)

    /** Ends the open editing group (the formula field lost focus). */
    fun breakEditingGroup() {}

    /** Undoes the workspace's newest step if it is still [operationId] (a snackbar's Undo). */
    suspend fun undoIfNewest(operationId: OperationId): HistoryOutcome
}

/** [TypeEditorSource] over the local store. */
class StoreTypeEditorSource(
    private val store: SqliteHikiStore,
    /** The session's query engine: computed formulas (D5); null in tests that don't need them. */
    private val engine: DatabaseEngine? = null,
    private val titleOf: (PageId) -> String?,
) : TypeEditorSource {
    override val definitionChanges: Flow<Unit> = changesTouching(setOf(EntityKind.Type, EntityKind.Property))

    override val usageChanges: Flow<Unit> =
        changesTouching(setOf(EntityKind.Type, EntityKind.Property, EntityKind.Membership, EntityKind.Value, EntityKind.Page))

    private fun changesTouching(kinds: Set<EntityKind>): Flow<Unit> =
        storeChanges(store.writer.events) { event -> event.rowWrites.any { it.entityKind in kinds } }

    override suspend fun registry(): TypeRegistry = store.loadTypeRegistry()

    /**
     * D12 (G20, G51): a rename rewrites every formula naming it, in the same operation: database queries and footers,
     * inline formulas, saved views and computed properties' formulas. G22: renaming a shareable property also moves its
     * shared column keys (`view.renameSharedField`): the blocks' come with [io.hiki.core.databases.planFormulaRewrites],
     * the saved views' from [io.hiki.core.databases.planSharedFieldRenames].
     */
    override suspend fun formulaRewrites(changes: List<Change>, before: TypeRegistry): List<Change> {
        val renames = io.hiki.core.lang.schemaRenamesOf(changes, before)
        if (renames.isEmpty()) return emptyList()
        val savedViews = store.loadAllSavedViews()
        return io.hiki.core.databases.planFormulaRewrites(store.loadDatabaseBlocks(), before, renames).changes +
            io.hiki.core.databases.planInlineFormulaRewrites(store.loadInlineFormulaBlocks(), before, renames).changes +
            io.hiki.core.databases.planSavedViewFormulaRewrites(savedViews, before, renames).changes +
            io.hiki.core.databases.planComputedFormulaRewrites(before, renames).changes +
            io.hiki.core.databases.planSharedFieldRenames(emptyList(), savedViews, before, renames)
    }

    override suspend fun summaries(): List<TypeSummary> = store.loadTypeSummaries()

    override suspend fun pagesOfType(typeId: TypeId): List<TypePage> = store.pagesOfType(typeId)

    override suspend fun previewRemoveProperty(propertyId: PropertyId): RemovePropertyPreview = store.previewRemoveProperty(propertyId)

    override suspend fun explicitEmptyCount(propertyId: PropertyId): Int = liveValuesOf(propertyId).count { it.second == PropertyValue.Empty }

    override suspend fun planDuplicateType(typeId: TypeId, newName: String): TypeDuplication? = store.planDuplicateType(typeId, newName)

    override suspend fun descriptionStore(typeId: TypeId): EditorStore =
        TypeDescriptionStore(HikiEditorStore(store), typeId, store.loadTypeDescriptionPage(typeId))

    override suspend fun planRetype(propertyId: PropertyId, newType: ValueType, toComputed: ToComputed, fromComputed: ExistingInstances): RetypePlan =
        planRetype(store.stateView, propertyId, newType, toComputed = toComputed, fromComputed = fromComputed)

    override suspend fun previewRetypeToComputed(propertyId: PropertyId): ComputedRetypeValues {
        val property = store.stateView.property(propertyId)?.takeIf { !it.deleted } ?: return ComputedRetypeValues(0, 0)
        return previewRetypeToComputed(store.stateView, property)
    }

    override suspend fun computedSchema(): ComputedSchema? {
        val current = engine ?: return null
        current.awaitApplied()
        return current.computedSchema()
    }

    override suspend fun previewFormula(request: FormulaPreviewRequest): FormulaPreview? {
        val current = engine ?: return null
        current.awaitApplied()
        return current.previewFormula(request)
    }

    override suspend fun groupValuesOptions(propertyId: PropertyId): Set<GroupValuesOption> {
        val canMove = planConvertToGroup(propertyId, GroupValuesChoice.MoveIntoSubproperty(PROBE_NAME)) != null
        return if (canMove) GroupValuesOption.entries.toSet() else setOf(GroupValuesOption.KeepAside, GroupValuesOption.Delete)
    }

    override suspend fun planConvertToGroup(propertyId: PropertyId, choice: GroupValuesChoice): RetypePlan? = try {
        planRetype(store.stateView, propertyId, ValueType.Group, choice.toGroupValues())
    } catch (refused: IllegalArgumentException) {
        // Nested too deep to get a subproperty, or the property is gone.
        null
    }

    override suspend fun previewTypeDeletion(typeId: TypeId): TypeDeletionPreview = store.previewTypeDeletion(typeId)

    override suspend fun propertyUsage(): PropertyUsage = store.loadPropertyUsage()

    override fun pageTitle(pageId: PageId): String = titleOf(pageId) ?: UNTITLED_PAGE

    /** The live values of [propertyId] on every container of its type: (page, value). */
    private suspend fun liveValuesOf(propertyId: PropertyId): List<Pair<PageId, PropertyValue>> {
        val view = store.stateView
        val property = view.property(propertyId)?.takeIf { !it.deleted } ?: return emptyList()
        return claimedContainers(view, property.typeId).mapNotNull { container ->
            val row = view.value(container.pageId, container.path.child(property.slotSegment))
            if (row == null || row.deleted) null else container.pageId to row.value
        }
    }

    private companion object {
        const val UNTITLED_PAGE = "Untitled"

        /** The subproperty name of the dry run deciding whether moving is possible at all (never written). */
        const val PROBE_NAME = "probe"
    }
}
