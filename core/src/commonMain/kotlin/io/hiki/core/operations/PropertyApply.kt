package io.hiki.core.operations

import io.hiki.core.databases.validateCode
import io.hiki.core.model.BulkPrevious
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.SelectChoice
import io.hiki.core.properties.ChoiceColors
import io.hiki.core.properties.declaredSelect
import io.hiki.core.properties.isValidChoiceIcon
import io.hiki.core.properties.keepChoiceStyles
import io.hiki.core.properties.mapDeclaredSelect
import io.hiki.core.properties.movedChoices
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.embeddedTypeIds
import io.hiki.core.model.shareKey
import io.hiki.core.model.isValidUuid
import io.hiki.core.properties.Container
import io.hiki.core.properties.PropertyLimits
import io.hiki.core.properties.propertyOrder
import io.hiki.core.properties.uniqueOwnName
import io.hiki.core.properties.ReservedProperties
import io.hiki.core.properties.isReservedPropertyName
import io.hiki.core.properties.isValidTypeIcon
import io.hiki.core.properties.ownValueFits
import io.hiki.core.properties.isTagsPath
import io.hiki.core.properties.tagsProblem
import io.hiki.core.properties.claimedContainers
import io.hiki.core.properties.propertyContainers
import io.hiki.core.properties.nestedDefaultRows
import io.hiki.core.properties.deletableValueRoots
import io.hiki.core.properties.closesEmbeddingCycle
import io.hiki.core.properties.defaultRows
import io.hiki.core.properties.nameProblem
import io.hiki.core.properties.pathProblem
import io.hiki.core.properties.kindMatches
import io.hiki.core.properties.planConversion
import io.hiki.core.properties.planNesting
import io.hiki.core.properties.PARENT_NOT_GROUP_DETAIL
import io.hiki.core.properties.PlannedValueWrite
import io.hiki.core.properties.isAbsentGroupHeader
import io.hiki.core.properties.slotReaders
import io.hiki.core.properties.valueProblem
import io.hiki.core.properties.valueTypeProblem

/** The bulk mark of change [changeIndex] of [operationId] (docs/properties.md §2.3). */
fun bulkMarkOf(operationId: OperationId, changeIndex: Int): String = "${operationId.value}#$changeIndex"

/** True if [mark] was set by a bulk change of [operation] itself. */
internal fun isSameOperationMark(mark: String?, operation: Operation): Boolean =
    mark != null && mark.startsWith(operation.operationId.value + "#")

/**
 * True if [change] writes a value row that a bulk change earlier in the same operation marked. Its inverse is left out:
 * reverting that bulk change restores the row to its state before the whole operation (docs/properties.md §2.3).
 */
internal suspend fun writesRowMarkedBySameOperation(change: Change, operation: Operation, view: RowReader): Boolean {
    val (pageId, path) = when (change) {
        is Change.ValueSet -> change.pageId to resolveValueSet(view, change).path
        is Change.ValueDelete -> change.pageId to change.path
        is Change.ValueRestore -> change.pageId to change.path
        else -> return false
    }
    return isSameOperationMark(view.value(pageId, path)?.bulkMark, operation)
}

/** True for the set-based changes whose undo goes through bulk marks (docs/properties.md §2.3). */
val Change.isBulk: Boolean
    get() = this is Change.PropertyFillMissing || this is Change.PropertyDeleteValues ||
        this is Change.PropertyConvertValues || this is Change.PropertyRelocateValues || this is Change.ValueRevertBulk ||
        this is Change.PropertyAdoptValues || this is Change.TypeReleaseValues || this is Change.PropertyRenameWithValues ||
        this is Change.PropertyNestValues || this is Change.PropertyReleaseValues

/**
 * What a bulk change's inverse needs from the state just before it, beyond its marks: for `property.renameWithValues`
 * the undo of the rename itself and the preview overrides it may move (overrides carry no bulk mark).
 */
internal class BulkBefore private constructor(
    val schemaInverse: List<UndoChange>,
    /** Each preview override the change may write, with its `show` before the change (null: none). */
    val overrides: List<Triple<PageId, ValuePath, Boolean?>>,
) {
    companion object {
        private val None = BulkBefore(emptyList(), emptyList())

        suspend fun of(change: Change, before: TreeReader): BulkBefore {
            if (change !is Change.PropertyRenameWithValues) return None
            val schemaInverse = invert(Change.PropertyRename(change.propertyId, change.name), before)
            val property = before.property(change.propertyId) ?: return BulkBefore(schemaInverse, emptyList())
            val (oldSegment, newSegment) = renamedSlots(property, change.name) ?: return BulkBefore(schemaInverse, emptyList())
            // The overrides on the old and new paths and below them (a group's subproperties, §1.8), and the paths the
            // old ones would move to.
            val overrides = propertyContainers(before, property).filter { it.pageLevel }.flatMap { container ->
                val oldPath = container.path.child(oldSegment)
                val newPath = container.path.child(newSegment)
                val existing = before.previewOverridesOfPage(container.pageId)
                    .filter { oldPath.isPrefixOf(it.path) || newPath.isPrefixOf(it.path) }.map { it.path }
                val moved = existing.filter { oldPath.isPrefixOf(it) }.map { oldPath.replacePrefixOf(it, newPath) }
                (listOf(oldPath, newPath) + existing + moved).distinct().map { path ->
                    Triple(container.pageId, path, before.previewOverride(container.pageId, path)?.show)
                }
            }
            return BulkBefore(schemaInverse, overrides)
        }
    }
}

/** The slot a shareable [property] reads and the one it reads once named [newName]; null if they are the same. */
private fun renamedSlots(property: PropertyDefinition, newName: String): Pair<PathSegment, PathSegment>? {
    if (!property.shareable) return null
    val oldSegment = property.slotSegment
    val newSegment = property.copy(name = newName).slotSegment
    return if (oldSegment == newSegment) null else oldSegment to newSegment
}

/**
 * The inverse of a bulk change, computed after applying it: swap back every row it marked. Its precondition is that
 * exactly that many rows still carry the mark (none was edited since). Empty if the change marked nothing. A rename
 * with values also sets the name back and every preview override it wrote ([BulkBefore]).
 */
internal suspend fun bulkInverse(change: Change, ownMark: String, after: RowReader, before: BulkBefore): List<UndoChange> {
    val mark = (change as? Change.ValueRevertBulk)?.mark ?: ownMark
    val count = after.valuesMarked(mark).size
    val revert = if (count == 0) emptyList() else listOf(UndoChange(Change.ValueRevertBulk(mark), UndoPrecondition.BulkIntact(mark, count)))
    val overrides = before.overrides.mapNotNull { (pageId, path, show) ->
        val now = after.previewOverride(pageId, path)?.show
        if (now == show) null else UndoChange(Change.PageSetPreview(pageId, path, show), UndoPrecondition.PreviewIs(pageId, path, now))
    }
    return before.schemaInverse + revert + overrides
}

