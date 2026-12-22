package io.hiki.app.types

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.properties.AddPropertyController
import io.hiki.app.properties.AddPropertyDraft
import io.hiki.app.properties.NameSuggestion
import io.hiki.app.properties.PropertyPrimitive
import io.hiki.app.properties.TypeChoice
import io.hiki.app.properties.TypeChoiceKey
import io.hiki.app.properties.choiceKey
import io.hiki.app.properties.valueType
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.properties.DependentPropertyChoice
import io.hiki.core.properties.declaredSelect
import io.hiki.core.properties.moveAnchor
import io.hiki.core.properties.nextChoiceColor
import io.hiki.core.properties.ExistingInstances
import io.hiki.core.properties.GroupConversionValue
import io.hiki.core.properties.OrphanedValues
import io.hiki.core.properties.PropertyUsage
import io.hiki.core.properties.RetypePlan
import io.hiki.core.properties.RemovePropertyPreview
import io.hiki.core.properties.TypeDeletionPreview
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.UNTITLED_TYPE_NAME
import io.hiki.core.properties.duplicateTypeName
import io.hiki.core.properties.nextFreeTypeName
import io.hiki.core.properties.planAddProperty
import io.hiki.core.properties.planAddSubproperty
import io.hiki.core.properties.planDeleteType
import io.hiki.core.properties.planRemoveProperty
import io.hiki.core.properties.planRenameProperty
import io.hiki.core.properties.planSetShareable
import io.hiki.core.properties.suggestPropertyNames
import io.hiki.storage.SubmitResult
import io.hiki.storage.TypePage
import io.hiki.storage.TypeSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableStateMapOf
import io.hiki.core.lang.Analysis
import io.hiki.core.lang.ItemRef
import io.hiki.core.operations.UndoGrouping
import io.hiki.core.properties.formulaEditingKey
import io.hiki.core.properties.planSetFormula
import io.hiki.core.query.ComputedSchema
import kotlin.time.TimeSource
import androidx.compose.ui.focus.FocusRequester
import io.hiki.app.code.AppLanguage
import io.hiki.app.code.HikiCodeFieldState
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.properties.ToComputed
import io.hiki.core.query.FormulaPreview
import io.hiki.core.query.FormulaPreviewRequest

/** A snackbar the type editor asks for; [undo] offers Undo for that operation. */
data class TypeMessage(val text: String, val undo: OperationId? = null)

/**
 * The type editor of a session (hiki/docs/ui-types.md): the live type registry, the overview's summaries, creating
 * types and every write as one operation in the workspace's undo scope ([host]). Use it from the UI thread.
 */
@Stable
class TypeEditing(val source: TypeEditorSource, private val host: TypeEditorHost, private val scope: CoroutineScope) {
    /** Every type and property; null until the first load. Reloaded whenever a type or property changes. */
    var registry: TypeRegistry? by mutableStateOf(null)
        private set

    /**
     * Every computed formula of the current schema (D5, `engine.computedSchema()`): "Computed · Number", the formula
     * fields' contexts, errors and cycles. Reloaded after the registry; null without an engine or before the first load.
     */
    var computedSchema: ComputedSchema? by mutableStateOf(null)
        private set

    /**
     * Formula texts that don't check, per property (ui-types.md "Saving while valid"): kept for the session and shown
     * again when the property reopens; pages keep the last working formula meanwhile.
     */
    val formulaDrafts = mutableStateMapOf<PropertyId, String>()

    /** The page each type's formula preview runs on ("On Physics ▾"), remembered per type for the session. */
    val previewItems = mutableStateMapOf<TypeId, ItemRef>()

    private val clockStart = TimeSource.Monotonic.markNow()

    /** The overview's rows (T2), loaded while the overview or search needs them; null before that. */
    var summaries: List<TypeSummary>? by mutableStateOf(null)
        private set

    private val messageChannel = Channel<TypeMessage>(Channel.UNLIMITED)

    /** Snackbars to show, in order (collected by the shell, so they outlive the screen that asked). */
    val messages: Flow<TypeMessage> = messageChannel.receiveAsFlow()

    init {
        // The first load is the changes' first signal, sent once the subscription is in place: a change committed
        // while it reads is not missed (the changes are a hot flow; `onStart` loaded before subscribing).
        scope.launch {
            source.definitionChanges.collectLatest { reloadRegistry() }
        }
    }

    suspend fun reloadRegistry() {
        registry = source.registry()
        computedSchema = source.computedSchema()
    }

    /** Reads the summaries again (the overview and search call it while shown). */
    suspend fun loadSummaries(): List<TypeSummary> = source.summaries().also { summaries = it }

    /**
     * Creates a type with the next free fallback name ("Untitled type", "Untitled type 2", …; spec "Creating a type"),
     * so it exists and syncs at once; returns its id once it is written, null if the store refused.
     */
    suspend fun createType(): TypeId? {
        val current = registry ?: source.registry()
        val typeId = TypeId.generate()
        val name = current.nextFreeTypeName(UNTITLED_TYPE_NAME)
        val result = host.submit(listOf(Change.TypeCreate(typeId, name)))?.await()
        if (result !is SubmitResult.Committed) return null
        reloadRegistry()
        return typeId
    }

    /**
     * Submits [changes] as one operation (one undo step). A rename of a type, a property or a choice also rewrites the
     * database formulas that name it (D12, `planFormulaRewrites`), in the same operation.
     */
    fun submit(changes: List<Change>): Deferred<SubmitResult>? {
        if (changes.isEmpty()) return null
        val before = registry
        if (before == null || io.hiki.core.lang.schemaRenamesOf(changes, before).isEmpty()) return host.submit(changes)
        return scope.async {
            val rewrites = source.formulaRewrites(changes, before)
            checkNotNull(host.submit(changes + rewrites)).await()
        }
    }

