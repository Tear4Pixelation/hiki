package io.hiki.app.properties

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.ElementId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.OrphanedValues
import io.hiki.core.properties.PropertyUsage
import io.hiki.core.properties.TakenOverValue
import io.hiki.core.properties.defaultRows
import io.hiki.core.properties.deleteSubtreeChanges
import io.hiki.core.properties.isReservedPropertyName
import io.hiki.core.properties.nestedDefaultRows
import io.hiki.core.properties.planAddOwnProperty
import io.hiki.core.properties.planAddType
import io.hiki.core.properties.planKeepSeparate
import io.hiki.core.properties.planRemoveType
import io.hiki.core.properties.planSetTags
import io.hiki.core.properties.planSetValue
import io.hiki.core.properties.previewAddType
import io.hiki.core.properties.rankTypeChoices
import io.hiki.core.properties.suggestPropertyNames
import io.hiki.storage.SubmitResult
import io.hiki.core.query.ComputedValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where the properties of a page send their operations: the page editor's pipeline, one undo step each. */
interface PropertiesHost {
    /** Queues [changes] as one operation in the page's undo scope; null if there was nothing to submit. */
    fun submit(changes: List<Change>): Deferred<SubmitResult>?

    /** Undoes the page's newest undo step if it is still the operation [operationId] (a snackbar's Undo). */
    suspend fun undoIfNewest(operationId: OperationId): HistoryOutcome
}

/** A snackbar the properties ask for (shown through the app's one snackbar host). */
data class PropertiesMessage(val text: String, val action: PropertiesMessageAction? = null)

sealed interface PropertiesMessageAction {
    val label: String

    /** Undo, through the page's undo stack. */
    data class Undo(val operationId: OperationId) : PropertiesMessageAction {
        override val label: String get() = "Undo"
    }

    /** After a re-attach: move the values back to the page's own properties (VISION §3, `planKeepSeparate`). */
    data class KeepSeparate(val typeId: TypeId, val reattached: List<TakenOverValue>) : PropertiesMessageAction {
        override val label: String get() = "Keep separate"
    }
}

/**
 * The add row's draft (spec "Adding a property"): a top-level own property, or with [parent] a subproperty of that own
 * group (user decision: subproperties need a type too).
 */
@Stable
class AddPropertyDraft(val parent: ValuePath = ValuePath.ROOT) {
    val name = TextFieldState()
    var choice: TypeChoiceKey? by mutableStateOf(null)

    /** The usual value type of a picked name suggestion (a list's element, a select's choices); used while [choice] matches it. */
    var suggestedType: ValueType? by mutableStateOf(null)

    val isReady: Boolean get() = name.text.isNotBlank() && choice != null

    /** The value type the new own property gets. */
    val valueType: ValueType?
        get() {
            val key = choice ?: return null
            return suggestedType?.takeIf { it.choiceKey == key } ?: key.valueType()
        }

    /** The type dropdown is open. */
    var typeMenuOpen: Boolean by mutableStateOf(false)

    /** The "Choose a type" dialog is open. */
    var chooseDialogOpen: Boolean by mutableStateOf(false)
}

/**
 * What the add row ([AddRow]) needs from its owner: the page's properties, or a type's properties in the type editor
 * (hiki/docs/ui-types.md "Adding a property": the same add row).
 */
interface AddPropertyController {
    /** The open add row's draft, or null. */
    val addDraft: AddPropertyDraft?

    fun cancelAdding()

    /** Add (or Enter with a name and a type). */
    fun confirmAdding()

    /** Names to suggest while typing [query] (B5). */
    suspend fun nameSuggestions(query: String): List<NameSuggestion>
}

/** The remove-type dialog, shown only when the type has values on the page. */
data class RemoveTypeRequest(val typeId: TypeId, val typeName: String, val values: List<TypeValue>)

/**
 * The state of one page's properties (hiki/docs/ui-properties.md): the snapshot from [source], the UI-only state
 * (expanded, open rows, the add row, dialogs) and every action as an operation through [host]. Not thread-safe: use it
 * from the UI thread ([scope] runs there).
 */