/** Validates and applies one property change (docs/properties.md §2, §3); throws [ChangeRejection] if invalid. */
internal class PropertyChangeApplier(
    private val overlay: OverlayView,
    private val operation: Operation,
    private val context: ApplyContext,
    private val bulkMark: String,
) {
    suspend fun apply(change: Change) {
        when (change) {
            is Change.TypeCreate -> typeCreate(change)
            is Change.TypeRename -> {
                requireName(change.name, "name")
                val type = existingType(change.typeId)
                overlay.write(type, type.copy(name = change.name))
            }
            is Change.TypeDelete -> {
                val type = existingType(change.typeId)
                overlay.write(type, type.copy(deleted = true))
            }
            is Change.TypeReleaseValues -> releaseValues(change)
            is Change.TypeSetIcon -> {
                change.icon?.let { if (!isValidTypeIcon(it)) reject(RejectionReason.Malformed, "icon is not a symbol name") }
                val type = existingType(change.typeId)
                overlay.write(type, type.copy(icon = change.icon))
            }
            is Change.PageMoveType -> {
                change.position?.let(::requirePosition)
                existingPage(change.pageId)
                requireTypeId(change.typeId, "typeId")
                val membership = overlay.membership(change.pageId, change.typeId)
                    ?: reject(RejectionReason.NotFound, "membership ${change.pageId} ${change.typeId}")
                overlay.write(membership, membership.copy(position = change.position))
            }
            is Change.ValueDeclare -> {
                requirePath(change.path)
                change.valueType?.let(::requireValueType)
                if (change.valueType == ValueType.Computed) reject(RejectionReason.Malformed, "an own property is never computed")
                if (change.path.last !is PathSegment.Name || isTagsPath(change.path)) {
                    reject(RejectionReason.Malformed, "only own properties are declared")
                }
                val row = existingValue(change.pageId, change.path)
                overlay.write(row, row.copy(declaredType = change.valueType))
            }
            is Change.TypeRestore -> {
                val type = existingType(change.typeId)
                overlay.write(type, type.copy(deleted = false))
            }
            is Change.PropertyCreate -> propertyCreate(change)
            is Change.PropertyCreateChild -> propertyCreateChild(change)
            is Change.PropertySetPreviewName -> {
                change.previewName?.let { requireName(it, "previewName") }
                updateProperty(change.propertyId) { it.copy(previewName = change.previewName) }
            }
            is Change.PropertyRename -> {
                requirePropertyName(change.name)
                updateProperty(change.propertyId) { it.copy(name = change.name) }
            }
            is Change.PropertyRenameWithValues -> renameWithValues(change)
            is Change.PropertySetValueType -> propertySetValueType(change)
            is Change.PropertySetMayBeEmpty -> updateProperty(change.propertyId) { it.copy(mayBeEmpty = change.mayBeEmpty) }
            is Change.PropertyMoveChoice -> updateChoices(change.propertyId) { choices -> movedChoices(choices, change.choiceId, change.afterChoiceId) }
            is Change.PropertySetChoiceColor -> {
                change.color?.let { if (!ChoiceColors.isValid(it)) reject(RejectionReason.Malformed, "color is not a preset or #rrggbb") }
                updateChoice(change.propertyId, change.choiceId) { it.copy(color = change.color) }
            }
            is Change.PropertyRenameChoice -> {
                requireName(change.label, "label")
                updateChoice(change.propertyId, change.choiceId) { it.copy(label = change.label) }
            }
            is Change.PropertySetChoiceIcon -> {
                change.icon?.let { if (!isValidChoiceIcon(it)) reject(RejectionReason.Malformed, "icon is not an emoji or a symbol name") }
                updateChoice(change.propertyId, change.choiceId) { it.copy(icon = change.icon) }
            }
            is Change.PropertySetShareable -> updateProperty(change.propertyId) { it.copy(shareable = change.shareable) }
            is Change.PropertySetPreview -> updateProperty(change.propertyId) { it.copy(preview = change.preview) }
            is Change.PageSetPreview -> pageSetPreview(change)
            is Change.PropertySetDefault -> {
                change.defaultValue?.let { requireValue(it) }
                updateProperty(change.propertyId) { it.copy(defaultValue = change.defaultValue) }
            }
            is Change.PropertyMove -> {
                requirePosition(change.position)
                updateProperty(change.propertyId) { it.copy(position = change.position) }
            }
            is Change.PropertyDelete -> updateProperty(change.propertyId) { it.copy(deleted = true) }
            is Change.PropertyRestore -> propertyRestore(change)
            is Change.PropertyFillMissing -> fillMissing(change)
            is Change.PropertyDeleteValues -> deleteValues(change)
            is Change.PropertyConvertValues -> convertValues(change)
            is Change.PropertyNestValues -> nestValues(change)
            is Change.PropertySetNestedInto -> {
                val property = existingProperty(change.propertyId)
                change.childId?.let { childId ->
                    if (existingProperty(childId).parentId != property.id) reject(RejectionReason.Malformed, "the subproperty is not one of the property's")
                }
                overlay.write(property, property.copy(nestedInto = change.childId))
            }
            is Change.PropertySetFormula -> {
                change.formula?.let { formula -> validateCode(formula)?.let { reject(RejectionReason.Malformed, "formula: $it") } }
                updateProperty(change.propertyId) { it.copy(formula = change.formula) }
            }
            is Change.PropertyReleaseValues -> releasePropertyValues(change)
            is Change.PropertyRelocateValues -> relocateValues(change)
            is Change.PropertyAdoptValues -> adoptValues(change)
            is Change.ValueRevertBulk -> revertBulk(change)
            is Change.PageAddType -> pageAddType(change)
            is Change.PageRemoveType -> pageRemoveType(change)
            is Change.ValueSet -> valueSet(change)
            is Change.ValueMove -> valueMove(change)
            is Change.ValueDelete -> {
                val row = existingValue(change.pageId, change.path)
                if (!row.deleted) overlay.write(row, withoutForeignMark(row.copy(deleted = true)))
            }
            is Change.ValueRestore -> {
                val row = existingValue(change.pageId, change.path)
                if (row.deleted) overlay.write(row, withoutForeignMark(row.copy(deleted = false)))
            }
            is Change.ValueRekey -> valueRekey(change)
            else -> throw IllegalArgumentException("not a property change: ${change.kind}")
        }
    }

    // ---- Schema ----

    private suspend fun typeCreate(change: Change.TypeCreate) {
        requireTypeId(change.typeId, "typeId")
        requireName(change.name, "name")
        if (overlay.type(change.typeId) != null) reject(RejectionReason.AlreadyExists, "type ${change.typeId}")
        overlay.write(null, TypeDefinition(change.typeId, change.name))
    }

    private suspend fun propertyCreate(change: Change.PropertyCreate) {
        requirePropertyId(change.propertyId)
        requirePropertyName(change.name)
        requirePosition(change.position)
        requireValueType(change.valueType)
        change.defaultValue?.let { requireValue(it) }
        requireContainerSettings(change.valueType, change.mayBeEmpty, change.defaultValue, change.shareable)
        if (overlay.property(change.propertyId) != null) reject(RejectionReason.AlreadyExists, "property ${change.propertyId}")
        existingType(change.typeId)
        requireNoEmbeddingCycle(change.typeId, change.valueType)
        overlay.write(
            null,
            PropertyDefinition(
                id = change.propertyId,
                typeId = change.typeId,
                name = change.name,
                valueType = change.valueType,
                mayBeEmpty = change.mayBeEmpty,
                shareable = change.shareable,
                defaultValue = change.defaultValue,
                position = change.position,
            ),
        )
    }

    /**
     * A subproperty of a Group property (docs/properties.md §1.8). The parent must exist (a deleted one is fine: the
     * trash never rejects, the child is dormant until it comes back) and declare `group`; the type is the parent's.
     * Nesting is bounded by [PropertyLimits.MAX_PROPERTY_NESTING]; parents are fixed at creation, so no cycle can form.
     */
    private suspend fun propertyCreateChild(change: Change.PropertyCreateChild) {
        requirePropertyId(change.propertyId)
        requirePropertyName(change.name)
        requirePosition(change.position)
        requireValueType(change.valueType)
        change.defaultValue?.let { requireValue(it) }
        requireContainerSettings(change.valueType, change.mayBeEmpty, change.defaultValue, change.shareable)
        if (overlay.property(change.propertyId) != null) reject(RejectionReason.AlreadyExists, "property ${change.propertyId}")
        val parent = existingProperty(change.parentId)
        // The wording is part of the contract: classifyRejection recognizes the sync conflict by it (§4.3).
        if (parent.valueType != ValueType.Group) reject(RejectionReason.Malformed, PARENT_NOT_GROUP_DETAIL)
        var level = 2
        var ancestor: PropertyDefinition = parent
        while (true) {
            if (level > PropertyLimits.MAX_PROPERTY_NESTING) {
                reject(RejectionReason.Malformed, "subproperties nest deeper than ${PropertyLimits.MAX_PROPERTY_NESTING}")
            }
            val next = ancestor.parentId ?: break
            ancestor = overlay.property(next) ?: break
            level++
        }
        requireNoEmbeddingCycle(parent.typeId, change.valueType)
        overlay.write(
            null,
            PropertyDefinition(
                id = change.propertyId,
                typeId = parent.typeId,
                name = change.name,
                valueType = change.valueType,
                mayBeEmpty = change.mayBeEmpty,
                shareable = change.shareable,
                defaultValue = change.defaultValue,
                position = change.position,
                parentId = parent.id,
            ),
        )
    }

    private suspend fun propertySetValueType(change: Change.PropertySetValueType) {
        requireValueType(change.valueType)
        val property = existingProperty(change.propertyId)
        if (!property.deleted) requireNoEmbeddingCycle(property.typeId, change.valueType)
        // Choices that stay keep their colour and icon (§1.11): a list planned from a stale state never wipes them.
        overlay.write(property, property.copy(valueType = keepChoiceStyles(property.valueType, change.valueType)))
    }

    /**
     * Replaces the choices of the property's select with [update]'s result; no effect when the property no longer
     * declares a select or [update] gives null (nothing to do: the choice is gone). The property must exist.
     */
    private suspend fun updateChoices(propertyId: PropertyId, update: (List<SelectChoice>) -> List<SelectChoice>?) {
        val property = existingProperty(propertyId)
        val select = property.valueType.declaredSelect ?: return
        val choices = update(select.choices) ?: return
        if (choices == select.choices) return
        overlay.write(property, property.copy(valueType = property.valueType.mapDeclaredSelect { it.copy(choices = choices) }))
    }

    /** [updateChoices] for the one choice [choiceId]; no effect if it is gone. */
    private suspend fun updateChoice(propertyId: PropertyId, choiceId: ChoiceId, update: (SelectChoice) -> SelectChoice) {
        updateChoices(propertyId) { choices ->
            if (choices.none { it.id == choiceId }) null else choices.map { if (it.id == choiceId) update(it) else it }
        }
    }

    private suspend fun propertyRestore(change: Change.PropertyRestore) {
        val property = existingProperty(change.propertyId)
        if (!property.deleted) return
        requireNoEmbeddingCycle(property.typeId, property.valueType)
        overlay.write(property, property.copy(deleted = false))
    }

    private suspend fun updateProperty(propertyId: PropertyId, update: (PropertyDefinition) -> PropertyDefinition) {
        val property = existingProperty(propertyId)
        overlay.write(property, update(property))
    }

    /** Every type the value type embeds must exist, and none may lead back to [ownerTypeId]. */
    private suspend fun requireNoEmbeddingCycle(ownerTypeId: TypeId, valueType: ValueType) {
        for (embedded in valueType.embeddedTypeIds()) existingType(embedded)
        if (closesEmbeddingCycle(overlay, ownerTypeId, valueType)) {
            reject(RejectionReason.Cycle, "type $ownerTypeId would embed itself")
        }
    }

    // ---- Memberships ----

    private suspend fun pageAddType(change: Change.PageAddType) {
        existingPage(change.pageId)
        existingType(change.typeId)
        val membership = overlay.membership(change.pageId, change.typeId)
        when {
            membership == null -> overlay.write(null, TypeMembership(change.pageId, change.typeId))
            membership.deleted -> overlay.write(membership, membership.copy(deleted = false))
        }
    }

    private suspend fun pageRemoveType(change: Change.PageRemoveType) {
        existingPage(change.pageId)
        requireTypeId(change.typeId, "typeId")
        val membership = overlay.membership(change.pageId, change.typeId)
            ?: reject(RejectionReason.NotFound, "membership ${change.pageId} ${change.typeId}")
        if (!membership.deleted) overlay.write(membership, membership.copy(deleted = true))
    }

    // ---- Preview overrides (ui-properties.md B2) ----

    private suspend fun pageSetPreview(change: Change.PageSetPreview) {
        requirePath(change.path)
        // A top-level property or a subproperty inside groups (docs/properties.md §1.8), never a list element.
        if (change.path.segments.any { it is PathSegment.Element }) {
            reject(RejectionReason.Malformed, "a preview override names a property, not a list element")
        }
        existingPage(change.pageId)
        writePreviewOverride(change.pageId, change.path, change.show)
    }

    /** Sets [pageId]'s override at [path] to [show] (null removes it); writes nothing if it already is. */
    private suspend fun writePreviewOverride(pageId: PageId, path: ValuePath, show: Boolean?) {
        val existing = overlay.previewOverride(pageId, path)
        if ((existing?.show) == show) return
        overlay.write(existing, PagePreviewOverride(pageId, path, show))
    }

    // ---- Values of one page ----

    private suspend fun valueSet(change: Change.ValueSet) {
        requirePath(change.path)
        requireValue(change.value)
        change.position?.let(::requirePosition)
        if (change.baseVersion < 0) reject(RejectionReason.Malformed, "baseVersion is negative")
        existingPage(change.pageId)
        tagsProblem(change.path, change.value)?.let { reject(RejectionReason.Malformed, it) }
        (change.value as? PropertyValue.Instance)?.let { existingType(it.typeId) }
        val isElement = change.path.last is PathSegment.Element
        if (!isElement && change.position != null) reject(RejectionReason.Malformed, "position on a path that is not a list element")
        // A late write of a converted property's old kind goes into the subproperty that received its values, and an
        // explicit empty written to a group is stored as the group (§1.9).
        val target = resolveValueSet(overlay, change)
        target.header?.let { header ->
            val headerRow = overlay.value(change.pageId, header)
            val headerBase = headerRow ?: PropertyValueRow(change.pageId, header, PropertyValue.Group)
            overlay.write(headerRow, withVersion(headerRow, withoutForeignMark(headerBase.copy(value = PropertyValue.Group, position = null, deleted = false))))
        }
        requireSlotTargets(change.pageId, target.path)
        val existing = overlay.value(change.pageId, target.path)
        if (existing == null && isElement && change.position == null) {
            reject(RejectionReason.Malformed, "a new list element needs a position")
        }
        val base = existing ?: PropertyValueRow(change.pageId, target.path, target.value)
        val updated = withoutForeignMark(
            base.copy(value = target.value, position = if (isElement) change.position ?: existing?.position else null, deleted = false),
        )
        overlay.write(existing, withVersion(existing, updated))
    }

    /**
     * A non-bulk write clears a row's bulk mark (the row was edited since the bulk change), unless the mark is this
     * operation's own: then the bulk change's revert still restores the row to its state before the operation, and
     * the write's own inverse is left out ([writesRowMarkedBySameOperation]).
     */
    private fun withoutForeignMark(row: PropertyValueRow): PropertyValueRow =
        if (isSameOperationMark(row.bulkMark, operation)) row else row.copy(bulkMark = null, bulkPrevious = null)

    private suspend fun valueMove(change: Change.ValueMove) {
        requirePath(change.path)
        requirePosition(change.position)
        if (change.path.last !is PathSegment.Element) reject(RejectionReason.Malformed, "only list elements move")
        val row = existingValue(change.pageId, change.path)
        overlay.write(row, row.copy(position = change.position))
    }

    private suspend fun valueRekey(change: Change.ValueRekey) {
        requirePath(change.fromPath)
        requirePath(change.toPath)
        if (change.fromPath.last is PathSegment.Element || change.toPath.last is PathSegment.Element) {
            reject(RejectionReason.Malformed, "list elements are not rekeyed")
        }
        if (change.fromPath.isPrefixOf(change.toPath) || change.toPath.isPrefixOf(change.fromPath)) {
            reject(RejectionReason.Malformed, "fromPath and toPath overlap")
        }
        if (isTagsPath(change.fromPath) || isTagsPath(change.toPath)) reject(RejectionReason.Malformed, "the tags are not renamed")
        existingPage(change.pageId)
        requireSlotTargets(change.pageId, change.toPath)
        val root = overlay.value(change.pageId, change.fromPath)
        if (root == null || root.deleted) reject(RejectionReason.NotFound, "no live value at ${change.fromPath}")
        val moving = liveSubtree(change.pageId, change.fromPath)
        val targets = moving.map { row ->
            val targetPath = change.fromPath.replacePrefixOf(row.path, change.toPath)
            val target = overlay.value(change.pageId, targetPath)
            if (target != null && !target.deleted) reject(RejectionReason.AlreadyExists, "a value exists at $targetPath")
            if (isSameOperationMark(row.bulkMark, operation) || isSameOperationMark(target?.bulkMark, operation)) {
                reject(RejectionReason.Malformed, "values written by a bulk change are rekeyed in the same operation")
            }
            Triple(row, targetPath, target)
        }
        for ((row, targetPath, target) in targets) {
            overlay.write(target, withVersion(target, row.copy(path = targetPath, bulkMark = null, bulkPrevious = null)))
            overlay.write(row, row.copy(deleted = true, bulkMark = null, bulkPrevious = null))
        }
        // A renamed own property keeps its page's preview choice (ui-properties.md B2).
        if (change.fromPath.depth == 1 && change.toPath.depth == 1) {
            val override = overlay.previewOverride(change.pageId, change.fromPath)?.show
            if (override != null) {
                writePreviewOverride(change.pageId, change.toPath, override)
                writePreviewOverride(change.pageId, change.fromPath, null)
            }
        }
    }

    /** The parent of [path] must exist (any state) and a `p:` last segment must name an existing property. */
    private suspend fun requireSlotTargets(pageId: PageId, path: ValuePath) {
        val parent = path.parent!!
        if (!parent.isRoot && overlay.value(pageId, parent) == null) reject(RejectionReason.NotFound, "no value at $parent")
        (path.last as? PathSegment.Property)?.let { existingProperty(it.propertyId) }
    }

    // ---- Bulk changes (docs/properties.md §2.3) ----

    private suspend fun fillMissing(change: Change.PropertyFillMissing) {
        requireValue(change.value)
        val property = existingProperty(change.propertyId)
        (change.value as? PropertyValue.Instance)?.let { existingType(it.typeId) }
        // A computed property stores nothing (D5.1): a fill reaching one by a race writes nothing.
        if (property.deleted || property.isComputed) return
        // A group is never empty itself (§1.9): an old client's "leave unset" of a Group property writes the groups.
        val value = if (change.value == PropertyValue.Empty && property.isGroup) PropertyValue.Group else change.value
        for (container in propertyContainers(overlay, property)) {
            val slot = container.path.child(property.slotSegment)
            if (slot.depth > PropertyLimits.MAX_PATH_DEPTH) continue
            val existing = overlay.value(container.pageId, slot)
            if (existing != null && !existing.deleted) continue
            // The parent groups whose header is not stored get one first, so the value has a parent row.
            for (header in container.missingHeaders) {
                val headerRow = overlay.value(container.pageId, header)
                if (isAbsentGroupHeader(headerRow)) bulkWrite(headerRow, container.pageId, header, PropertyValue.Group, deleted = false)
            }
            bulkWrite(existing, container.pageId, slot, value, deleted = false)
            // An instance gets its type's defaults, a group its subproperties' defaults.
            val defaults = nestedDefaultRows(property, value, slot) { typeId -> overlay.propertiesOfType(typeId).filter { !it.deleted } }
            for ((path, value) in defaults) {
                val current = overlay.value(container.pageId, path)
                if (current == null || current.deleted) bulkWrite(current, container.pageId, path, value, deleted = false)
            }
        }
    }

    private suspend fun deleteValues(change: Change.PropertyDeleteValues) {
        val property = existingProperty(change.propertyId)
        // The same function as the remove dialog's dry run (previewRemoveProperty), so the count cannot diverge.
        for (root in deletableValueRoots(overlay, property)) {
            for (row in liveSubtree(root.pageId, root.path)) bulkWrite(row, row.pageId, row.path, row.value, deleted = true)
        }
    }

    private suspend fun convertValues(change: Change.PropertyConvertValues) {
        requireValueType(change.fromType)
        requireValueType(change.toType)
        existingProperty(change.propertyId)
        // The same function as the retype preview, so preview and result cannot diverge.
        writePlanned(planConversion(overlay, change.propertyId, change.fromType, change.toType).writes)
    }

    /**
     * Converting a property to Group (§1.9): its old values move into the subproperty [Change.PropertyNestValues.childId]
     * (or are deleted without one), computed by the same function as the retype dialog's dry run ([planNesting]).
     * A no-op unless the property declares `group` now (a concurrent retype away from Group wins, nothing moves).
     */
    private suspend fun nestValues(change: Change.PropertyNestValues) {
        requireValueType(change.fromType)
        val property = existingProperty(change.propertyId)
        val child = change.childId?.let { existingProperty(it) }
        if (child != null && child.parentId != property.id) reject(RejectionReason.Malformed, "the subproperty is not one of the property's")
        if (property.valueType != ValueType.Group || change.fromType == ValueType.Group) return
        writePlanned(planNesting(overlay, property, change.fromType, child?.slotSegment).writes)
    }

    /** Writes a conversion's planned rows on behalf of the current bulk change, in order. */
    private suspend fun writePlanned(writes: List<PlannedValueWrite>) {
        for (write in writes) {
            val existing = overlay.value(write.pageId, write.path)
            val template = (existing ?: PropertyValueRow(write.pageId, write.path, write.value)).copy(position = write.position)
            bulkWrite(existing, write.pageId, write.path, write.value, write.deleted, template)
        }
    }

    /**
     * Moves values between the property's id slot and its shared slot after a shareable flip (docs/properties.md
     * §2.3). To shareable: move, unless the shared slot is taken (then the value stays, detached). To not shareable:
     * move, but copy where another property still reads the shared value.
     */
    private suspend fun relocateValues(change: Change.PropertyRelocateValues) {
        val property = existingProperty(change.propertyId)
        val byId = PathSegment.Property(property.id)
        val shared = PathSegment.Shared(property.name, property.valueType.shareKey)
        for (container in propertyContainers(overlay, property)) {
            val sourceSegment = if (change.toShareable) byId else shared
            val source = container.path.child(sourceSegment)
            val target = container.path.child(if (change.toShareable) shared else byId)
            val sourceRoot = overlay.value(container.pageId, source)
            val targetRoot = overlay.value(container.pageId, target)
            if (sourceRoot == null || sourceRoot.deleted || (targetRoot != null && !targetRoot.deleted)) continue
            val copy = !change.toShareable && slotReaders(overlay, container, shared).any { it.id != property.id }
            moveSubtree(container.pageId, source, target, copy)
        }
    }

    /**
     * Renames a property and moves its shared values to the new key (docs/properties.md §2.3, proposal 30). Per
     * container of its type: where the new key already holds a live value (another property's, or this one's own
     * value written there), nothing moves and the old value stays where it was, as a retype does; otherwise the subtree
     * at the old key is copied where another property still reads it and moved where nothing else does. A page's
     * preview override on the old top-level path follows the same way (unless the new path has one).
     */
    private suspend fun renameWithValues(change: Change.PropertyRenameWithValues) {
        requirePropertyName(change.name)
        val property = existingProperty(change.propertyId)
        overlay.write(property, property.copy(name = change.name))
        val (oldSegment, newSegment) = renamedSlots(property, change.name) ?: return
        for (container in propertyContainers(overlay, property)) {
            val source = container.path.child(oldSegment)
            val target = container.path.child(newSegment)
            if (overlay.value(container.pageId, target)?.deleted == false) continue
            val copy = slotReaders(overlay, container, oldSegment).any { it.id != property.id }
            if (overlay.value(container.pageId, source)?.deleted == false) moveSubtree(container.pageId, source, target, copy)
            if (container.pageLevel) movePreviewOverride(container.pageId, source, target, copy)
        }
    }

    /**
     * Moves (or copies) [pageId]'s preview overrides at [from] and below it (a group's subproperties) to the same paths
     * under [to], each unless its target has one of its own.
     */
    private suspend fun movePreviewOverride(pageId: PageId, from: ValuePath, to: ValuePath, copy: Boolean) {
        val moving = overlay.previewOverridesOfPage(pageId).filter { it.show != null && from.isPrefixOf(it.path) }.sortedBy { it.path.storageKey }
        for (override in moving) {
            val target = from.replacePrefixOf(override.path, to)
            if (overlay.previewOverride(pageId, target)?.show != null) continue
            writePreviewOverride(pageId, target, override.show)
            if (!copy) writePreviewOverride(pageId, override.path, null)
        }
    }

    /**
     * Sharing with the page's own properties (docs/properties.md §1.4, user decision 2026-11-14): where a shareable
     * property's slot is empty and the container has an own (ad-hoc) property of the same name whose value has the
     * declared kind, that value becomes the property's value. Values of another kind stay the page's own.
     */
    private suspend fun adoptValues(change: Change.PropertyAdoptValues) {
        val property = existingProperty(change.propertyId)
        change.pageId?.let { existingPage(it) }
        if (property.deleted || !property.isShareable) return
        for (container in propertyContainers(overlay, property)) {
            if (change.pageId != null && container.pageId != change.pageId) continue
            val slot = container.path.child(property.slotSegment)
            if (overlay.value(container.pageId, slot)?.deleted == false) continue
            val own = container.path.child(PathSegment.Name(property.name))
            val ownRow = overlay.value(container.pageId, own) ?: continue
            if (ownRow.deleted || !isAdoptable(ownRow, property.valueType)) continue
            moveSubtree(container.pageId, own, slot, copy = false)
        }
    }

    /** An own value is adopted only with the declared kind; an explicit empty carries no kind and stays. */
    private suspend fun isAdoptable(row: PropertyValueRow, valueType: ValueType): Boolean {
        if (!ownValueFits(row, valueType)) return false
        if (valueType !is ValueType.ListOf) return true
        return liveSubtree(row.pageId, row.path).filter { it.path.parent == row.path }
            .all { it.path.last is PathSegment.Element && kindMatches(it.value, valueType.element) }
    }

    /**
     * Before a type is deleted (docs/properties.md §2.5): instances first (deepest first, so a page-level move later
     * carries already converted instances along), then the pages implementing it.
     */
    private suspend fun releaseValues(change: Change.TypeReleaseValues) {
        val type = existingType(change.typeId)
        if (type.deleted) return
        val allProperties = overlay.propertiesOfType(type.id).filter { !it.deleted }.sortedWith(propertyOrder)
        val properties = allProperties.filter { it.parentId == null }
        val containers = claimedContainers(overlay, type.id)
            .sortedWith(compareByDescending<Container> { it.path.depth }.thenBy { it.pageId.value }.thenBy { it.path.storageKey })
        for (container in containers) {
            if (!container.path.isRoot) {
                val header = overlay.value(container.pageId, container.path) ?: continue
                if (header.deleted || header.value != PropertyValue.Instance(type.id)) continue
                bulkWrite(header, header.pageId, header.path, PropertyValue.Group, deleted = false)
            }
            val takenNames = ownNamesAt(container)
            for (property in properties) {
                val slot = container.path.child(property.slotSegment)
                val root = overlay.value(container.pageId, slot)
                if (root == null || root.deleted) continue
                // A shared value another type of the page still reads stays where it is, attached to that type.
                if (container.path.isRoot && slotReaders(overlay, container, property.slotSegment).any { it.typeId != type.id }) continue
                if (change.keepValues || !container.path.isRoot) {
                    // Subproperties' values inside a group become the group's own fields first (§1.8).
                    releaseSubproperties(container.pageId, slot, property, allProperties, depth = 1)
                    val own = container.path.child(PathSegment.Name(uniqueOwnName(property.name, takenNames)))
                    moveSubtree(container.pageId, slot, own, copy = false)
                    // The own property keeps the type it had (proposed), so an empty one keeps its kind.
                    val moved = overlay.value(container.pageId, own)
                    if (moved != null && !moved.deleted) overlay.write(moved, moved.copy(declaredType = property.valueType))
                } else {
                    for (row in liveSubtree(container.pageId, slot)) bulkWrite(row, row.pageId, row.path, row.value, deleted = true)
                }
            }
        }
    }

    /**
     * Before a property becomes computed (docs/databases.md D5.2): on every container of its type, its live value
     * becomes an own property `n:<name>` (`name (2)` if taken) declared with the property's value type, or is deleted.
     * A Group's subproperties' values become the group's own fields first; a shared value another property of the
     * container still reads stays. Deepest containers first, as `type.releaseValues`.
     */
    private suspend fun releasePropertyValues(change: Change.PropertyReleaseValues) {
        val property = existingProperty(change.propertyId)
        if (property.deleted) return
        val declared = property.valueType.takeIf { it != ValueType.Computed }
        val allProperties = overlay.propertiesOfType(property.typeId).filter { !it.deleted }.sortedWith(propertyOrder)
        val containers = propertyContainers(overlay, property)
            .sortedWith(compareByDescending<Container> { it.path.depth }.thenBy { it.pageId.value }.thenBy { it.path.storageKey })
        for (container in containers) {
            val slot = container.path.child(property.slotSegment)
            val root = overlay.value(container.pageId, slot)
            if (root == null || root.deleted) continue
            if (property.isShareable && slotReaders(overlay, container, property.slotSegment).any { it.id != property.id }) continue
            if (change.keepValues) {
                releaseSubproperties(container.pageId, slot, property, allProperties, depth = 1)
                val own = container.path.child(PathSegment.Name(uniqueOwnName(property.name, ownNamesAt(container))))
                moveSubtree(container.pageId, slot, own, copy = false)
                val moved = overlay.value(container.pageId, own)
                if (moved != null && !moved.deleted && declared != null) overlay.write(moved, moved.copy(declaredType = declared))
            } else {
                for (row in liveSubtree(container.pageId, slot)) bulkWrite(row, row.pageId, row.path, row.value, deleted = true)
            }
        }
    }

    /**
     * Turns the values of [property]'s subproperties inside the live group at [slot] into own fields of that group
     * (`p:<num>` → `n:num`), deepest first, each keeping its declared type. Nothing if [slot] holds no live group.
     */
    private suspend fun releaseSubproperties(
        pageId: PageId,
        slot: ValuePath,
        property: PropertyDefinition,
        allProperties: List<PropertyDefinition>,
        depth: Int,
    ) {
        if (property.valueType != ValueType.Group || depth > PropertyLimits.MAX_PROPERTY_NESTING) return
        if (overlay.value(pageId, slot)?.let { !it.deleted && it.value == PropertyValue.Group } != true) return
        val takenNames = ownNamesAt(Container(pageId, slot))
        for (child in allProperties.filter { it.parentId == property.id }) {
            val childSlot = slot.child(child.slotSegment)
            val row = overlay.value(pageId, childSlot)
            if (row == null || row.deleted) continue
            releaseSubproperties(pageId, childSlot, child, allProperties, depth + 1)
            val own = slot.child(PathSegment.Name(uniqueOwnName(child.name, takenNames)))
            moveSubtree(pageId, childSlot, own, copy = false)
            val moved = overlay.value(pageId, own)
            if (moved != null && !moved.deleted) overlay.write(moved, moved.copy(declaredType = child.valueType))
        }
    }

    /** The names of the live own properties directly in [container]. */
    private suspend fun ownNamesAt(container: Container): MutableSet<String> =
        overlay.valuesOfPage(container.pageId)
            .filter { !it.deleted && it.path.parent == container.path }
            .mapNotNullTo(HashSet()) { (it.path.last as? PathSegment.Name)?.name }

    /** Moves (or copies) the live subtree at [source] to [target] on behalf of a bulk change. */
    private suspend fun moveSubtree(pageId: PageId, source: ValuePath, target: ValuePath, copy: Boolean) {
        for (row in liveSubtree(pageId, source)) {
            val targetPath = source.replacePrefixOf(row.path, target)
            val existingTarget = overlay.value(pageId, targetPath)
            if (existingTarget != null && !existingTarget.deleted) continue
            val template = (existingTarget ?: row.copy(path = targetPath)).copy(position = row.position)
            bulkWrite(existingTarget, pageId, targetPath, row.value, deleted = false, template = template)
            if (!copy) bulkWrite(row, row.pageId, row.path, row.value, deleted = true)
        }
    }

    private suspend fun revertBulk(change: Change.ValueRevertBulk) {
        if (change.mark.isEmpty() || change.mark.length > MAX_MARK_LENGTH) reject(RejectionReason.Malformed, "mark")
        for (row in overlay.valuesMarked(change.mark).sortedBy { it.entityId }) {
            val previous = row.bulkPrevious ?: continue
            val swapped = row.copy(
                value = previous.value,
                deleted = previous.deleted,
                bulkPrevious = BulkPrevious(row.value, row.deleted),
            )
            overlay.write(row, withVersion(row, swapped))
        }
    }

    /** Writes a row on behalf of a bulk change: marked, remembering its state before (a missing row as a tombstone). */
    private fun bulkWrite(
        before: PropertyValueRow?,
        pageId: PageId,
        path: ValuePath,
        value: PropertyValue,
        deleted: Boolean,
        template: PropertyValueRow? = null,
    ) {
        val base = template ?: before ?: PropertyValueRow(pageId, path, value)
        // A row an earlier bulk change of this operation wrote keeps that change's mark and its state before the
        // operation, so reverting that change (which runs after this one's revert) restores it.
        val marked = if (before != null && isSameOperationMark(before.bulkMark, operation)) {
            base.copy(value = value, deleted = deleted, bulkMark = before.bulkMark, bulkPrevious = before.bulkPrevious)
        } else {
            val previous = BulkPrevious(before?.value ?: PropertyValue.Empty, before?.deleted ?: true)
            base.copy(value = value, deleted = deleted, bulkMark = bulkMark, bulkPrevious = previous)
        }
        overlay.write(before, withVersion(before, marked))
    }

    /** The live rows at [path] and below, parents first. */
    private suspend fun liveSubtree(pageId: PageId, path: ValuePath): List<PropertyValueRow> =
        overlay.valuesOfPage(pageId).filter { !it.deleted && path.isPrefixOf(it.path) }.sortedBy { it.path.storageKey }

    // ---- Shared checks ----

    /**
     * A confirmed content write counts the version of the row at that key up by one and records the device (as a
     * block's text version, operations.md §2; row-local since OPS_VERSION 14, accounts.md A18). [before] is the row
     * stored at [row]'s key right now (null: none yet, the version starts at 1), so a row moved onto a key that held a
     * tombstone still counts on from the tombstone's version and never goes back.
     */
    private fun withVersion(before: PropertyValueRow?, row: PropertyValueRow): PropertyValueRow {
        if (!context.isConfirmed) return row
        return row.copy(version = (before?.version ?: 0) + 1, deviceId = operation.deviceId)
    }

    private suspend fun existingPage(pageId: PageId) {
        requirePageId(pageId, "pageId")
        overlay.page(pageId) ?: reject(RejectionReason.NotFound, "page $pageId")
    }

    private suspend fun existingType(typeId: TypeId): TypeDefinition {
        requireTypeId(typeId, "typeId")
        return overlay.type(typeId) ?: reject(RejectionReason.NotFound, "type $typeId")
    }

    private suspend fun existingProperty(propertyId: PropertyId): PropertyDefinition {
        requirePropertyId(propertyId)
        return overlay.property(propertyId) ?: reject(RejectionReason.NotFound, "property $propertyId")
    }

    private suspend fun existingValue(pageId: PageId, path: ValuePath): PropertyValueRow {
        requirePageId(pageId, "pageId")
        requirePath(path)
        return overlay.value(pageId, path) ?: reject(RejectionReason.NotFound, "no value at $path")
    }

    private companion object {
        /** A mark is an operation id, `#` and a change index. */
        const val MAX_MARK_LENGTH = 64
    }
}