    /**
     * Saves a computed formula while it checks (D5.7 `planSetFormula`; nothing on an error, so pages keep the last
     * working formula). Every save of one focus session of the field joins one undo step ([endFormulaEditing] ends it).
     */
    fun saveFormula(property: PropertyDefinition, text: String, analysis: Analysis) {
        val current = registry?.property(property.id)?.takeIf { !it.deleted } ?: property
        val change = planSetFormula(current, text, analysis) ?: return
        val now = clockStart.elapsedNow().inWholeMilliseconds
        host.submitEditing(listOf(change), UndoGrouping.Editing(formulaEditingKey(current), now, untilBroken = true))
    }

    /** The formula field lost focus: its saves so far are one undo step. */
    fun endFormulaEditing() {
        host.breakEditingGroup()
    }

    fun message(text: String) {
        messageChannel.trySend(TypeMessage(text))
    }

    /** Once [deferred] is committed: a snackbar [text] with Undo. */
    fun offerUndo(deferred: Deferred<SubmitResult>?, text: String) {
        if (deferred == null) return
        scope.launch {
            val committed = deferred.await() as? SubmitResult.Committed ?: return@launch
            messageChannel.trySend(TypeMessage(text, committed.operation.operationId))
        }
    }

    /** The snackbar's Undo: only if that operation is still the workspace's newest undo step. */
    suspend fun undo(operationId: OperationId): HistoryOutcome = host.undoIfNewest(operationId)

    /** The state of one type's screen. */
    fun screen(typeId: TypeId, screenScope: CoroutineScope): TypeScreenState = TypeScreenState(typeId, this, screenScope)
}

/** What the "Add …?" dialog offers the pages that use the type (spec "Adding a property"). */
enum class FillChoice { SetValue, LeaveIncomplete, LeaveEmpty }

/** The dialogs of the type screen; only shown when there is something to decide. */
sealed interface TypeDialog {
    /** `Add “isbn” to Book?` (pages use the type); [parentId]: added as a subproperty of that Group property. */
    data class AddProperty(val create: Change.PropertyCreate, val typeName: String, val pageCount: Int, val parentId: PropertyId? = null) : TypeDialog

    /** `Change “edition” to Number?` with the dry run, or a change of a select's choices that some values won't survive. */
    data class Retype(
        val property: PropertyDefinition,
        val headline: String,
        val plan: RetypePlan,
        val rows: List<RetypeRow>,
        val summary: RetypeSummary,
        /** The snackbar after applying. */
        val doneText: String,
        /** For a Group property: which subproperties stop (or start again) applying; null otherwise. */
        val subpropertiesNote: String? = null,
    ) : TypeDialog

    /**
     * `Change “ka” to Group?` while pages hold values a group can't (VISION §3 "Groups are containers"): what happens to
     * them ([GroupValuesChoice]), with the dry run's pages and values.
     */
    data class ConvertToGroup(
        val property: PropertyDefinition,
        val plan: RetypePlan,
        val rows: List<GroupValuesRow>,
        /** The new subproperty's name "Move them into a subproperty" proposes (proposed: `ka text`). */
        val defaultSubpropertyName: String,
        /** The choices the backend can plan ([TypeEditorSource.groupValuesOptions]). */
        val options: Set<GroupValuesOption>,
        /** Which subproperties start applying again; null if none. */
        val subpropertiesNote: String? = null,
        /** The group's subproperties' names (lowercase): the new subproperty can't take one (an inline error). */
        val takenSubpropertyNames: Set<String> = emptySet(),
    ) : TypeDialog

    /**
     * `Make “grade” computed?` while pages have values for it (ui-types.md "Adding, retyping, removing"): keep them as
     * the pages' own properties, or delete them.
     */
    data class RetypeToComputed(val property: PropertyDefinition, val pageCount: Int) : TypeDialog

    /** `Remove “series” from Book?` (values exist). */
    data class RemoveProperty(val property: PropertyDefinition, val typeName: String, val preview: RemovePropertyPreview) : TypeDialog

    /** ⋮ → Delete type… */
    data class DeleteType(val typeName: String, val preview: TypeDeletionPreview, val dependents: List<DependentProperty>) : TypeDialog
}

/** One value in the retype dialog: the page, the old value, and the new one (null: won't convert). */
data class RetypeRow(val pageTitle: String, val oldValue: String, val newValue: String?)

/** A property of another type that embeds the type being deleted: "Task › review". */
data class DependentProperty(val property: PropertyDefinition, val ownerName: String)

/**
 * One type's screen (spec "Type screen"): the type from [editing]'s registry, its pages (T3), the open property, the
 * add row, the dialogs and every action as an operation.
 */
