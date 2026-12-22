package io.hiki.core.operations

import io.hiki.core.notifications.CommentLevel
import io.hiki.core.databases.AggregateKind
import io.hiki.core.databases.BlockFormulaTarget
import io.hiki.core.databases.BlockHeight
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.FieldKey
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.GroupHeaderConfig
import io.hiki.core.databases.RowMode
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldValue
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.DeviceId
import io.hiki.core.embeds.BlockRange
import io.hiki.core.embeds.EmbedConfig
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.embeds.RangeBound
import io.hiki.core.text.BlockText
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.ordering.FractionalIndex
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random

/**
 * Seeded generator of random changes against a state, for property-based tests, the differential storage test and the
 * convergence simulation (docs/operations.md §9). Most changes are valid; some target missing ids, create cycles or
 * reuse ids, so rejections are exercised too. Deterministic for a given seed and sequence of states.
 *
 * About a third of the changes are property changes (docs/properties.md §2) when [withProperties] is set.
 *
 * Generators that feed the same state (several simulated devices) need different [idNamespace]s, or their new ids
 * collide.
 */
class RandomChanges(
    seed: Int,
    private val idNamespace: Int = 0,
    private val withProperties: Boolean = true,
    private val withDatabases: Boolean = true,
    /**
     * The device the generated operations will come from. When set, about half of the text edits are `block.textDelta`s
     * (docs/rtc.md R2) made from the block's state in the given view with this device's ids, the way an editor makes
     * them from its local optimistic state; null keeps every text edit a `block.editText`.
     */
    private val textDeviceId: DeviceId? = null,
    /**
     * When set, about [COMMENT_SHARE] % of the changes are comment changes (docs/comments.md §8) by one of these authors
     * (the generating device's principals); null draws no comment change and no extra random number, so existing seeds
     * generate what they always did.
     */
    private val commentAuthors: List<io.hiki.core.comments.CommentAuthorRef>? = null,
    /**
     * When set, about [EMBED_SHARE] % of the changes write embed blocks (docs/embeds.md §2.1): a new one, or an existing
     * one pointed at another range, of a random (sometimes missing) page; false draws no extra random number, so
     * existing seeds generate what they always did.
     */
    private val withEmbeds: Boolean = false,
    /**
     * When set, about [CANVAS_SHARE] % of the changes are canvas changes (docs/canvas.md §2.4): a canvas page, or a
     * `canvas.set` of a random field (sometimes invalid, sometimes on a document block or a missing frame); false draws
     * no extra random number, so existing seeds generate what they always did.
     */
    private val withCanvas: Boolean = false,
) {
    private val random = Random(seed)

    /**
     * Text states advanced by the deltas of the operation being generated ([operationChanges] makes several changes
     * against one view): a second delta to the same block must not reuse the first one's clocks.
     */
    private val operationTextStates = HashMap<BlockId, BlockText>()
    private var nextIdNumber = 1L
    private val positionPool: List<FractionalIndex> = FractionalIndex.nBetween(null, null, 24)

    /** Ids handed out so far, including ones whose creation may have been rejected. */
    private val knownPageIds = ArrayList<PageId>()
    private val knownBlockIds = ArrayList<BlockId>()
    private val knownTypeIds = ArrayList<TypeId>()
    private val knownPropertyIds = ArrayList<PropertyId>()
    private val choicePool = List(3) { SelectChoice(ChoiceId(nextUuid()), listOf("Low", "High", "Done")[it]) }
    private val adHocNames = listOf("due", "address", "topic", "city", "note")

    /** 1..[maxChanges] changes against [view]. */
    suspend fun operationChanges(view: StateView, maxChanges: Int = 4): List<Change> {
        operationTextStates.clear()
        operationFullTextBlocks.clear()
        operationMovedBlocks.clear()
        operationTitleStates.clear()
        operationRenamedPages.clear()
        val changes = List(random.nextInt(1, maxChanges + 1)) { nextChange(view) }
        operationTextStates.clear()
        operationFullTextBlocks.clear()
        operationMovedBlocks.clear()
        operationTitleStates.clear()
        operationRenamedPages.clear()
        return changes
    }

    /** One change against [view], on its own (an operation of one change). */
    suspend fun change(view: StateView): Change {
        operationTextStates.clear()
        operationFullTextBlocks.clear()
        operationMovedBlocks.clear()
        operationTitleStates.clear()
        operationRenamedPages.clear()
        return nextChange(view)
    }

    /**
     * Blocks a full-text writer (`block.editText`, a database or formula change) changed in the operation being
     * generated. An editor never mixes both kinds on one block in one operation, and the undo of such a mix restores
     * the text but not necessarily the order (a delta's re-insert anchors on tombstones the full-text write passed).
     */
    private val operationFullTextBlocks = HashSet<BlockId>()

    private suspend fun nextChange(view: StateView): Change {
        val change = generatedChange(view)
        val fullTextBlock = when (change) {
            is Change.BlockEditText -> change.blockId
            is Change.DatabaseSet -> change.blockId
            is Change.RewriteFormula -> (change.target as? BlockFormulaTarget)?.blockId
            is Change.RenameSharedField -> (change.target as? io.hiki.core.databases.SharedFieldTarget.Block)?.blockId
            else -> null
        }
        val result = if (fullTextBlock != null) {
            // A full-text write after a delta to the same block in this operation: a harmless rename instead.
            if (fullTextBlock in operationTextStates || fullTextBlock in operationMovedBlocks) {
                Change.PageRename(pick(knownPageIds), title())
            } else {
                operationFullTextBlocks += fullTextBlock
                change
            }
        } else {
            change
        }
        // Titles (docs/rtc-r5.md §6), as block text: never a rename after a title delta of the same page in one operation.
        if (result is Change.PageRename) {
            val device = textDeviceId
            if (device != null && result.pageId in operationTitleStates) return titleDelta(view, result.pageId, device)
            operationRenamedPages += result.pageId
        }
        return result
    }

    /** Title states advanced by this operation's title deltas (as [operationTextStates]). */
    private val operationTitleStates = HashMap<PageId, BlockText>()

    /** Pages this operation renamed (full text): no title delta after it in the same operation. */
    private val operationRenamedPages = HashSet<PageId>()

    /**
     * A `page.titleDelta` of [device] on [pageId] (docs/rtc-r5.md §6), made like [textDelta] from the title's state in
     * [view]. A title whose state can't be read gets a rename instead.
     */
    private suspend fun titleDelta(view: StateView, pageId: PageId, device: DeviceId): Change {
        val page = view.page(pageId) ?: return Change.PageRename(pageId, title())
        val state = operationTitleStates[pageId] ?: PageTitles.stateOf(page)?.also { operationTitleStates[pageId] = it }
            ?: return Change.PageRename(pageId, title())
        val start = random.nextInt(state.length + 1)
        val deleteLength = if (state.length == start || random.nextInt(3) == 0) 0 else random.nextInt(1, minOf(6, state.length - start) + 1)
        var delta = state.delete(start, deleteLength)
        val inserted = if (deleteLength == 0 || random.nextBoolean()) randomText(maxLength = 8).ifEmpty { "t" } else ""
        if (inserted.isNotEmpty()) delta += state.insert(device, start, inserted)
        return Change.PageTitleDelta(pageId, delta)
    }

    private suspend fun generatedChange(view: StateView): Change {
        val existingPages = knownPageIds.filter { view.page(it) != null }
        val existingBlocks = knownBlockIds.filter { view.block(it) != null }
        if (existingPages.isEmpty()) return Change.PageCreate(newPageId(), null, position(), title())
        val authors = commentAuthors
        if (authors != null && random.nextInt(100) < COMMENT_SHARE) return commentChange(view, existingPages, existingBlocks, authors)
        if (withProperties && random.nextInt(100) < PROPERTY_SHARE) return propertyChange(view, existingPages)
        if (withEmbeds && random.nextInt(100) < EMBED_SHARE) return embedChange(view, existingPages, existingBlocks)
        if (withCanvas && random.nextInt(100) < CANVAS_SHARE) return canvasChange(existingPages, existingBlocks)
        if (withDatabases && random.nextInt(100) < DATABASE_SHARE) {
            return if (random.nextInt(3) == 0) savedViewChange(view) else databaseChange(view, existingPages, existingBlocks)
        }
        val roll = random.nextInt(100)
        return when {
            roll < 14 -> Change.PageCreate(newPageId(), parentOrNull(existingPages), position(), title())
            roll < 20 -> {
                val pageId = pick(existingPages)
                val device = textDeviceId
                // In the delta bucket about half of the title edits are title deltas (docs/rtc-r5.md §6).
                if (device != null && pageId !in operationRenamedPages && random.nextBoolean()) titleDelta(view, pageId, device)
                else Change.PageRename(pageId, title())
            }
            roll < 30 -> Change.PageMove(pick(existingPages), parentOrNull(existingPages), position())
            roll < 36 -> Change.PageDelete(pick(existingPages))
            roll < 42 -> pageRestore(existingPages)
            roll < 60 -> Change.BlockCreate(newBlockId(), pick(existingPages), position(), text())
            existingBlocks.isEmpty() -> Change.BlockCreate(newBlockId(), pick(existingPages), position(), text())
            roll < 78 -> {
                val blockId = pick(existingBlocks)
                val device = textDeviceId
                if (device != null && blockId !in operationFullTextBlocks && blockId !in operationMovedBlocks && random.nextBoolean()) {
                    // docs/rtc-r5.md §5: in the delta bucket a sixth of these are moves (split or merge).
                    if (random.nextInt(6) == 0) moveChange(view, blockId, existingBlocks) else textDelta(view, blockId, device)
                } else {
                    Change.BlockEditText(blockId, text(), view.block(blockId)!!.textVersion)
                }
            }
            roll < 86 -> Change.BlockMove(pick(existingBlocks), pick(existingPages), position())
            roll < 92 -> blockDelete(view, pick(existingBlocks))
            roll < 97 -> Change.BlockRestore(pick(existingBlocks))
            roll < 98 -> Change.PageRename(missingPageId(), title())
            roll < 99 -> Change.BlockCreate(pick(existingBlocks), pick(existingPages), position(), text())
            else -> Change.BlockEditText(missingBlockId(), text(), 0)
        }
    }

    /**
     * A `block.split` of [blockId] after a random character of its state in [view] (or before all of them), or a
     * `block.merge` of it into another block (docs/rtc-r5.md §5). Both blocks then take no other text change in this
     * operation (its later deltas would be made on states the move changed).
     */
    private suspend fun moveChange(view: StateView, blockId: BlockId, existingBlocks: List<BlockId>): Change {
        fun touched(id: BlockId) = id in operationTextStates || id in operationFullTextBlocks || id in operationMovedBlocks
        if (touched(blockId)) return Change.PageRename(pick(knownPageIds), title())
        val state = view.block(blockId)?.let(BlockTexts::stateOf)
        if (random.nextBoolean() || state == null) {
            val into = pick(existingBlocks)
            if (touched(into)) return Change.PageRename(pick(knownPageIds), title())
            operationMovedBlocks += blockId
            operationMovedBlocks += into
            return Change.BlockMerge(blockId, into)
        }
        val ids = state.allIds()
        val after = if (ids.isEmpty() || random.nextInt(5) == 0) null else ids[random.nextInt(ids.size)]
        val newBlock = newBlockId()
        operationMovedBlocks += blockId
        operationMovedBlocks += newBlock
        return Change.BlockSplit(blockId, newBlock, position(), after?.toString())
    }

    /** Blocks a move of this operation touched: no other text change on them in it (made on states the move changed). */
    private val operationMovedBlocks = HashSet<BlockId>()

    /**
     * A delete; in the delta bucket, every other block's delete (by id, so no extra random draw shifts the seeds) carries
     * the seen ranges of the generating view's state (docs/rtc.md §2.5).
     */
    private suspend fun blockDelete(view: StateView, blockId: BlockId): Change.BlockDelete {
        if (textDeviceId == null || blockId.value.hashCode() and 1 == 0) return Change.BlockDelete(blockId)
        val state = view.block(blockId)?.let(BlockTexts::stateOf) ?: return Change.BlockDelete(blockId)
        return Change.BlockDelete(blockId, state.seenRanges())
    }

    /** A random property change (docs/properties.md §2): schema, memberships, values and bulk changes. */
    private suspend fun propertyChange(view: StateView, existingPages: List<PageId>): Change {
        val types = knownTypeIds.filter { view.type(it) != null }
        if (types.isEmpty() || (types.size < 3 && random.nextInt(4) == 0)) return Change.TypeCreate(newTypeId(), title().ifBlank { "T" })
        val properties = knownPropertyIds.mapNotNull { view.property(it) }
        if (properties.isEmpty()) return propertyCreate(types)
        val property = pick(properties)
        val pageId = pick(existingPages)
        val pageValues = view.valuesOfPage(pageId)
        val roll = random.nextInt(100)
        return when {
            roll < 6 -> if (random.nextInt(3) == 0) propertyCreateChild(properties) else propertyCreate(types)
            roll < 8 -> Change.TypeRename(pick(types), title().ifBlank { "T" })
            roll < 9 -> if (random.nextBoolean()) Change.TypeDelete(pick(types)) else Change.TypeRestore(pick(types))
            roll < 10 -> when (random.nextInt(5)) {
                0 -> Change.TypeReleaseValues(pick(types), random.nextBoolean())
                1 -> Change.TypeSetIcon(pick(types), if (random.nextBoolean()) null else pick(listOf("menu_book", "task_alt")))
                2 -> typeCreateDescription(pick(types))
                3 -> Change.PageCopyBlocks(pick(existingPages), pick(existingPages))
                else -> Change.PageMoveType(pageId, pick(types), if (random.nextBoolean()) null else position())
            }
            roll < 12 -> if (random.nextBoolean()) Change.PropertyRename(property.id, title().ifBlank { "p" })
            else Change.PropertyRenameWithValues(property.id, title().ifBlank { "p" })
            roll < 15 -> Change.PropertySetShareable(property.id, random.nextBoolean())
            roll < 17 -> Change.PropertySetMayBeEmpty(property.id, random.nextBoolean())
            roll < 19 -> Change.PropertySetDefault(property.id, if (random.nextBoolean()) null else scalarValue())
            roll < 20 -> Change.PropertyMove(property.id, position())
            roll < 21 -> if (random.nextBoolean()) Change.PropertySetPreview(property.id, random.nextBoolean())
            else Change.PropertySetPreviewName(property.id, if (random.nextBoolean()) null else pick(listOf("KA number", "Due")))
            roll < 23 -> if (random.nextBoolean()) Change.PropertyDelete(property.id) else Change.PropertyRestore(property.id)
            // Select choices (§1.11): order, colour and icon, against whole-list retypes of the same select.
            roll < 25 && random.nextInt(3) == 0 -> choiceChange(property)
            roll < 25 -> Change.PropertySetValueType(property.id, valueType(types))
            // Computed properties (docs/databases.md D5.2): formulas (a computed one or not), releases, retypes to it.
            roll < 26 -> when (random.nextInt(3)) {
                0 -> Change.PropertySetFormula(property.id, if (random.nextInt(4) == 0) null else StoredCode(pick(formulaPool)))
                1 -> Change.PropertyReleaseValues(property.id, random.nextBoolean())
                else -> Change.PropertySetValueType(property.id, ValueType.Computed)
            }
            roll < 30 -> Change.PropertyFillMissing(property.id, if (random.nextInt(3) == 0) PropertyValue.Empty else scalarValue())
            roll < 32 -> Change.PropertyDeleteValues(property.id)
            roll < 34 -> Change.PropertyConvertValues(property.id, property.valueType, scalarType())
            // Converting to Group (§1.9): into one of the property's subproperties, or deleting; mostly a no-op unless
            // the property declares group now.
            // Where late writes of the old kind go (§1.9): one of the property's subproperties, or none.
            roll < 36 && random.nextInt(4) == 0 -> Change.PropertySetNestedInto(
                property.id,
                properties.filter { it.parentId == property.id }.let { if (it.isEmpty() || random.nextInt(3) == 0) null else pick(it).id },
            )
            roll < 36 -> Change.PropertyNestValues(
                property.id,
                scalarType(),
                properties.filter { it.parentId == property.id }.let { if (it.isEmpty() || random.nextInt(3) == 0) null else pick(it).id },
            )
            roll < 37 -> Change.PropertyRelocateValues(property.id, random.nextBoolean())
            roll < 38 -> Change.PropertyAdoptValues(property.id, if (random.nextBoolean()) pageId else null)
            roll < 41 -> {
                val marked = pageValues.mapNotNull { it.bulkMark }
                if (marked.isEmpty()) Change.PageAddType(pageId, pick(types)) else Change.ValueRevertBulk(pick(marked))
            }
            roll < 50 -> Change.PageAddType(pageId, pick(types))
            roll < 52 -> Change.PageSetPreview(
                pageId,
                ValuePath.of(if (random.nextBoolean()) property.slotSegment else PathSegment.Name(pick(adHocNames))),
                listOf(true, false, null)[random.nextInt(3)],
            )
            roll < 57 -> Change.PageRemoveType(pageId, pick(types))
            roll < 80 -> valueSet(pageId, properties, pageValues.filter { !it.deleted }.map { it.path to it.value })
            pageValues.isEmpty() -> Change.PageAddType(pageId, pick(types))
            roll < 87 -> Change.ValueDelete(pageId, pick(pageValues).path)
            roll < 91 -> Change.ValueRestore(pageId, pick(pageValues).path)
            roll < 94 -> {
                val elements = pageValues.filter { it.path.last is PathSegment.Element }
                if (elements.isEmpty()) Change.ValueDelete(pageId, pick(pageValues).path)
                else Change.ValueMove(pageId, pick(elements).path, position())
            }
            roll < 95 -> Change.ValueRekey(pageId, ValuePath.of(PathSegment.Name(pick(adHocNames))), ValuePath.of(PathSegment.Name(pick(adHocNames))))
            roll < 96 -> Change.ValueDeclare(pageId, ValuePath.of(PathSegment.Name(pick(adHocNames))), if (random.nextBoolean()) null else scalarType())
            roll < 98 -> tagsChange(pageId, pageValues.filter { !it.deleted && it.path.parent == TAGS_PATH }.map { it.path })
            else -> Change.ValueSet(missingPageId(), ValuePath.of(PathSegment.Name("x")), PropertyValue.Text("x"))
        }
    }

    /** The built-in tags (ui-properties.md B4): the list, a new tag, a deleted tag, and now and then a malformed one. */
    private fun tagsChange(pageId: PageId, tagPaths: List<ValuePath>): Change = when (random.nextInt(5)) {
        0 -> Change.ValueSet(pageId, TAGS_PATH, PropertyValue.ListValue)
        1 -> if (tagPaths.isEmpty()) Change.ValueSet(pageId, TAGS_PATH, PropertyValue.ListValue) else Change.ValueDelete(pageId, pick(tagPaths))
        2 -> Change.ValueSet(pageId, TAGS_PATH, scalarValue())
        else -> Change.ValueSet(pageId, TAGS_PATH.child(PathSegment.Element(ElementId(nextUuid()))), PropertyValue.Text(pick(listOf("sea", "Sea", "#war", "peace"))), position())
    }

    /** A type's description page (ui-types.md T1); its derived id joins the pages blocks are written to. */
    private fun typeCreateDescription(typeId: TypeId): Change.TypeCreateDescription {
        val pageId = descriptionPageIdOf(typeId)
        if (pageId !in knownPageIds) knownPageIds.add(pageId)
        return Change.TypeCreateDescription(typeId, pageId)
    }

    private fun propertyCreate(types: List<TypeId>): Change.PropertyCreate {
        val valueType = valueType(types)
        return Change.PropertyCreate(
            propertyId = newPropertyId(),
            typeId = pick(types),
            name = pick(adHocNames),
            valueType = valueType,
            mayBeEmpty = mayBeEmptyFor(valueType),
            shareable = random.nextInt(3) == 0 && (valueType != ValueType.Computed || random.nextInt(20) == 0),
            defaultValue = defaultFor(valueType),
            position = position(),
        )
    }

    /** A Group property is never "may be empty" (docs/properties.md §1.9); now and then one is, and is rejected. */
    private fun mayBeEmptyFor(valueType: ValueType): Boolean =
        random.nextBoolean() && ((valueType != ValueType.Group && valueType != ValueType.Computed) || random.nextInt(20) == 0)

    /** A default, or none; a Group property's default is never an explicit empty (but now and then it is, rejected). */
    private fun defaultFor(valueType: ValueType): PropertyValue? {
        if (!random.nextBoolean()) return null
        if (valueType == ValueType.Group) return if (random.nextInt(20) == 0) PropertyValue.Empty else PropertyValue.Group
        // A computed property has no default (D5.1); now and then one is given, and rejected.
        if (valueType == ValueType.Computed) return if (random.nextInt(20) == 0) scalarValue() else null
        return scalarValue()
    }

    /**
     * A subproperty (docs/properties.md §1.8), mostly of a Group property; now and then of another one (rejected) or
     * of a subproperty (nesting).
     */
    private fun propertyCreateChild(properties: List<PropertyDefinition>): Change.PropertyCreateChild {
        val groups = properties.filter { it.valueType == ValueType.Group }
        val parent = if (groups.isNotEmpty() && random.nextInt(5) != 0) pick(groups) else pick(properties)
        val valueType = when (random.nextInt(8)) {
            0, 1 -> ValueType.Group
            2 -> ValueType.Computed // a computed subproperty: `this` is the item holding the group (D5)
            else -> scalarType()
        }
        return Change.PropertyCreateChild(
            propertyId = newPropertyId(),
            parentId = parent.id,
            name = pick(adHocNames),
            valueType = valueType,
            mayBeEmpty = mayBeEmptyFor(valueType),
            shareable = random.nextInt(3) == 0 && (valueType != ValueType.Computed || random.nextInt(20) == 0),
            defaultValue = defaultFor(valueType),
            position = position(),
        )
    }

    /** A value somewhere in the page's tree: a declared slot, an ad-hoc name, or below an existing container. */
    private fun valueSet(
        pageId: PageId,
        properties: List<PropertyDefinition>,
        liveRows: List<Pair<ValuePath, PropertyValue>>,
    ): Change {
        val containers = liveRows.filter { (_, value) -> value == PropertyValue.Group || value == PropertyValue.ListValue || value is PropertyValue.Instance }
        val parentAndValue = if (containers.isNotEmpty() && random.nextInt(3) == 0) pick(containers) else null
        val parent = parentAndValue?.first ?: ValuePath.ROOT
        val segment: PathSegment = when {
            parentAndValue?.second == PropertyValue.ListValue -> PathSegment.Element(ElementId(nextUuid()))
            random.nextBoolean() -> pick(properties).slotSegment
            else -> PathSegment.Name(pick(adHocNames))
        }
        val path = parent.child(segment)
        val existing = liveRows.any { it.first == path }
        val position = if (segment is PathSegment.Element && !existing) position() else null
        val value = when (random.nextInt(10)) {
            0 -> PropertyValue.Group
            1 -> PropertyValue.ListValue
            2 -> knownTypeIds.firstOrNull()?.let(PropertyValue::Instance) ?: PropertyValue.Group
            else -> scalarValue()
        }
        return Change.ValueSet(pageId, path, value, position, baseVersion = 0)
    }

    private fun valueType(types: List<TypeId>): ValueType = when (random.nextInt(9)) {
        0 -> ValueType.ListOf(scalarType())
        1 -> ValueType.TypeRef(pick(types))
        2 -> ValueType.Group
        3 -> ValueType.Computed
        else -> scalarType()
    }

    /** Computed formulas (D5): plain text with names; whether they check is the client's business, never apply's. */
    private val formulaPool: List<String> = listOf("", "1 + 2", "this.title()", "pages(Book).count()", "this.due ?: today()")

    /** A move, colour or icon of one of the pool's choices (gone or not: a missing choice or anchor is no effect). */
    private fun choiceChange(property: PropertyDefinition): Change {
        val choiceId = pick(choicePool).id
        return when (random.nextInt(4)) {
            3 -> Change.PropertyRenameChoice(property.id, choiceId, pick(listOf("Low", "Mid", "High", "Done")))
            0 -> Change.PropertyMoveChoice(property.id, choiceId, if (random.nextInt(3) == 0) null else pick(choicePool).id)
            1 -> Change.PropertySetChoiceColor(property.id, choiceId, if (random.nextInt(4) == 0) null else pick(listOf("red", "blue", "#3a7bd5")))
            else -> Change.PropertySetChoiceIcon(property.id, choiceId, if (random.nextInt(4) == 0) null else pick(listOf("🔥", "✅", "flag")))
        }
    }

    private fun scalarType(): ValueType = when (random.nextInt(7)) {
        0 -> ValueType.Text
        1 -> ValueType.Number
        2 -> ValueType.Checkbox
        3 -> ValueType.Date
        4 -> ValueType.Select(choicePool)
        5 -> ValueType.Tag
        else -> ValueType.DateTime
    }

    private fun scalarValue(): PropertyValue = when (random.nextInt(9)) {
        // Tags (G21): valid ones, sometimes the text a page's tags line holds; "#x" is malformed (rejected).
        8 -> PropertyValue.Tag(listOf("school", "physics", "Physics", "#physics").random(random))
        0 -> PropertyValue.Number(random.nextInt(-5, 100).toString())
        1 -> PropertyValue.Checkbox(random.nextBoolean())
        2 -> PropertyValue.Date("2026-0${random.nextInt(1, 10)}-1${random.nextInt(0, 10)}")
        3 -> PropertyValue.Select(pick(choicePool).id)
        4 -> PropertyValue.Text(listOf("1", "yes", "Low", "2026-11-14", "", "#school").random(random))
        5 -> PropertyValue.Empty
        else -> PropertyValue.Text(text())
    }

    /**
     * A database block (docs/databases.md D1) or a `database.set` on one: every field kind, on a few shared slot ids
     * (so devices race on the same views), sometimes on a missing slot or with an invalid value (rejected).
     */
    private suspend fun databaseChange(view: StateView, existingPages: List<PageId>, existingBlocks: List<BlockId>): Change {
        val databaseBlocks = existingBlocks.filter { blockId -> view.block(blockId)?.text?.let(::isDatabaseBlockText) == true }
        // G23 / D9: a text block with inline formulas, or a rename's compare-and-set on one (matching or stale).
        if (existingBlocks.isNotEmpty() && random.nextInt(8) == 0) {
            return if (random.nextInt(3) == 0) {
                Change.BlockCreate(newBlockId(), pick(existingPages), position(), "Due {=${pick(inlinePool)}} and {=${pick(inlinePool)}}")
            } else {
                Change.RewriteFormula(BlockFormulaTarget.Inline(pick(existingBlocks)), pick(inlinePool), pick(inlinePool))
            }
        }
        if (databaseBlocks.isEmpty() || random.nextInt(5) == 0) {
            val config = DatabaseConfig(views = mapOf(pick(slotPool) to randomSlot()))
            return Change.BlockCreate(newBlockId(), pick(existingPages), position(), renderDatabaseBlock(config))
        }
        val blockId = pick(databaseBlocks)
        val slotId = pick(slotPool)
        fun viewField(field: ViewField, value: JsonElement?) = Change.DatabaseSet(blockId, DatabaseField.View(slotId, field), value)
        val currentQuery = (view.block(blockId)?.text?.let(::parseDatabaseBlock)?.views?.get(slotId) as? ViewSlot.Local)?.view?.query?.text
        return when (random.nextInt(19)) {
            // G22: a shareable property's rename moving shared keys (matching or a no-op), sometimes malformed.
            15 -> sharedFieldRename(io.hiki.core.databases.SharedFieldTarget.Block(blockId))
            // G23: a rename's rewrite, planned from the current query (applies) or from a stale one (a no-op).
            13 -> Change.RewriteFormula(BlockFormulaTarget.ViewQuery(blockId, slotId), currentQuery?.takeIf { random.nextBoolean() } ?: pick(queryPool), pick(queryPool))
            14 -> Change.RewriteFormula(BlockFormulaTarget.FooterFormula(blockId, slotId, pick(fieldKeyPool)), pick(queryPool), pick(queryPool))
            0 -> Change.DatabaseSet(blockId, DatabaseField.Height, fieldValue(BlockHeight.serializer(), pick(listOf(BlockHeight.Fit, BlockHeight.All, BlockHeight.Fixed(random.nextInt(120, 900))))))
            1 -> Change.DatabaseSet(blockId, DatabaseField.Slot(slotId), if (random.nextInt(4) == 0) null else fieldValue(ViewSlot.serializer(), randomSlot()))
            2 -> Change.DatabaseSet(blockId, DatabaseField.SlotPosition(slotId), fieldValue(FractionalIndex.serializer(), position()))
            3 -> Change.DatabaseSet(blockId, DatabaseField.SlotDeleted(slotId), JsonPrimitive(random.nextBoolean()))
            4 -> viewField(ViewField.Name, JsonPrimitive(pick(listOf("Table", "Board", "Class tests", "Due soon"))))
            5 -> viewField(ViewField.Query, fieldValue(StoredCode.serializer(), StoredCode(pick(queryPool))))
            6, 7 -> viewField(ViewField.Column(pick(fieldKeyPool)), if (random.nextInt(4) == 0) null else fieldValue(ColumnConfig.serializer(), ColumnConfig(position(), random.nextInt(48, 400))))
            8 -> viewField(ViewField.FooterCell(pick(fieldKeyPool)), if (random.nextInt(3) == 0) null else fieldValue(FooterCell.serializer(), FooterCell.Preset(pick(AggregateKind.entries))))
            9 -> viewField(ViewField.Kind, fieldValue(ViewKind.serializer(), pick(ViewKind.entries)))
            10 -> viewField(pick(listOf(ViewField.ShowIncomplete, ViewField.Footer, ViewField.GroupFooter)), JsonPrimitive(random.nextBoolean()))
            11 -> viewField(ViewField.RowMode, fieldValue(RowMode.serializer(), pick(RowMode.entries)))
            12 -> viewField(ViewField.GroupHeader, fieldValue(GroupHeaderConfig.serializer(), pick(listOf(GroupHeaderConfig.Preview, GroupHeaderConfig.None))))
            // A board's own column order (ui-select.md): some of the pool's choices, or [] (in sync).
            // A board's options (ui-databases.md "View kinds", OPS 18): none, defaults, or columns from the pool (a key
            // that isn't a property is rejected as malformed).
            18 -> viewField(ViewField.Board, randomBoardOptions())
            17 -> viewField(ViewField.BoardColumnOrder, fieldValue(kotlinx.serialization.builtins.ListSerializer(io.hiki.core.model.ChoiceId.serializer()), choicePool.shuffled(random).take(random.nextInt(0, 4)).map { it.id }))
            // Invalid: a width out of range is rejected as malformed.
            else -> viewField(ViewField.Column("title"), fieldValue(ColumnConfig.serializer(), ColumnConfig(position(), 5)))
        }
    }

    private fun randomBoardOptions(): JsonElement? = when (random.nextInt(4)) {
        0 -> null
        1 -> fieldValue(io.hiki.core.databases.BoardOptions.serializer(), io.hiki.core.databases.BoardOptions())
        else -> fieldValue(
            io.hiki.core.databases.BoardOptions.serializer(),
            io.hiki.core.databases.BoardOptions(if (random.nextBoolean()) "p:${nextUuid()}:${nextUuid()}" else pick(fieldKeyPool), pick(io.hiki.core.databases.CardSize.entries), pick(io.hiki.core.databases.EmptyColumns.entries)),
        )
    }

    private fun randomSlot(): ViewSlot =
        if (random.nextInt(4) == 0) {
            ViewSlot.Saved(position(), deleted = random.nextInt(6) == 0, savedViewId = pick(savedViewPool))
        } else {
            ViewSlot.Local(position(), deleted = random.nextInt(6) == 0, view = randomView())
        }

    private fun randomView(): ViewConfig = ViewConfig(pick(listOf("Table", "Board", "Class tests")), pick(ViewKind.entries), StoredCode(pick(queryPool)))

    /**
     * A saved-view change (docs/databases.md D11) on a few shared ids, so devices race on the same saved views:
     * create (an id another device created first is rejected, `alreadyExists`), every field of `savedView.set`, delete
     * and restore (also on a missing one: `notFound`), a rename's `formula.rewrite` of its query or a footer (G23:
     * a compare-and-set, often from the current query), and an invalid value (`malformed`).
     */
    private suspend fun savedViewChange(view: StateView): Change {
        val existing = savedViewPool.filter { view.savedView(it) != null }
        if (existing.isEmpty() || random.nextInt(6) == 0) {
            return Change.SavedViewCreate(pick(savedViewPool), io.hiki.core.databases.savedViewValue(randomView()))
        }
        val savedViewId = if (random.nextInt(20) == 0) pick(savedViewPool) else pick(existing)
        fun set(field: ViewField, value: JsonElement?) = Change.SavedViewSet(savedViewId, field, value)
        return when (random.nextInt(16)) {
            15 -> set(ViewField.Board, randomBoardOptions())
            13 -> sharedFieldRename(io.hiki.core.databases.SharedFieldTarget.SavedView(savedViewId))
            11 -> {
                val current = view.savedView(savedViewId)?.view?.query?.text
                Change.RewriteFormula(io.hiki.core.databases.SavedViewFormulaTarget.Query(savedViewId), current?.takeIf { random.nextBoolean() } ?: pick(queryPool), pick(queryPool))
            }
            12 -> Change.RewriteFormula(io.hiki.core.databases.SavedViewFormulaTarget.FooterFormula(savedViewId, pick(fieldKeyPool)), pick(queryPool), pick(queryPool))
            0 -> Change.SavedViewDelete(savedViewId)
            1 -> Change.SavedViewRestore(savedViewId)
            2 -> set(ViewField.Name, JsonPrimitive(pick(listOf("Class tests", "Due soon", "By subject"))))
            3, 4 -> set(ViewField.Query, fieldValue(StoredCode.serializer(), StoredCode(pick(queryPool))))
            5, 6 -> set(ViewField.Column(pick(fieldKeyPool)), if (random.nextInt(4) == 0) null else fieldValue(ColumnConfig.serializer(), ColumnConfig(position(), random.nextInt(48, 400))))
            7 -> set(ViewField.FooterCell(pick(fieldKeyPool)), if (random.nextInt(3) == 0) null else fieldValue(FooterCell.serializer(), FooterCell.Preset(pick(AggregateKind.entries))))
            8 -> set(ViewField.Kind, fieldValue(ViewKind.serializer(), pick(ViewKind.entries)))
            9 -> set(pick(listOf(ViewField.ShowIncomplete, ViewField.Footer, ViewField.GroupFooter)), JsonPrimitive(random.nextBoolean()))
            10 -> set(ViewField.RowMode, fieldValue(RowMode.serializer(), pick(RowMode.entries)))
            // Invalid: an empty name is rejected as malformed.
            else -> set(ViewField.Name, JsonPrimitive(""))
        }
    }

    /** G22: `view.renameSharedField` between the pool's shared names; one in eight has a malformed share key. */
    private fun sharedFieldRename(target: io.hiki.core.databases.SharedFieldTarget): Change {
        val names = listOf("due", "deadline")
        val shareKey = if (random.nextInt(8) == 0) "te:xt" else "text"
        return Change.RenameSharedField(target, shareKey, pick(names), pick(names), keep = random.nextInt(3) == 0)
    }

    private val savedViewPool: List<io.hiki.core.databases.SavedViewId> =
        List(3) { io.hiki.core.databases.SavedViewId("5a7e" + it.toString().padStart(4, '0') + "-0000-7000-8000-000000000000") }

    private val slotPool: List<ViewSlotId> = List(3) { ViewSlotId("5107" + it.toString().padStart(4, '0') + "-0000-7000-8000-000000000000") }
    private val fieldKeyPool: List<FieldKey> = listOf("title", "tags", "s:text:due", "s:text:deadline")
    private val queryPool: List<String> = listOf("", "pages(Book)", "pages(Book).where(\"x\" in it.tags())\n  .sort(it.title())", "pages(Task) // todo", "pages(Book)\n  .group(it.title())", "pages(Book)\n  .sort(it.title())\n  .group(it.tags())\n  .sort(desc(it.count()))")
    private val inlinePool: List<String> = listOf(" pages(Book).count() ", " pages(Novel).count() ", " \"}\" + this.title() ")

    private fun pageRestore(existingPages: List<PageId>): Change.PageRestore =
        if (random.nextBoolean()) {
            Change.PageRestore(pick(existingPages))
        } else {
            Change.PageRestore(pick(existingPages), parentOrNull(existingPages), position())
        }

    private val knownThreadIds = ArrayList<io.hiki.core.comments.ThreadId>()
    private val knownCommentIds = ArrayList<io.hiki.core.comments.CommentId>()

    /**
     * A random comment change: new threads on pages, blocks and text ranges, replies, edits, deletes and restores,
     * resolves, reactions, and re-anchorings by range (an editor's split or merge, the healing pass).
     */
    private suspend fun commentChange(
        view: StateView,
        existingPages: List<PageId>,
        existingBlocks: List<BlockId>,
        authors: List<io.hiki.core.comments.CommentAuthorRef>,
    ): Change {
        val author = pick(authors)
        val threads = knownThreadIds.mapNotNull { view.commentThread(it) }
        val comments = knownCommentIds.mapNotNull { view.comment(it) }
        val roll = random.nextInt(100)
        return when {
            threads.isEmpty() || roll < 30 -> {
                val threadId = io.hiki.core.comments.ThreadId(nextUuid()).also(knownThreadIds::add)
                val commentId = io.hiki.core.comments.CommentId(nextUuid()).also(knownCommentIds::add)
                val block = if (existingBlocks.isEmpty() || random.nextInt(4) == 0) null else view.block(pick(existingBlocks))
                when {
                    block == null -> Change.CommentCreate(threadId, pick(existingPages), CommentLevel.Page, commentId, author, commentBody())
                    block.text.isEmpty() || random.nextInt(3) == 0 ->
                        Change.CommentCreate(threadId, block.pageId, CommentLevel.Block, commentId, author, commentBody(), blockId = block.id)
                    else -> Change.CommentCreate(
                        threadId, block.pageId, CommentLevel.Text, commentId, author, commentBody(),
                        blockId = block.id, range = textRange(block.text.length),
                    )
                }
            }
            roll < 50 -> Change.CommentReply(pick(threads).id, io.hiki.core.comments.CommentId(nextUuid()).also(knownCommentIds::add), author, commentBody())
            roll < 58 && comments.isNotEmpty() -> Change.CommentEdit(pick(comments).id, commentBody())
            roll < 66 && comments.isNotEmpty() -> Change.CommentDelete(pick(comments).id, author)
            roll < 70 && comments.isNotEmpty() -> Change.CommentRestore(pick(comments).id, commentBody(), author)
            roll < 80 -> Change.CommentResolve(pick(threads).id, random.nextBoolean(), author)
            roll < 86 && comments.isNotEmpty() -> {
                val userId = (author as? io.hiki.core.comments.CommentAuthorRef.Person)?.userId ?: "nobody"
                Change.CommentReact(pick(comments).id, pick(reactionPool), userId, random.nextBoolean())
            }
            roll < 90 -> Change.CommentDeleteThread(pick(threads).id, author)
            existingBlocks.isEmpty() -> Change.CommentResolve(pick(threads).id, random.nextBoolean(), author)
            else -> {
                val block = view.block(pick(existingBlocks))!!
                val thread = pick(threads)
                if (block.text.isEmpty() || random.nextBoolean()) {
                    Change.CommentReanchor(thread.id, CommentLevel.Block, blockId = block.id)
                } else {
                    Change.CommentReanchor(thread.id, CommentLevel.Text, blockId = block.id, range = textRange(block.text.length))
                }
            }
        }
    }

    private val reactionPool = listOf("+1", "tada", "heart")

    private fun textRange(length: Int): io.hiki.core.comments.TextRange {
        val start = random.nextInt(length)
        return io.hiki.core.comments.TextRange(start, random.nextInt(start + 1, length + 1))
    }

    private fun commentBody(): String = randomText(maxLength = 30).ifBlank { "ok" }

    private fun <Item> pick(items: List<Item>): Item = items[random.nextInt(items.size)]

    private fun parentOrNull(existingPages: List<PageId>): PageId? =
        if (random.nextInt(4) == 0) null else pick(existingPages)

    private fun position(): FractionalIndex = pick(positionPool)

    private fun title(): String = randomText(maxLength = 12)

    private fun text(): String = randomText(maxLength = 40)

    /**
     * A `block.textDelta` of [device] on [blockId]: an insert, a delete or a replacement at a random place, made from the
     * block's state in [view] (or the state an earlier delta of this operation left). A block whose state can't be read
     * gets an edit instead.
     */
    private suspend fun textDelta(view: StateView, blockId: BlockId, device: DeviceId): Change {
        val block = view.block(blockId)!!
        val state = operationTextStates[blockId] ?: BlockTexts.stateOf(block)?.also { operationTextStates[blockId] = it }
            ?: return Change.BlockEditText(blockId, text(), block.textVersion)
        val start = random.nextInt(state.length + 1)
        val deleteLength = if (state.length == start || random.nextInt(3) == 0) 0 else random.nextInt(1, minOf(8, state.length - start) + 1)
        var delta = state.delete(start, deleteLength)
        val inserted = if (deleteLength == 0 || random.nextBoolean()) randomText(maxLength = 12).ifEmpty { "x" } else ""
        if (inserted.isNotEmpty()) delta += state.insert(device, start, inserted)
        return Change.BlockTextDelta(blockId, delta)
    }

    /** A new embed block, or an existing one's text set to another source; the source page is sometimes missing. */
    private suspend fun embedChange(view: StateView, existingPages: List<PageId>, existingBlocks: List<BlockId>): Change {
        val sourcePage = if (random.nextInt(10) == 0) missingPageId() else pick(existingPages)
        fun bound(): RangeBound? = if (random.nextInt(4) == 0) null else RangeBound(position(), if (existingBlocks.isEmpty()) missingBlockId() else pick(existingBlocks))
        val text = EmbedConfigCodec.render(EmbedConfig(EmbedSource.of(sourcePage, BlockRange(bound(), bound()))))
        val embedBlocks = existingBlocks.filter { blockId -> view.block(blockId)?.text?.let(EmbedConfigCodec::isEmbedText) == true }
        if (embedBlocks.isEmpty() || random.nextBoolean()) return Change.BlockCreate(newBlockId(), pick(existingPages), position(), text)
        val blockId = pick(embedBlocks)
        return Change.BlockEditText(blockId, text, view.block(blockId)!!.textVersion)
    }

    /**
     * A canvas page, or a `canvas.set` of a random field (docs/canvas.md §2.4): placements as items (sometimes in a frame
     * that may be a block of another page or none), members of a random head, geometry, colour and style fields, now
     * and then an invalid value or a block that isn't on a canvas page.
     */
    private fun canvasChange(existingPages: List<PageId>, existingBlocks: List<BlockId>): Change {
        if (existingBlocks.isEmpty() || random.nextInt(6) == 0) {
            return Change.PageCreate(newPageId(), parentOrNull(existingPages), position(), title(), layout = io.hiki.core.canvas.PageLayout.Canvas)
        }
        val blockId = pick(existingBlocks)
        fun coordinate() = random.nextInt(-2000, 2000).toDouble()
        fun at() = io.hiki.core.canvas.CanvasAt(if (random.nextInt(4) == 0) pick(existingBlocks) else null, coordinate(), coordinate())
        val json = io.hiki.core.canvas.CanvasJson
        fun end(): io.hiki.core.canvas.ConnectorEnd =
            if (random.nextInt(4) == 0) io.hiki.core.canvas.ConnectorEnd.Free(coordinate(), coordinate()) else io.hiki.core.canvas.ConnectorEnd.OnItem(pick(existingBlocks))
        return when (random.nextInt(13)) {
            // C2: arrows (a placement with ends, its ends, route, heads, dash) and groups.
            8 -> {
                val arrow = io.hiki.core.canvas.CanvasConnector(end(), end(), io.hiki.core.canvas.ConnectorRoute.entries[random.nextInt(3)])
                val item = io.hiki.core.canvas.CanvasPlacement.Item(io.hiki.core.canvas.ItemKind.Connector, at(), null, position(), connector = arrow)
                Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.Placement, json.placementValue(item))
            }
            9 -> Change.CanvasSet(
                blockId,
                if (random.nextBoolean()) io.hiki.core.canvas.CanvasField.ConnectorFrom else io.hiki.core.canvas.CanvasField.ConnectorTo,
                json.element(io.hiki.core.canvas.ConnectorEnd.serializer(), end()),
            )
            10 -> when (random.nextInt(3)) {
                0 -> Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.ConnectorRoute, json.element(io.hiki.core.canvas.ConnectorRoute.serializer(), io.hiki.core.canvas.ConnectorRoute.entries[random.nextInt(3)]))
                1 -> Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.ConnectorHeads, json.element(io.hiki.core.canvas.ConnectorHeads.serializer(), io.hiki.core.canvas.ConnectorHeads.entries[random.nextInt(3)]))
                else -> Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.ConnectorDash, kotlinx.serialization.json.JsonPrimitive(random.nextBoolean()))
            }
            11 -> Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.Group, if (random.nextBoolean()) null else kotlinx.serialization.json.JsonPrimitive("g" + random.nextInt(4)))
            0, 1 -> {
                val kind = if (random.nextInt(4) == 0) io.hiki.core.canvas.ItemKind.Frame else io.hiki.core.canvas.ItemKind.Text
                val item = io.hiki.core.canvas.CanvasPlacement.Item(kind, at(), null, position())
                Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.Placement, json.placementValue(item))
            }
            2 -> Change.CanvasSet(
                blockId,
                io.hiki.core.canvas.CanvasField.Placement,
                if (random.nextInt(3) == 0) null else json.placementValue(io.hiki.core.canvas.CanvasPlacement.Member(pick(existingBlocks))),
            )
            3 -> Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.At, json.element(io.hiki.core.canvas.CanvasAt.serializer(), at()))
            4 -> Change.CanvasSet(
                blockId,
                io.hiki.core.canvas.CanvasField.Size,
                if (random.nextBoolean()) null else json.element(io.hiki.core.canvas.CanvasSize.serializer(), io.hiki.core.canvas.CanvasSize(random.nextInt(24, 900).toDouble())),
            )
            5 -> Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.Z, kotlinx.serialization.json.JsonPrimitive(position().key))
            6 -> Change.CanvasSet(
                blockId,
                io.hiki.core.canvas.CanvasField.Color,
                if (random.nextInt(4) == 0) null else json.element(io.hiki.core.canvas.ItemColor.serializer(), io.hiki.core.canvas.ItemColor.entries[random.nextInt(6)]),
            )
            7 -> Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.Style("textAlign"), if (random.nextBoolean()) null else kotlinx.serialization.json.JsonPrimitive("center"))
            // Invalid: out of range (malformed).
            else -> Change.CanvasSet(blockId, io.hiki.core.canvas.CanvasField.Size, json.element(io.hiki.core.canvas.CanvasSize.serializer(), io.hiki.core.canvas.CanvasSize(5.0)))
        }
    }

    private fun randomText(maxLength: Int): String {
        val alphabet = "abcdefgh ijk\n\t#*-[]äö"
        return CharArray(random.nextInt(0, maxLength + 1)) { alphabet[random.nextInt(alphabet.length)] }.concatToString()
    }

    private fun newPageId(): PageId = PageId(nextUuid()).also(knownPageIds::add)

    private fun newBlockId(): BlockId = BlockId(nextUuid()).also(knownBlockIds::add)

    private fun newTypeId(): TypeId = TypeId(nextUuid()).also(knownTypeIds::add)

    private fun newPropertyId(): PropertyId = PropertyId(nextUuid()).also(knownPropertyIds::add)

    private fun missingPageId(): PageId = PageId(nextUuid())

    private fun missingBlockId(): BlockId = BlockId(nextUuid())

    private fun nextUuid(): String =
        idNamespace.toString(16).padStart(8, '0') + "-0000-7000-8000-" + (nextIdNumber++).toString(16).padStart(12, '0')

    private companion object {
        /** Percentage of property changes once a page exists. */
        const val PROPERTY_SHARE = 35

        /** Percentage of the remaining changes that are database blocks or `database.set` (docs/databases.md D1). */
        const val DATABASE_SHARE = 8

        /** Percentage of embed block changes when [withEmbeds] is set (docs/embeds.md §8). */
        const val EMBED_SHARE = 6

        /** Percentage of canvas changes when [withCanvas] is set (docs/canvas.md §2.4). */
        const val CANVAS_SHARE = 10

        /** Percentage of comment changes when comment authors are given (docs/comments.md §8). */
        const val COMMENT_SHARE = 12

        val TAGS_PATH: ValuePath = ValuePath.of(PathSegment.Name("tags"))
    }
}