/**
 * A Group property is a container (docs/properties.md §1.9): it is never "may be empty", and its default is never an
 * explicit empty. Checked on creation only, where the change itself says so (a flag set later on a property that is or
 * becomes a Group is kept and ignored, see [PropertyDefinition.allowsEmpty], so races never reject).
 */
private fun requireContainerSettings(valueType: ValueType, mayBeEmpty: Boolean, defaultValue: PropertyValue?, shareable: Boolean) {
    // A computed property stores nothing (docs/databases.md D5.1): no "may be empty", no sharing, no default. Checked
    // on creation only; a flag reaching it later by a race is kept and ignored (allowsEmpty, isShareable).
    if (valueType == ValueType.Computed) {
        if (mayBeEmpty) reject(RejectionReason.Malformed, "a computed property cannot be \"may be empty\"")
        if (shareable) reject(RejectionReason.Malformed, "a computed property cannot be shareable")
        if (defaultValue != null) reject(RejectionReason.Malformed, "a computed property has no default")
        return
    }
    if (valueType != ValueType.Group) return
    if (mayBeEmpty) reject(RejectionReason.Malformed, "a group is never empty, so it cannot be \"may be empty\"")
    if (defaultValue == PropertyValue.Empty) reject(RejectionReason.Malformed, "a group's default cannot be empty")
}