@Stable
class TypeScreenState internal constructor(
    val typeId: TypeId,
    val editing: TypeEditing,
    private val scope: CoroutineScope,
) : AddPropertyController {
    private val source: TypeEditorSource get() = editing.source

    val registry: TypeRegistry? get() = editing.registry

    /** The type, or null while loading or once it is gone (deleted, or its creation undone). */
    val type: TypeDefinition? get() = registry?.type(typeId)?.takeIf { !it.deleted }

    /** Its live top-level properties, in order (subproperties are listed under their Group property). */
    val properties: List<PropertyDefinition>
        get() = registry?.liveProperties(typeId).orEmpty()

    /**
     * The live subproperties of [property] (only a Group property has its own; a type instance's come from its type;
     * those of a property retyped away from Group are dormant and not listed).
     */
    fun childrenOf(property: PropertyDefinition): List<PropertyDefinition> = registry?.liveChildren(property.id).orEmpty()

    /** The Group property [property] is a subproperty of, or null at the top level. */
    fun parentOf(property: PropertyDefinition): PropertyId? = property.parentId

    /** How deep [property] is nested: 0 at the top level, 1 for a subproperty, … */
    fun depthOf(property: PropertyDefinition): Int = ((registry?.propertyChain(property.id)?.size ?: 1) - 1).coerceAtLeast(0)

    /** The live subproperties of [parentId], or the top level for null. */
    private fun siblingsUnder(parentId: PropertyId?): List<PropertyDefinition> =
        if (parentId == null) properties else registry?.liveChildren(parentId).orEmpty()

    /** Whether [property] gets the + and "Add subproperty": Group properties only (user decision 2026-11-15). */
    fun offersSubproperties(property: PropertyDefinition): Boolean = property.valueType == ValueType.Group

    /**
     * What the collapsed preview calls [property] without a preview name: its name, with its ancestors' for a
     * subproperty (`ka.num`); the Preview name field's placeholder.
     */
    fun defaultPreviewLabel(property: PropertyDefinition): String = registry?.dottedName(property.id) ?: property.name

    /** The Group property the add row adds under (the row shows at its children's indentation), or null: top level. */
    var addParentId: PropertyId? by mutableStateOf(null)
        private set

    /** The pages implementing it (T3); null until loaded. */
    var pages: List<TypePage>? by mutableStateOf(null)
        private set

    /** Writes the description editor's pending text (set by the screen while its editor is open). */
    var flushDescription: suspend () -> Unit = {}

    /** The expanded property (one at a time), or null. */
    var openPropertyId: PropertyId? by mutableStateOf(null)

    /** The name field (the title); a fallback name shows as its placeholder, the field empty. */
    val nameField = TextFieldState()

    var iconPickerOpen: Boolean by mutableStateOf(false)

    override var addDraft: AddPropertyDraft? by mutableStateOf(null)
        private set

    var dialog: TypeDialog? by mutableStateOf(null)
        private set

    /** The collection's usage (B5): the Type field's ranking and the add row's name suggestions. */
    private var usage: PropertyUsage? by mutableStateOf(null)

    init {
        type?.let { nameField.setTextAndPlaceCursorAtEnd(displayedName(it.name)) }
        scope.launch {
            usage = source.propertyUsage()
        }
        scope.launch {
            // The first signal is the first load (after subscribing, so no change is missed).
            source.usageChanges.collectLatest { reloadPages() }
        }
    }

    suspend fun reloadPages() {
        pages = source.pagesOfType(typeId)
    }

    /** What the name field shows for [name]: empty for a fallback name (its placeholder shows it). */
    fun displayedName(name: String): String = if (isFallbackTypeName(name)) "" else name

    /** The Type field's choices (no type that would close an embedding cycle), ranked by use. */
    val typeChoices: List<TypeChoice>
        get() {
            val current = registry ?: return emptyList()
            return typeChoicesFor(typeId, current, usage)
        }

    // region Header

    /** Enter or blur in the name: renames; empty keeps the name, a taken one is refused (T6: checked here). */
    fun commitName() {
        val current = type ?: return
        val typed = nameField.text.toString().trim()
        if (typed.isEmpty() || typed == current.name) {
            resetName()
            return
        }
        val available = registry?.isTypeNameAvailable(typed, exceptTypeId = typeId) ?: return
        if (!available) {
            editing.message(TypeTexts.nameTaken(typed))
            resetName()
            return
        }
        editing.submit(listOf(Change.TypeRename(typeId, typed)))
    }

    /** Puts the stored name back into the field (after a refusal, or when it changed elsewhere). */
    fun resetName() {
        val current = type ?: return
        val shown = displayedName(current.name)
        if (nameField.text.toString() != shown) nameField.setTextAndPlaceCursorAtEnd(shown)
    }

    fun setIcon(icon: String) {
        iconPickerOpen = false
        if (type?.icon == icon) return
        editing.submit(listOf(Change.TypeSetIcon(typeId, icon)))
    }

    /**
     * ⋮ → Duplicate (T5): "Book copy" with the properties and the description, as one operation; the copy's id once
     * written, or null. A type too large for one operation is not copied: a snackbar says so (proposed).
     */
    suspend fun duplicate(): TypeId? {
        val current = type ?: return null
        val newName = (registry ?: return null).duplicateTypeName(current.name)
        flushDescription()
        val duplication = source.planDuplicateType(typeId, newName)
        if (duplication == null) {
            editing.message(TypeTexts.tooLargeToDuplicate(current.name))
            return null
        }
        val deferred = editing.submit(duplication.changes) ?: return null
        if (deferred.await() !is SubmitResult.Committed) return null
        editing.offerUndo(deferred, "Duplicated as “$newName”.")
        editing.reloadRegistry()
        return duplication.typeId
    }

    /** ⋮ → Delete type…: the dialog with what it would affect. */
    fun requestDelete() {
        val current = type ?: return
        scope.launch {
            val preview = source.previewTypeDeletion(typeId)
            val registry = registry ?: return@launch
            val dependents = preview.dependentProperties.map { DependentProperty(it, registry.type(it.typeId)?.name.orEmpty()) }
            dialog = TypeDialog.DeleteType(current.name, preview, dependents)
        }
    }

    /** The delete dialog's answer; one operation, one undo step. */
    fun confirmDelete(pageValues: OrphanedValues, dependentChoices: Map<PropertyId, DependentPropertyChoice>) {
        val request = dialog as? TypeDialog.DeleteType ?: return
        dialog = null
        val changes = planDeleteType(typeId, pageValues, request.preview.dependentProperties, dependentChoices)
        val suffix = when {
            request.preview.pages.isEmpty() -> ""
            pageValues == OrphanedValues.Keep -> " Its values stay on the pages as their own properties."
            else -> " Its values were deleted."
        }
        editing.offerUndo(editing.submit(changes), "Deleted “${request.typeName}”.$suffix")
    }

    fun dismissDialog() {
        dialog = null
    }

    // endregion

    // region Properties

    /** A click on a collapsed property (or Done): opens it and closes the open one, or closes it. */
    fun toggleOpen(propertyId: PropertyId) {
        openPropertyId = if (openPropertyId == propertyId) null else propertyId
    }

    /** The Name field of an expanded property: Enter or blur. */
    fun renameProperty(property: PropertyDefinition, text: String): Boolean {
        val typed = text.trim()
        if (typed.isEmpty() || typed == property.name) return false
        if (!isNameFree(typed, exceptPropertyId = property.id, parentId = property.parentId)) {
            editing.message(TypeTexts.propertyNameTaken(parentName(property.parentId) ?: type?.name.orEmpty(), typed))
            return false
        }
        // Shareable values are keyed by name: they move with it (property.renameWithValues).
        val changes = if (property.shareable) planRenameProperty(property.id, typed) else listOf(Change.PropertyRename(property.id, typed))
        editing.submit(changes)
        return true
    }

    /** Picking another type in the Type field: at once without values, else the dialog with the dry run. */
    fun requestRetype(property: PropertyDefinition, key: TypeChoiceKey) {
        if (key == choiceKeyOf(property.valueType)) return
        if (key == TypeChoiceKey.Primitive(PropertyPrimitive.Computed)) {
            requestRetypeToComputed(property)
            return
        }
        scope.launch {
            val newType = retypeTarget(property, key)
            val registry = registry ?: return@launch
            val label = valueTypeName(newType, registry)
            val plan = source.planRetype(property.id, newType)
            if (property.isComputed) {
                // Away from Computed: no dialog (no values exist); the pages get no value (D5.7, `fromComputed`).
                editing.offerUndo(editing.submit(plan.changes), retypedFromComputedText(property, newType, label))
                return@launch
            }
            if (plan.closesCycle) {
                editing.message("“${property.name}” can’t contain $label: $label already contains ${type?.name.orEmpty()}.")
                return@launch
            }
            val doneText = "“${property.name}” is now $label." + when {
                plan.dormantSubproperties.isNotEmpty() -> " Its subproperties are hidden until it’s a Group again."
                plan.revivedSubproperties.isNotEmpty() -> " Its subproperties are back."
                else -> ""
            }
            val preview = plan.preview
            // To Group with values a group can't hold: the user chooses what happens to them (VISION §3), explicit
            // empties included (follow-ups 2026-11-15): they follow the chosen option like any other value.
            val toGroup = plan.toGroup
            if (toGroup != null) {
                val values = toGroup.values
                if (values.isNotEmpty()) {
                    dialog = convertToGroupDialog(property, plan, values, registry)
                } else {
                    editing.offerUndo(editing.submit(plan.changes), doneText)
                }
                return@launch
            }
            // Hiding subproperties is always asked (they leave the list); bringing them back applies like any retype.
            if (preview.converts.isEmpty() && preview.fails.isEmpty() && plan.dormantSubproperties.isEmpty()) {
                editing.offerUndo(editing.submit(plan.changes), doneText)
                return@launch
            }
            dialog = retypeDialog(property, "Change “${property.name}” to $label?", plan, newType, doneText)
        }
    }

    /**
     * The value type a retype to [key] creates. A select made from another type starts with the distinct values the
     * property already has as its choices, so they convert (proposed — for user review); otherwise it starts empty.
     */
    private suspend fun retypeTarget(property: PropertyDefinition, key: TypeChoiceKey): ValueType {
        if (key != TypeChoiceKey.Primitive(PropertyPrimitive.Select)) {
            return when (key) {
                is TypeChoiceKey.Type -> ValueType.TypeRef(key.typeId)
                is TypeChoiceKey.Primitive -> key.valueType()
            }
        }
        val dryRun = source.planRetype(property.id, ValueType.Select(emptyList())).preview
        val labels = (dryRun.fails.map { it.oldValue } + dryRun.converts.map { it.oldValue })
            .filter { it !is PropertyValue.Empty && it !is PropertyValue.ListValue && it !is PropertyValue.Group && it !is PropertyValue.Instance }
            .map { valueText(it, property.valueType).trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(MAX_DERIVED_CHOICES)
        return ValueType.Select(labels.map { SelectChoice(ChoiceId.generate(), it) })
    }

    private fun retypeDialog(property: PropertyDefinition, headline: String, plan: RetypePlan, newType: ValueType, doneText: String): TypeDialog.Retype {
        val preview = plan.preview
        val rows = preview.converts.map { RetypeRow(source.pageTitle(it.pageId), valueText(it.oldValue, property.valueType), valueText(it.newValue, newType)) } +
            preview.fails.map { RetypeRow(source.pageTitle(it.pageId), valueText(it.oldValue, property.valueType), null) }
        val subpropertiesNote = when {
            plan.dormantSubproperties.isNotEmpty() -> TypeTexts.dormantSubproperties(property.name, plan.dormantSubproperties)
            plan.revivedSubproperties.isNotEmpty() -> TypeTexts.revivedSubproperties(property.name, plan.revivedSubproperties)
            else -> null
        }
        return TypeDialog.Retype(property, headline, plan, rows.sortedBy { it.pageTitle.lowercase() }, retypeSummary(preview), doneText, subpropertiesNote)
    }

    private suspend fun convertToGroupDialog(
        property: PropertyDefinition,
        plan: RetypePlan,
        values: List<GroupConversionValue>,
        registry: TypeRegistry,
    ): TypeDialog.ConvertToGroup {
        val rows = values
            .map { value ->
                val isEmpty = value.oldValue == PropertyValue.Empty
                GroupValuesRow(
                    source.pageTitle(value.pageId),
                    if (isEmpty) TypeTexts.EMPTY_VALUE else valueText(value.oldValue, property.valueType),
                    value.canMove,
                    value.shared,
                    isEmpty,
                )
            }
            .sortedBy { it.pageTitle.lowercase() }
        val revived = plan.revivedSubproperties
        val taken = revived.filter { it.parentId == property.id }.mapTo(HashSet()) { it.name.lowercase() }
        return TypeDialog.ConvertToGroup(
            property = property,
            plan = plan,
            rows = rows,
            defaultSubpropertyName = TypeTexts.movedValuesName(property.name, valueTypeName(property.valueType, registry), taken),
            options = source.groupValuesOptions(property.id),
            subpropertiesNote = if (revived.isEmpty()) null else TypeTexts.revivedSubproperties(property.name, revived),
            takenSubpropertyNames = taken,
        )
    }

    /** The conversion dialog's answer: one operation, one undo step, planned by the backend for [choice]. */
    fun confirmConvertToGroup(choice: GroupValuesChoice) {
        val request = dialog as? TypeDialog.ConvertToGroup ?: return
        if (choice.option !in request.options) return
        dialog = null
        scope.launch {
            val plan = source.planConvertToGroup(request.property.id, choice) ?: return@launch
            // Counted from the dry run planned with the real subproperty: only what actually moves (or is deleted).
            val values = plan.toGroup?.values.orEmpty()
            val kept = when (choice) {
                is GroupValuesChoice.MoveIntoSubproperty -> values.count { !it.canMove }
                GroupValuesChoice.Delete -> values.count { it.shared }
                GroupValuesChoice.KeepAside -> 0
            }
            val text = TypeTexts.convertedToGroup(request.property.name, choice, values.size - kept, kept)
            editing.offerUndo(editing.submit(plan.changes), text)
        }
    }

    /**
     * The Type field's "Computed": at once without values (the formula starts empty and gets the focus), else the
     * keep/delete dialog with D5's count.
     */
    private fun requestRetypeToComputed(property: PropertyDefinition) {
        scope.launch {
            val values = source.previewRetypeToComputed(property.id)
            if (values.valueCount == 0) {
                retypeToComputed(property, ToComputed.Keep, hadValues = false)
            } else {
                dialog = TypeDialog.RetypeToComputed(property, values.pageCount)
            }
        }
    }

    /** The "Make “grade” computed?" dialog's answer: Keep values ([keep]) or Delete values. One operation. */
    fun confirmRetypeToComputed(keep: Boolean) {
        val request = dialog as? TypeDialog.RetypeToComputed ?: return
        dialog = null
        scope.launch { retypeToComputed(request.property, if (keep) ToComputed.Keep else ToComputed.Delete, hadValues = true) }
    }

    private suspend fun retypeToComputed(property: PropertyDefinition, toComputed: ToComputed, hadValues: Boolean) {
        val plan = source.planRetype(property.id, ValueType.Computed, toComputed = toComputed)
        val suffix = when {
            !hadValues -> ""
            toComputed == ToComputed.Keep -> " Its old values stay on the pages as their own properties."
            else -> " Its old values were deleted."
        }
        editing.offerUndo(editing.submit(plan.changes), "“${property.name}” is now computed.$suffix")
        openPropertyId = property.id
        focusFormulaOf = property.id
    }

    /**
     * "“grade” is now Number; 2 pages need a value." (ui-types.md): a required stored property starts without values,
     * so every page of the type is incomplete (a Group is never missing; one that may be empty isn't required).
     */
    private fun retypedFromComputedText(property: PropertyDefinition, newType: ValueType, label: String): String {
        val pageCount = pages?.size ?: 0
        val required = newType != ValueType.Group && !property.mayBeEmpty
        if (!required || pageCount == 0) return "“${property.name}” is now $label."
        return "“${property.name}” is now $label; ${TypeTexts.count(pageCount, "page needs", "pages need")} a value."
    }

    fun confirmRetype() {
        val request = dialog as? TypeDialog.Retype ?: return
        dialog = null
        editing.offerUndo(editing.submit(request.plan.changes), request.doneText)
    }

    /**
     * "Add choice…": a retype of the choices; adding never loses a value, so it applies at once. The new choice gets the
     * first preset colour no other choice uses (ui-select.md, user decision 2026-11-24), in the same change.
     */
    fun addChoice(property: PropertyDefinition, label: String) {
        val select = property.valueType as? ValueType.Select ?: return
        val trimmed = label.trim()
        if (trimmed.isEmpty() || select.choices.any { it.label.equals(trimmed, ignoreCase = true) }) return
        setChoices(property, select.choices + SelectChoice(ChoiceId.generate(), trimmed, color = nextChoiceColor(select.choices)))
    }

    /** Drag or Alt + arrow in the choices editor: `property.moveChoice` after the choice now before it. */
    fun moveChoice(property: PropertyDefinition, fromIndex: Int, toIndex: Int) {
        val select = property.valueType.declaredSelect ?: return
        val (choiceId, after) = moveAnchor(select.choices, fromIndex, toIndex) ?: return
        editing.submit(listOf(Change.PropertyMoveChoice(property.id, choiceId, after)))
    }

    /** The palette: `property.setChoiceColor` (a preset name, `#rrggbb`, or null). */
    fun setChoiceColor(property: PropertyDefinition, choiceId: ChoiceId, color: String?) {
        val choice = property.valueType.declaredSelect?.choices?.firstOrNull { it.id == choiceId } ?: return
        if (choice.color == color) return
        editing.submit(listOf(Change.PropertySetChoiceColor(property.id, choiceId, color)))
    }

    /** The icon picker: `property.setChoiceIcon` (an emoji, a symbol name, or null for Remove icon). */
    fun setChoiceIcon(property: PropertyDefinition, choiceId: ChoiceId, icon: String?) {
        val choice = property.valueType.declaredSelect?.choices?.firstOrNull { it.id == choiceId } ?: return
        if (choice.icon == icon) return
        editing.submit(listOf(Change.PropertySetChoiceIcon(property.id, choiceId, icon)))
    }

    /** Renaming a chip: `property.renameChoice`; another choice's label (ignoring case) is refused, as "Add choice…" does. */
    fun renameChoice(property: PropertyDefinition, choiceId: ChoiceId, label: String) {
        val choices = property.valueType.declaredSelect?.choices ?: return
        val trimmed = label.trim()
        val choice = choices.firstOrNull { it.id == choiceId } ?: return
        if (trimmed.isEmpty() || trimmed == choice.label) return
        if (choices.any { it.id != choiceId && it.label.equals(trimmed, ignoreCase = true) }) return
        editing.submit(listOf(Change.PropertyRenameChoice(property.id, choiceId, trimmed)))
    }

    /** The choices editor's actions for [property]. */
    fun choiceActions(property: PropertyDefinition): io.hiki.app.select.ChoiceEditorActions = object : io.hiki.app.select.ChoiceEditorActions {
        override fun move(fromIndex: Int, toIndex: Int) = moveChoice(property, fromIndex, toIndex)
        override fun setColor(choiceId: ChoiceId, color: String?) = setChoiceColor(property, choiceId, color)
        override fun setIcon(choiceId: ChoiceId, icon: String?) = setChoiceIcon(property, choiceId, icon)
        override fun rename(choiceId: ChoiceId, label: String) = renameChoice(property, choiceId, label)
        override fun remove(choiceId: ChoiceId) = removeChoice(property, choiceId)
    }

    /** A choice's ✕: applied at once unless some page's value is that choice, then the retype dialog shows which. */
    fun removeChoice(property: PropertyDefinition, choiceId: ChoiceId) {
        val select = property.valueType as? ValueType.Select ?: return
        setChoices(property, select.choices.filter { it.id != choiceId })
    }

    private fun setChoices(property: PropertyDefinition, choices: List<SelectChoice>) {
        val newType = ValueType.Select(choices)
        scope.launch {
            val plan = source.planRetype(property.id, newType)
            if (plan.preview.fails.isEmpty()) {
                editing.submit(plan.changes)
                return@launch
            }
            dialog = retypeDialog(property, "Change the choices of “${property.name}”?", plan, newType, "Changed the choices of “${property.name}”.")
        }
    }

    fun setPreview(property: PropertyDefinition, preview: Boolean) {
        editing.submit(listOf(Change.PropertySetPreview(property.id, preview)))
    }

    /** "Can be empty"; turning it off while pages hold explicit empties says so (they become incomplete). */
    fun setMayBeEmpty(property: PropertyDefinition, mayBeEmpty: Boolean) {
        // A Group has no "Can be empty" (VISION §3): never turned on for one.
        if (property.isGroup && mayBeEmpty) return
        scope.launch {
            val explicitEmpties = if (mayBeEmpty) 0 else source.explicitEmptyCount(property.id)
            val deferred = editing.submit(listOf(Change.PropertySetMayBeEmpty(property.id, mayBeEmpty)))
            if (explicitEmpties > 0) editing.offerUndo(deferred, "Pages where “${property.name}” is explicitly empty become incomplete.")
        }
    }

    fun setShareable(property: PropertyDefinition, shareable: Boolean) {
        val text = if (shareable) "“${property.name}” now merges with same-named shareable properties." else "“${property.name}” keeps its own value again."
        editing.offerUndo(editing.submit(planSetShareable(property.id, shareable)), text)
    }

    /** The default value; null = none ("None (missing)"). */
    fun setDefault(property: PropertyDefinition, value: PropertyValue?) {
        if (property.defaultValue == value) return
        editing.submit(listOf(Change.PropertySetDefault(property.id, value)))
    }

    /**
     * Drag to reorder: the property at [fromIndex] of [siblings] (the top level, or one Group property's
     * subproperties) goes to [toIndex] (`property.move`).
     */
    fun moveProperty(fromIndex: Int, toIndex: Int, siblings: List<PropertyDefinition> = properties) {
        val position = movedPosition(siblings, fromIndex, toIndex) ?: return
        editing.submit(listOf(Change.PropertyMove(siblings[fromIndex].id, position)))
    }

    /** The "Preview name" field: Enter or blur. Empty clears it (the preview uses [defaultPreviewLabel]). */
    fun setPreviewName(property: PropertyDefinition, text: String) {
        val typed = text.trim().ifEmpty { null }
        if (typed == property.previewName) return
        editing.submit(listOf(Change.PropertySetPreviewName(property.id, typed)))
    }

    /** "Remove property": at once without values (snackbar with Undo), else the keep/delete dialog (T4's count). */
    fun requestRemove(property: PropertyDefinition) {
        scope.launch {
            val preview = source.previewRemoveProperty(property.id)
            if (preview.valueCount == 0) {
                removeProperty(property, OrphanedValues.Keep, preview)
            } else {
                dialog = TypeDialog.RemoveProperty(property, type?.name.orEmpty(), preview)
            }
        }
    }

    fun confirmRemove(orphanedValues: OrphanedValues) {
        val request = dialog as? TypeDialog.RemoveProperty ?: return
        dialog = null
        removeProperty(request.property, orphanedValues, request.preview)
    }

    private fun removeProperty(property: PropertyDefinition, orphanedValues: OrphanedValues, preview: RemovePropertyPreview) {
        if (openPropertyId == property.id) openPropertyId = null
        val subproperties = preview.subproperties
        val removed = if (subproperties.isEmpty()) {
            "“${property.name}”"
        } else {
            "“${property.name}” and its ${TypeTexts.count(subproperties.size, "subproperty", "subproperties")}"
        }
        val text = when {
            preview.valueCount == 0 -> "Removed $removed."
            orphanedValues == OrphanedValues.Keep ->
                "Removed $removed. Its values stay on ${TypeTexts.count(preview.pageCount, "page", "pages")} as their own properties."
            subproperties.isEmpty() -> "Removed $removed and its values."
            else -> "Removed $removed and their values."
        }
        editing.offerUndo(editing.submit(planRemoveProperty(property.id, orphanedValues)), text)
    }

    // endregion

    // region Computed properties (ui-types.md "Computed properties")

    /** The computed property whose formula field takes the focus once shown (just added, or retyped to Computed). */
    var focusFormulaOf: PropertyId? by mutableStateOf(null)

    /** The Functions side sheet ("Functions reference"): open or not. */
    var functionsOpen: Boolean by mutableStateOf(false)

    /** The sheet's focus: Esc in the formula field leaves the field for the sheet, so a second Esc closes it. */
    val functionsFocus = FocusRequester()

    /** Esc in a formula field (no suggestions open): it left the field; with the sheet open, the sheet takes the focus. */
    fun onFormulaEscape() {
        if (functionsOpen) runCatching { functionsFocus.requestFocus() }
    }

    /** The formula fields of this screen, kept while it is open (their text undo, drafts, the sheet's inserts). */
    private val formulaFields = HashMap<PropertyId, HikiCodeFieldState>()

    /** The formula field focused last, and its property: where the Functions sheet inserts. */
    private var lastFormula: Pair<PropertyId, HikiCodeFieldState>? = null

    /** [property]'s formula field, starting with its draft (this session) or its stored formula. */
    fun formulaField(property: PropertyDefinition): HikiCodeFieldState = formulaFields.getOrPut(property.id) {
        HikiCodeFieldState(editing.formulaDrafts[property.id] ?: property.formula?.text.orEmpty())
    }

    /**
     * The context [property]'s formula is written in (`ComputedSchema.contextFor`: `this` = a page of the type, `editing`
     * = the property); without the engine's schema, the registry's (no computed result types).
     */
    fun formulaContext(property: PropertyDefinition): LangContext? {
        editing.computedSchema?.let { return it.contextFor(property) }
        val current = registry ?: return null
        return LangContext(LangSchema(current), setOf(property.typeId), editing = property.id, place = FormulaPlace.Computed)
    }

    /** "Number" for "Computed · Number": the working formula's result type; null without one ("no formula yet"). */
    fun resultTypeLabel(property: PropertyDefinition): String? {
        val schema = editing.computedSchema ?: return null
        val type = schema.resultType(property.id) ?: return null
        return AppLanguage.typeLabel(type, schema.schema)
    }

    /**
     * Every edit of the formula (ui-types.md "Saving while valid"): while it checks, it is saved (one undo step per
     * focus session); with an error, it is kept as the draft and pages keep the last working formula.
     */
    fun onFormulaChange(property: PropertyDefinition, text: String, analysis: Analysis) {
        if (analysis.error != null) {
            editing.formulaDrafts[property.id] = text
            return
        }
        editing.formulaDrafts.remove(property.id)
        editing.saveFormula(property, text, analysis)
    }

    /** The formula field gained or lost focus: the sheet's target; leaving ends the undo step. */
    fun onFormulaFocus(property: PropertyDefinition, field: HikiCodeFieldState, focused: Boolean) {
        if (focused) {
            lastFormula = property.id to field
            if (focusFormulaOf == property.id) focusFormulaOf = null
        } else {
            editing.endFormulaEditing()
        }
    }

    /**
     * Puts the stored formula into a field that isn't being edited and has no draft (it changed elsewhere: an undo,
     * another device, a rename's rewrite).
     */
    fun syncFormulaField(property: PropertyDefinition, field: HikiCodeFieldState, focused: Boolean) {
        if (focused || editing.formulaDrafts.containsKey(property.id)) return
        val stored = property.formula?.text.orEmpty()
        if (field.text != stored) field.setText(stored)
    }

    /**
     * A click on an example of the Functions sheet: inserted at the caret of the last focused formula field (its own
     * text undo; the change saves like typing). Without an open one, a snackbar says so.
     */
    fun insertExample(insertion: String) {
        val target = lastFormula?.takeIf { (propertyId, _) -> openPropertyId == propertyId && registry?.property(propertyId)?.isComputed == true }
        if (target == null) {
            editing.message(TypeTexts.NO_FORMULA_FIELD)
            return
        }
        target.second.insert(insertion)
    }

    /** The preview's page ("On Physics ▾"), remembered per type for the session; null: the engine's first page. */
    var previewItem: ItemRef?
        get() = editing.previewItems[typeId]
        set(value) {
            if (value == null) editing.previewItems.remove(typeId) else editing.previewItems[typeId] = value
        }

    /** The draft [text] of [property] evaluated on the preview page ([all]: every page's value, for the picker). */
    suspend fun previewFormula(property: PropertyDefinition, text: String, all: Boolean = false): FormulaPreview? =
        source.previewFormula(FormulaPreviewRequest(typeId, property.id, text, previewItem, all))

    // endregion

    // region Adding a property

    fun startAdding() {
        addParentId = null
        addDraft = AddPropertyDraft()
        if (usage == null) scope.launch { usage = source.propertyUsage() }
    }

    /**
     * The + of a Group property, or "Add subproperty" in its settings: the add row at its children's indentation
     * (name and a required type, as at the top level).
     */
    fun startAddingSubproperty(parent: PropertyDefinition) {
        if (!offersSubproperties(parent)) return
        addParentId = parent.id
        addDraft = AddPropertyDraft()
        if (usage == null) scope.launch { usage = source.propertyUsage() }
    }

    override fun cancelAdding() {
        addDraft = null
        addParentId = null
    }

    /** Add: at once if no page uses the type, else the dialog asks what those pages get. */
    override fun confirmAdding() {
        val draft = addDraft ?: return
        val valueType = draft.valueType ?: return
        val name = draft.name.text.toString().trim()
        if (name.isEmpty()) return
        val current = type ?: return
        val parentId = addParentId
        val siblings = siblingsUnder(parentId)
        if (!isNameFree(name, parentId = parentId)) {
            editing.message(TypeTexts.propertyNameTaken(parentName(parentId) ?: current.name, name))
            return
        }
        addDraft = null
        addParentId = null
        val create = Change.PropertyCreate(
            propertyId = PropertyId.generate(),
            typeId = typeId,
            name = name,
            valueType = valueType,
            position = appendPosition(siblings),
        )
        if (valueType == ValueType.Computed) {
            // Nothing to fill on existing pages: added at once, opened with the caret in its formula (ui-types.md).
            editing.offerUndo(editing.submit(planAdding(create, parentId, ExistingInstances.LeaveIncomplete)), "Added “$name”. Pages show it once the formula works.")
            openPropertyId = create.propertyId
            focusFormulaOf = create.propertyId
            return
        }
        scope.launch {
            val pageCount = source.pagesOfType(typeId).size
            // A Group property is simply there on every page (never missing or empty): nothing to ask (VISION §3).
            if (pageCount == 0 || valueType == ValueType.Group) {
                editing.submit(planAdding(create, parentId, ExistingInstances.LeaveIncomplete))
                openPropertyId = create.propertyId
            } else {
                dialog = TypeDialog.AddProperty(create, current.name, pageCount, parentId)
            }
        }
    }

    /** The add operation: a top-level property, or a subproperty of [parentId] (`property.createChild`). */
    private fun planAdding(create: Change.PropertyCreate, parentId: PropertyId?, fill: ExistingInstances): List<Change> {
        if (parentId == null) return planAddProperty(create, fill)
        val child = Change.PropertyCreateChild(
            propertyId = create.propertyId,
            parentId = parentId,
            name = create.name,
            valueType = create.valueType,
            mayBeEmpty = create.mayBeEmpty,
            shareable = create.shareable,
            defaultValue = create.defaultValue,
            position = create.position,
        )
        return planAddSubproperty(child, fill)
    }

    /** The name of the Group property [parentId] (its subproperties' "… already has “x”."). */
    private fun parentName(parentId: PropertyId?): String? = parentId?.let { id -> registry?.property(id)?.name }

    /** Whether no sibling under [parentId] (the top level for null) but [exceptPropertyId] is called [name] (T6). */
    private fun isNameFree(name: String, exceptPropertyId: PropertyId? = null, parentId: PropertyId? = null): Boolean =
        registry?.isPropertyNameAvailable(typeId, name.trim(), exceptPropertyId, parentId) ?: false

    /** The "Add …?" dialog's answer; [value] for [FillChoice.SetValue]. Afterwards the property opens expanded. */
    fun confirmAddDialog(choice: FillChoice, value: PropertyValue?) {
        val request = dialog as? TypeDialog.AddProperty ?: return
        dialog = null
        val name = request.create.name
        val pages = TypeTexts.count(request.pageCount, "page", "pages")
        val parentId = request.parentId
        // A Group is never "may be empty" (the planners throw): it has nothing to leave empty (VISION §3).
        if (choice == FillChoice.LeaveEmpty && request.create.valueType == ValueType.Group) return
        val (changes, text) = when (choice) {
            FillChoice.SetValue -> {
                val filled = value ?: return
                planAdding(request.create, parentId, ExistingInstances.SetValue(filled)) to
                    "Added “$name”; $pages got “${valueText(filled, request.create.valueType)}”."
            }
            FillChoice.LeaveIncomplete -> planAdding(request.create, parentId, ExistingInstances.LeaveIncomplete) to
                "Added “$name”; $pages ${if (request.pageCount == 1) "is" else "are"} incomplete until it’s filled."
            FillChoice.LeaveEmpty -> planAdding(request.create.copy(mayBeEmpty = true), parentId, ExistingInstances.LeaveEmpty) to
                "Added “$name”; it’s empty on $pages."
        }
        editing.offerUndo(editing.submit(changes), text)
        openPropertyId = request.create.propertyId
    }

    /** Names used on pages (B5) that the type doesn't have yet. */
    override suspend fun nameSuggestions(query: String): List<NameSuggestion> {
        val loaded = usage ?: return emptyList()
        val taken = siblingsUnder(addParentId).mapTo(HashSet()) { it.name }
        return suggestPropertyNames(loaded, query, taken, NAME_SUGGESTION_LIMIT)
            .map { NameSuggestion(it.name, it.usualValueType.choiceKey, it.usualValueType) }
    }

    // endregion

    private companion object {
        const val NAME_SUGGESTION_LIMIT = 5

        /** A select made from existing values gets at most this many choices. */
        const val MAX_DERIVED_CHOICES = 50
    }
}