@Stable
class PagePropertiesState(
    val pageId: PageId,
    private val source: PagePropertiesSource,
    private val host: PropertiesHost,
    private val scope: CoroutineScope,
) : AddPropertyController {
    var snapshot: PagePropertiesSnapshot? by mutableStateOf(null)
        private set

    /** The view of [snapshot]; null until the first load. */
    var view: PropertiesView? by mutableStateOf(null)
        private set

    /** Expanded or collapsed; pages open collapsed and the choice is remembered per page on this device (B6). */
    var expanded: Boolean by mutableStateOf(false)
        private set

    /** Incremented by each expand the user makes: the body's staggered entry plays for it (not on page open). */
    var entryGeneration: Int by mutableIntStateOf(0)
        private set

    /** Instances and groups opened in the body (UI state, not persisted). */
    val openPaths = mutableStateMapOf<ValuePath, Boolean>()

    /** The own property being renamed inline, or null. */
    var renamingPath: ValuePath? by mutableStateOf(null)

    /** The list whose inline "add" field is open, or null. */
    var listAddingPath: ValuePath? by mutableStateOf(null)

    /** Whether the tags line is being edited. */
    var editingTags: Boolean by mutableStateOf(false)

    /** The add row, or null while "+ Add property" is a button. */
    override var addDraft: AddPropertyDraft? by mutableStateOf(null)
        private set

    var removeTypeRequest: RemoveTypeRequest? by mutableStateOf(null)
        private set

    /** A value field to focus once it is composed (a new property). */
    var pendingFocusPath: ValuePath? by mutableStateOf(null)

    /** The collection's own names and value types (B5), loaded when the add row opens; null before that. */
    private var usage: Deferred<PropertyUsage>? = null

    /** The type dropdown's ranking (B5), from [usage]. */
    private var typeUsage: Map<TypeChoiceKey, Int> = emptyMap()

    private val messageChannel = Channel<PropertiesMessage>(Channel.UNLIMITED)

    /** Snackbars to show, in order. */
    val messages: Flow<PropertiesMessage> = messageChannel.receiveAsFlow()

    /**
     * The page's latest computed values (`engine.observeComputed`), by slot path. Declared before the `init` below: its
     * coroutines run on other threads and may read it before a later declaration was initialized (null, a crash).
     */
    private var computedValues: Map<ValuePath, ComputedValue> = emptyMap()

    /**
     * One [reload] at a time, in order (also declared before `init`, which reloads): the one that reads last shows
     * last, so an older read (an invalidation's) never replaces a newer one (an explicit reload's).
     */
    private val reloading = Mutex()

    init {
        scope.launch {
            // Before the first load, so a page left expanded opens expanded (without the entry animation).
            expanded = source.isExpanded(pageId)
            // The first signal is the first load, sent once subscribed: a commit while it reads is not missed.
            source.invalidations.collectLatest { reload() }
        }
        scope.launch {
            // D5: the computed values are a separate live read, merged into the rows.
            source.observeComputed(pageId).collect { values ->
                // Under the reload lock: on another thread, a merge into the snapshot read before a reload's show would
                // put that older snapshot back over the newer one.
                reloading.withLock {
                    computedValues = values
                    snapshot?.let { current -> show(current.copy(computedValues = values)) }
                }
            }
        }
    }

    /** Reads the page's properties again. */
    suspend fun reload() {
        reloading.withLock {
            show(source.load(pageId).copy(computedValues = computedValues))
        }
    }

    private fun show(loaded: PagePropertiesSnapshot) {
        snapshot = loaded
        view = buildPropertiesView(loaded, typeUsage)
    }

    // region Computed properties (ui-properties.md "Computed properties on pages")

    /** The row whose formula popover is open, or null. */
    var formulaPopoverPath: ValuePath? by mutableStateOf(null)

    /** The formula popover of [row]: its formula, its value and inputs on this page (`engine.traceComputed`). */
    suspend fun formulaPopover(row: PropertyRow): FormulaPopoverContent? {
        val loaded = snapshot ?: return null
        val property = row.definition ?: return null
        val typeName = loaded.registry.type(property.typeId)?.name.orEmpty()
        val value = loaded.computedValues[row.path]
        val trace = value?.let { source.traceComputed(it.item, property.id) }
        val schema = loaded.computedSchema
        val context = schema?.contextFor(property)
            ?: io.hiki.core.lang.LangContext(io.hiki.core.lang.LangSchema(loaded.registry), setOf(property.typeId), editing = property.id, place = io.hiki.core.lang.FormulaPlace.Computed)
        return FormulaPopoverContent(
            title = "${loaded.pageTitle.ifEmpty { "Untitled" }} · ${row.name}",
            icon = typeIcon(loaded.registry.type(property.typeId)?.icon),
            sub = "Computed by the $typeName type, read-only. Defined once on the type, so every $typeName page has it.",
            formula = property.formula?.text,
            context = context,
            inputs = trace?.inputs.orEmpty(),
            result = trace?.result ?: value?.result ?: io.hiki.core.databases.ComputedResult.NoFormula,
            typeName = typeName,
        )
    }

    // endregion

    // region Expand and collapse

    fun toggleExpanded() {
        expanded = !expanded
        if (expanded) entryGeneration++
        val remembered = expanded
        scope.launch { source.setExpanded(pageId, remembered) }
    }

    fun toggleOpen(path: ValuePath) {
        if (openPaths[path] == true) openPaths.remove(path) else openPaths[path] = true
    }

    // endregion

    // region Values

    /** Commits a text or number field: Enter or blur. A non-number is rejected with a snackbar (the UI reverts). */
    fun commitText(row: PropertyRow, raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            if (row.display == RowDisplay.Empty || row.row == null) return true
            clear(row)
            return true
        }
        val value = if (row.valueType == ValueType.Number) {
            val number = normalizeNumber(trimmed)
            if (number == null) {
                messageChannel.trySend(PropertiesMessage("“$trimmed” isn’t a number."))
                return false
            }
            PropertyValue.Number(number)
        } else {
            PropertyValue.Text(trimmed)
        }
        if (row.row?.value == value) return true
        setValue(row.path, value)
        return true
    }

    fun setChecked(row: PropertyRow, checked: Boolean) = setValue(row.path, PropertyValue.Checkbox(checked))

    /** A day from the date picker; for a date-time the time of day is kept (09:00 for a new one). */
    fun setDate(row: PropertyRow, date: CalendarDate) {
        val value = if (row.valueType == ValueType.DateTime) {
            val time = (row.row?.value as? PropertyValue.DateTime)?.dateTime?.substringAfter('T', "")?.takeIf { it.isNotEmpty() } ?: "09:00:00Z"
            PropertyValue.DateTime("${date.iso}T$time")
        } else {
            PropertyValue.Date(date.iso)
        }
        setValue(row.path, value)
    }

    fun setChoice(row: PropertyRow, choiceId: ChoiceId) = setValue(row.path, PropertyValue.Select(choiceId))

    /**
     * A tag from the tag picker (G30, properties.md §1.10): normalized like the tags line (`#Physics ` → `Physics`); the
     * same tag (ignoring case) writes nothing; text that leaves no valid tag is refused with a snackbar.
     */
    fun setTag(row: PropertyRow, text: String) {
        val tag = TagPicker.tag(text) ?: run {
            messageChannel.trySend(PropertiesMessage("“${text.trim()}” isn’t a tag."))
            return
        }
        val current = (row.row?.value as? PropertyValue.Tag)?.tag
        if (current == tag) return
        setValue(row.path, PropertyValue.Tag(tag))
    }

    /**
     * "Create “…”" in an own select's menu (proposed): declares the select again with [label] as a new last choice and
     * picks it, in one operation. An existing choice of that label (ignoring case) is picked instead.
     */
    fun createChoice(row: PropertyRow, label: String) {
        val trimmed = label.trim()
        if (!row.isOwn || trimmed.isEmpty()) return
        val select = row.valueType as? ValueType.Select ?: return
        select.choices.firstOrNull { it.label.equals(trimmed, ignoreCase = true) }?.let { return setChoice(row, it.id) }
        val choice = SelectChoice(ChoiceId.generate(), trimmed)
        submit(
            listOf(
                Change.ValueDeclare(pageId, row.path, ValueType.Select(select.choices + choice)),
                valueSet(row.path, PropertyValue.Select(choice.id)),
            ),
        )
    }

    /** "Set to empty", "Set empty" in the date picker, "Empty" in a select menu. */
    fun setEmpty(row: PropertyRow) {
        // A group is never empty itself (VISION §3).
        if (row.isGroup) return
        setValue(row.path, PropertyValue.Empty)
    }

    /** Clearing: a property that may be empty becomes Empty, one that may not becomes missing (spec "Values"). */
    private fun clear(row: PropertyRow) {
        // Never a group: a group is never empty or missing itself (VISION §3); only its fields are cleared.
        if (row.isGroup) return
        if (row.mayBeEmpty) setValue(row.path, PropertyValue.Empty) else submit(deleteSubtreeChanges(pageId, row.path, rows()))
    }

    /** A missing instance or group: creates it (with the type's defaults) so its rows can be filled. */
    fun createContainer(row: PropertyRow) {
        val type = row.valueType
        scope.launch {
            val changes = ArrayList<Change>()
            when (type) {
                is ValueType.TypeRef -> {
                    changes += planValue(row.path, PropertyValue.Instance(type.typeId))
                    val registry = snapshot?.registry ?: return@launch
                    for ((path, value) in defaultRows(type.typeId, row.path, registry)) changes += valueSet(path, value)
                }
                ValueType.Group -> {
                    changes += planValue(row.path, PropertyValue.Group)
                    // A typed Group property's group gets its subproperties' defaults (§1.8).
                    val definition = row.definition
                    val registry = snapshot?.registry
                    if (definition != null && registry != null) {
                        for ((path, value) in nestedDefaultRows(definition, PropertyValue.Group, row.path) { registry.liveDefinitions(it) }) {
                            changes += valueSet(path, value)
                        }
                    }
                }
                else -> return@launch
            }
            submit(changes)
            openPaths[row.path] = true
        }
    }

    /** Adds [text] as a new last element of the list (creating the list if it was missing); the field stays open. */
    fun addListItem(row: PropertyRow, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val elementType = (row.valueType as? ValueType.ListOf)?.element ?: ValueType.Text
        val value = when (elementType) {
            ValueType.Number -> normalizeNumber(trimmed)?.let { PropertyValue.Number(it) } ?: run {
                messageChannel.trySend(PropertiesMessage("“$trimmed” isn’t a number."))
                return
            }
            // A `[Tag]` list's element (G30): normalized like the tags line; a tag already in the list (any case) isn't added twice.
            ValueType.Tag -> {
                val tag = TagPicker.tag(trimmed) ?: run {
                    messageChannel.trySend(PropertiesMessage("“$trimmed” isn’t a tag."))
                    return
                }
                val present = (row.display as? RowDisplay.Items)?.items.orEmpty().any { it.text.equals(tag, ignoreCase = true) }
                if (present) return
                PropertyValue.Tag(tag)
            }
            else -> PropertyValue.Text(trimmed)
        }
        val changes = ArrayList<Change>()
        if (row.row == null || row.row.value != PropertyValue.ListValue) changes += planValue(row.path, PropertyValue.ListValue)
        val lastPosition = rows().filter { !it.deleted && it.path.parent == row.path && it.path.last is PathSegment.Element }
            .mapNotNull { it.position }.maxOrNull()
        val elementPath = row.path.child(PathSegment.Element(ElementId.generate()))
        changes += Change.ValueSet(pageId, elementPath, value, position = FractionalIndex.between(lastPosition, null))
        submit(changes)
    }

    fun removeListItem(item: ListItem) = submit(deleteSubtreeChanges(pageId, item.path, rows()))

    // endregion

    // region Own properties

    /**
     * "Add subproperty" on an untyped group: opens the group and the add row inside it (name and required type, as for
     * own properties; user decision).
     */
    fun addSubproperty(group: PropertyRow): Job {
        openPaths[group.path] = true
        return startAdding(parent = group.path)
    }

    /** Renames an own property (its subtree moves). A taken name is refused with a snackbar. */
    fun rename(row: PropertyRow, newName: String) {
        renamingPath = null
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || trimmed == row.name) return
        val target = row.path.parent!!.child(PathSegment.Name(trimmed))
        // At the top level `tags` is the page's tags (B4), not an own property.
        if (row.path.parent!!.isRoot && isReservedPropertyName(trimmed)) {
            messageChannel.trySend(reservedMessage(trimmed))
            return
        }
        if (rows().any { !it.deleted && it.path == target }) {
            messageChannel.trySend(PropertiesMessage("This page already has a property “$trimmed”."))
            return
        }
        submit(listOf(Change.ValueRekey(pageId, row.path, target)))
    }

    /** "Remove property" (own properties); Undo in the snackbar. */
    fun removeProperty(row: PropertyRow) {
        val deferred = submit(deleteSubtreeChanges(pageId, row.path, rows())) ?: return
        offerUndo(deferred, removedPropertyText(row))
    }

    /**
     * Opens the add row and loads the collection's usage once for its suggestions and type ranking (B5); the returned
     * job completes once the dropdown is ranked.
     */
    fun startAdding(parent: ValuePath = ValuePath.ROOT): Job {
        addDraft = AddPropertyDraft(parent)
        val loading = scope.async { source.propertyUsage() }
        usage = loading
        return scope.launch {
            val loaded = loading.await()
            typeUsage = rankTypeChoices(snapshot?.registry ?: return@launch, loaded).associate { it.choice.key to it.count }
            snapshot?.let { view = buildPropertiesView(it, typeUsage) }
        }
    }

    override fun cancelAdding() {
        addDraft = null
    }

    /**
     * Adds the draft as an own property (or a subproperty of its group) of its type and focuses its value (spec "Adding
     * a property"). The properties expand if they were collapsed (a page without properties adds from its light row).
     */
    override fun confirmAdding() {
        val draft = addDraft ?: return
        val valueType = draft.valueType ?: return
        val name = draft.name.text.toString().trim()
        if (name.isEmpty()) return
        val topLevel = draft.parent.isRoot
        // At the top level `tags` is the page's tags (B4); nested own properties may be called `tags`.
        if (topLevel && isReservedPropertyName(name)) {
            messageChannel.trySend(reservedMessage(name))
            return
        }
        val path = draft.parent.child(PathSegment.Name(name))
        if (rows().any { !it.deleted && it.path == path }) {
            val where = if (topLevel) "This page" else "“${draft.parent.lastName()}”"
            messageChannel.trySend(PropertiesMessage("$where already has a property “$name”."))
            return
        }
        addDraft = null
        if (!expanded) toggleExpanded()
        // The row and its declaration (`value.declare`): the type survives while the value is still empty.
        val changes = ArrayList<Change>()
        val planned = if (topLevel) planAddOwnProperty(pageId, name, valueType, rows()) else planAddSubproperty(path, valueType)
        for (change in planned) {
            // A new checkbox starts unchecked rather than empty (spec "Values": a checkbox is never shown empty).
            val isNewValue = change is Change.ValueSet && change.path == path
            changes += if (valueType == ValueType.Checkbox && isNewValue) (change as Change.ValueSet).copy(value = PropertyValue.Checkbox(false)) else change
        }
        if (valueType is ValueType.TypeRef || valueType == ValueType.Group) openPaths[path] = true
        pendingFocusPath = path
        val registry = snapshot?.registry
        scope.launch {
            if (valueType is ValueType.TypeRef && registry != null) {
                for ((childPath, value) in defaultRows(valueType.typeId, path, registry)) changes += valueSet(childPath, value)
            }
            submit(changes)
        }
    }

    /**
     * The changes of a new own subproperty at [path]: as [planAddOwnProperty] does at the top level, the value (an
     * empty one, or the empty list, group or instance) and its declared type.
     */
    private fun planAddSubproperty(path: ValuePath, valueType: ValueType): List<Change> {
        val initial = when (valueType) {
            is ValueType.ListOf -> PropertyValue.ListValue
            ValueType.Group -> PropertyValue.Group
            is ValueType.TypeRef -> PropertyValue.Instance(valueType.typeId)
            else -> PropertyValue.Empty
        }
        // Inside a typed group the page has no row for (virtual), its header comes first.
        return planValue(path, initial) + Change.ValueDeclare(pageId, path, valueType)
    }

    /**
     * Names used on other pages for the add row (B5): containing [query], most used first, not already beside the new
     * one (on this page, or in the draft's group).
     */
    override suspend fun nameSuggestions(query: String): List<NameSuggestion> {
        val loaded = usage?.await() ?: return emptyList()
        val parent = addDraft?.parent ?: ValuePath.ROOT
        val onThisPage = if (parent.isRoot) {
            view?.own.orEmpty().mapTo(HashSet()) { it.name }
        } else {
            rows().filter { !it.deleted && it.path.parent == parent }.mapNotNullTo(HashSet()) { (it.path.last as? PathSegment.Name)?.name }
        }
        return suggestPropertyNames(loaded, query, onThisPage, NAME_SUGGESTION_LIMIT)
            .map { NameSuggestion(it.name, it.usualValueType.choiceKey, it.usualValueType) }
    }

    private fun reservedMessage(name: String) = PropertiesMessage("“${name.trim()}” is reserved for the page’s tags.")

    // endregion

    // region Types

    /**
     * "+ Add type": the type with its defaults, placed after the page's other types. Values kept from an earlier
     * removal re-attach by themselves; the snackbar says so and offers "Keep separate".
     */
    fun addType(typeId: TypeId) {
        val current = snapshot ?: return
        scope.launch {
            val report = previewAddType(pageId, typeId, current.registry, current.memberships, current.rows)
            // With the page's memberships the new type goes after the others (otherwise it would be placed first).
            val changes = planAddType(pageId, typeId, current.registry, current.rows, memberships = current.memberships)
            val deferred = submit(changes) ?: return@launch
            if (report.reattached.isEmpty()) return@launch
            if (deferred.await() !is SubmitResult.Committed) return@launch
            val typeName = current.registry.type(typeId)?.name.orEmpty()
            val count = report.reattached.size
            messageChannel.trySend(
                PropertiesMessage(
                    "Re-attached $count value${if (count == 1) "" else "s"} from $typeName",
                    PropertiesMessageAction.KeepSeparate(typeId, report.reattached),
                ),
            )
        }
    }

    /**
     * A page created from search with chips (hiki/docs/ui-search-filters.md): appends [tags], then adds each of
     * [typeIds] with its defaults, in order, one step after the other (each planned against the page as it is then).
     */
    fun addTagsAndTypes(tags: List<String>, typeIds: List<TypeId>) {
        if (tags.isEmpty() && typeIds.isEmpty()) return
        scope.launch {
            if (tags.isNotEmpty()) {
                val loaded = source.load(pageId)
                submit(planSetTags(pageId, loaded.tags + tags, loaded.rows) { ElementId.generate() })?.await()
            }
            for (typeId in typeIds) {
                val loaded = source.load(pageId)
                if (loaded.memberships.any { it.typeId == typeId && !it.deleted }) continue
                val changes = planAddType(pageId, typeId, loaded.registry, loaded.rows, adoptOwnValues = false, memberships = loaded.memberships)
                submit(changes)?.await()
            }
        }
    }

    /** "Keep separate" in the re-attach snackbar: the values go back to own properties, the slots get the defaults. */
    fun keepSeparate(action: PropertiesMessageAction.KeepSeparate) {
        scope.launch {
            // Planned against the page as it is after the add (the snapshot may still predate it).
            val afterAdd = source.load(pageId)
            submit(planKeepSeparate(pageId, action.typeId, action.reattached, afterAdd.registry, afterAdd.rows))
        }
    }

    /** The ✕ on a type chip: removed at once without values, else the dialog decides (VISION §3). */
    fun requestRemoveType(typeId: TypeId) {
        val current = snapshot ?: return
        val currentView = view ?: return
        val values = valuesOfType(currentView, current, typeId)
        val typeName = current.registry.type(typeId)?.name.orEmpty()
        if (values.isEmpty()) {
            removeType(typeId, typeName, OrphanedValues.Delete, valueCount = 0)
        } else {
            removeTypeRequest = RemoveTypeRequest(typeId, typeName, values)
        }
    }

    fun dismissRemoveType() {
        removeTypeRequest = null
    }

    fun confirmRemoveType(orphanedValues: OrphanedValues) {
        val request = removeTypeRequest ?: return
        removeTypeRequest = null
        removeType(request.typeId, request.typeName, orphanedValues, request.values.size)
    }

    private fun removeType(typeId: TypeId, typeName: String, orphanedValues: OrphanedValues, valueCount: Int) {
        val current = snapshot ?: return
        val changes = planRemoveType(pageId, typeId, orphanedValues, current.registry, current.memberships, current.rows)
        val deferred = submit(changes) ?: return
        val message = when {
            valueCount == 0 -> "Removed $typeName."
            orphanedValues == OrphanedValues.Keep ->
                "Removed $typeName. Kept $valueCount value${if (valueCount == 1) "" else "s"} as own properties."
            else -> "Removed $typeName and its values."
        }
        offerUndo(deferred, message)
    }

    // endregion

    // region Preview and tags (B1, B2, B4)

    /** Preview ▸ All "Type" pages (B1); the page follows the type again (its override is dropped, B2). */
    fun toggleTypePreview(row: PropertyRow) {
        val definition = row.definition ?: return
        val overrides = snapshot?.pageOverrides ?: return
        val changes = ArrayList<Change>()
        changes += Change.PropertySetPreview(definition.id, !definition.preview)
        if (row.path in overrides) changes += Change.PageSetPreview(pageId, row.path, null)
        submit(changes)
    }

    /** Preview ▸ Only this page (B2): an override, or none when the result equals the type's choice. */
    fun togglePagePreview(row: PropertyRow) {
        val show = !row.isPreview
        val typeChoice = row.definition?.preview ?: false
        submit(listOf(Change.PageSetPreview(pageId, row.path, if (show == typeChoice) null else show)))
    }

    /** Commits the tags field: spaces, commas and a leading `#` separate; deduplicated, order kept (B4). */
    fun commitTags(text: String) {
        editingTags = false
        val tags = parseTags(text)
        if (tags == snapshot?.tags) return
        submit(planSetTags(pageId, tags, rows()) { ElementId.generate() })
    }

    /**
     * The changes that append [tag] to the page's tags (the editor's `#tag`, docs/editor.md §12), with the tags line's
     * rules (planSetTags: normalized, deduplicated case-insensitively, order kept); empty if the page has it already.
     * Null while the properties have not loaded (the tag cannot be planned against the page's rows yet).
     */
    fun planAddTag(tag: String): List<Change>? {
        val current = snapshot ?: return null
        return planSetTags(pageId, current.tags + tag, current.rows) { ElementId.generate() }
    }

    /** The workspace's tags for the `#tag` menu. */
    suspend fun workspaceTags(): List<WorkspaceTag> = source.workspaceTags()

    // endregion

    private fun rows() = snapshot?.rows.orEmpty()

    private fun valueSet(path: ValuePath, value: PropertyValue): Change.ValueSet =
        Change.ValueSet(pageId, path, value, baseVersion = rows().firstOrNull { it.path == path }?.version ?: 0)

    private fun setValue(path: ValuePath, value: PropertyValue) {
        submit(planValue(path, value))
    }

    /**
     * Writes [value] at [path] (`planSetValue`): a field of a typed group the page has no row for yet (a virtual group,
     * shown anyway; VISION §3) gets the group headers above it first, so the value lands inside them.
     */
    private fun planValue(path: ValuePath, value: PropertyValue, position: FractionalIndex? = null): List<Change> =
        planSetValue(pageId, path, value, rows(), position)

    private fun submit(changes: List<Change>): Deferred<SubmitResult>? {
        if (changes.isEmpty()) return null
        return host.submit(changes)
    }

    private fun offerUndo(deferred: Deferred<SubmitResult>, text: String) {
        scope.launch {
            val result = deferred.await() as? SubmitResult.Committed ?: return@launch
            messageChannel.trySend(PropertiesMessage(text, PropertiesMessageAction.Undo(result.operation.operationId)))
        }
    }

    /** The snackbar's Undo: only if that change is still the page's newest undo step. */
    suspend fun undo(action: PropertiesMessageAction.Undo): HistoryOutcome = host.undoIfNewest(action.operationId)

    companion object {
        /** "+ Add property" suggests up to five names used on other pages (spec). */
        const val NAME_SUGGESTION_LIMIT = 5
    }
}

/** `#a #b, c` → [a, b, c]: spaces, commas and leading `#` separate; deduplicated, order kept. */
fun parseTags(text: String): List<String> =
    text.split(' ', ',', '\n', '\t').map { it.trim().trimStart('#') }.filter { it.isNotEmpty() }.distinct()

/** A number as stored (docs/properties.md §1.3), or null: `,` as decimal separator and a leading `+` are accepted. */
fun normalizeNumber(text: String): String? {
    val candidate = text.trim().removePrefix("+").replace(',', '.')
    return candidate.takeIf { NumberSyntax.matches(it) }
}

private val NumberSyntax = Regex("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?")

private fun ValuePath.lastName(): String = (last as? PathSegment.Name)?.name.orEmpty()

/** The snackbar after "Remove property": an own group goes with its fields, and says so (VISION §3, proposed wording). */
internal fun removedPropertyText(row: PropertyRow): String {
    val fields = row.children.size
    return when {
        !row.isGroup || fields == 0 -> "Removed “${row.name}”"
        fields == 1 -> "Removed “${row.name}” and its field"
        else -> "Removed “${row.name}” and its $fields fields"
    }
}