/** True if [path] of [pageId] holds a group (§1.9): a Group property's slot, a shared group key, or an own group. */
internal suspend fun isGroupSlot(reader: RowReader, pageId: PageId, path: ValuePath): Boolean = when (val last = path.last) {
    is PathSegment.Shared -> last.shareKey == ValueType.Group.shareKey
    is PathSegment.Property -> reader.property(last.propertyId)?.valueType == ValueType.Group
    is PathSegment.Name -> reader.value(pageId, path)?.let { row ->
        row.declaredType == ValueType.Group || (!row.deleted && row.value == PropertyValue.Group)
    } == true
    is PathSegment.Element, null -> false
}

/**
 * The value a `value.set` stores (§1.9): its value, except that an explicit empty written to a group (from a client
 * from before groups became containers) is stored as the group itself, with its contents untouched. Shared by apply
 * and the inverse, so undo expects what was stored.
 */
internal suspend fun storedValueOf(reader: RowReader, change: Change.ValueSet): PropertyValue =
    storedValueAt(reader, change.pageId, change.path, change.value)

private suspend fun storedValueAt(reader: RowReader, pageId: PageId, path: ValuePath, value: PropertyValue): PropertyValue =
    if (value == PropertyValue.Empty && isGroupSlot(reader, pageId, path)) PropertyValue.Group else value

/**
 * Where a `value.set` writes and what it stores ([resolveValueSet]): the row at [path] gets [value]; [header], if not
 * null, is a group header (the converted property's slot, with no live row) written as `group` first.
 */
internal data class ValueSetTarget(val path: ValuePath, val value: PropertyValue, val header: ValuePath?)

/**
 * Where [change] writes in the state [reader] (just before it), with the header to write first and the value stored
 * ([storedValueOf]); shared by apply and the inverse so that undo expects exactly what was written.
 */
internal suspend fun resolveValueSet(reader: RowReader, change: Change.ValueSet): ValueSetTarget {
    val redirected = valueSetTarget(reader, change)
    if (redirected == change.path) return ValueSetTarget(change.path, storedValueOf(reader, change), header = null)
    val atSlot = redirected.parent == change.path
    val slotRow = if (atSlot) reader.value(change.pageId, change.path) else null
    val header = if (atSlot && (slotRow == null || slotRow.deleted)) change.path else null
    return ValueSetTarget(redirected, storedValueAt(reader, change.pageId, redirected, change.value), header)
}

/**
 * The path [change] writes to (docs/properties.md §1.9, "late writes"): its own path, except for a write of a converted
 * property's **old kind** by a device that had not seen the conversion to Group. A Group property P converted with
 * "Move them into a subproperty" records the subproperty C that received its values ([PropertyDefinition.nestedInto]);
 * such a write goes into C, like the values converted before it:
 * - at P's slot (`…/p:P`): a value of C's kind, or an explicit empty, is written at `…/p:P/<C's slot>` (apply writes the
 *   group header at P's slot first if it has no live row);
 * - below P's slot, where the next segment is not one of P's subproperties (a list element when C is a list, a field
 *   of C's instance type): `…/p:P/<rest>` → `…/p:P/<C's slot>/<rest>`, if C has a live value on that page.
 *
 * Only while P is live, declares `group` and is keyed by id (not shareable), C is a live subproperty of P that is not a
 * group, P's slot reads as the group (no row, a deleted row, `group` or a legacy empty; not a value kept aside) and the
 * new path is within the depth limit. Otherwise the path is unchanged (the write lands where it says, last writer
 * wins). It reads only the state, so every replica decides the same at apply time, also when re-applying after a rebase.
 */
suspend fun valueSetTarget(reader: RowReader, change: Change.ValueSet): ValuePath {
    val segments = change.path.segments
    for (index in segments.indices) {
        val segment = segments[index] as? PathSegment.Property ?: continue
        val property = reader.property(segment.propertyId) ?: continue
        // An instance's field (or a property no longer a group): a group may still be further down.
        if (property.deleted || !property.isGroup) continue
        val rest = segments.subList(index + 1, segments.size)
        val next = rest.firstOrNull()
        val nextProperty = (next as? PathSegment.Property)?.let { reader.property(it.propertyId) }
        // Inside one of the group's own subproperties: look further down.
        if (nextProperty != null && nextProperty.parentId == property.id) continue
        val child = nestedChildOf(reader, property) ?: return change.path
        val slot = ValuePath(segments.subList(0, index + 1))
        if (!isGroupLike(reader.value(change.pageId, slot))) return change.path
        val childPath = slot.child(child.slotSegment)
        val target = when {
            next == null -> {
                val fits = change.value == PropertyValue.Empty ||
                    (change.value != PropertyValue.Group && kindMatches(change.value, child.valueType))
                if (!fits) return change.path
                childPath
            }
            (next is PathSegment.Element && child.valueType is ValueType.ListOf) ||
                (nextProperty != null && (child.valueType as? ValueType.TypeRef)?.typeId == nextProperty.typeId) -> {
                if (reader.value(change.pageId, childPath)?.deleted != false) return change.path
                ValuePath(childPath.segments + rest)
            }
            else -> return change.path
        }
        return if (pathProblem(target) == null) target else change.path
    }
    return change.path
}

/** The live, non-group subproperty that received [property]'s values (a live Group keyed by id), or null. */
private suspend fun nestedChildOf(reader: RowReader, property: PropertyDefinition): PropertyDefinition? {
    if (property.shareable) return null
    val child = property.nestedInto?.let { reader.property(it) } ?: return null
    return child.takeIf { !it.deleted && it.parentId == property.id && !it.isGroup }
}

/** A Group property's slot row that reads as the group: none, deleted, `group` or a legacy explicit empty. */
private fun isGroupLike(row: PropertyValueRow?): Boolean = isAbsentGroupHeader(row) || row?.value == PropertyValue.Group

private fun requireTypeId(typeId: TypeId, field: String) {
    if (!isValidUuid(typeId.value)) reject(RejectionReason.Malformed, "$field is not a UUID")
}

private fun requirePropertyId(propertyId: PropertyId) {
    if (!isValidUuid(propertyId.value)) reject(RejectionReason.Malformed, "propertyId is not a UUID")
}

private fun requireName(name: String, field: String) {
    nameProblem(name, field)?.let { reject(RejectionReason.Malformed, it) }
}

/** A type's property name: a well-formed name, and not the reserved `tags` (ui-properties.md B4). */
private fun requirePropertyName(name: String) {
    requireName(name, "name")
    if (isReservedPropertyName(name)) reject(RejectionReason.Malformed, "\"${ReservedProperties.TAGS}\" is reserved for the page's tags")
}

private fun requirePath(path: ValuePath) {
    pathProblem(path)?.let { reject(RejectionReason.Malformed, it) }
}

private fun requireValue(value: PropertyValue) {
    valueProblem(value)?.let { reject(RejectionReason.Malformed, it) }
}

private fun requireValueType(valueType: ValueType) {
    valueTypeProblem(valueType)?.let { reject(RejectionReason.Malformed, it) }
}
