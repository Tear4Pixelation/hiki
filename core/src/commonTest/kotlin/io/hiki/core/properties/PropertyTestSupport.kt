package io.hiki.core.properties

import io.hiki.core.model.ChoiceId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.shareKey
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.applyOrFail
import io.hiki.core.operations.undo
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.assertIs

/** A small in-memory workspace for property tests: ids, envelopes and shortcuts for the common setup steps. */
class PropertyWorld {
    val fixtures = OperationFixtures()
    val state = InMemoryStateView()
    private var nextId = 0x1000L
    private val positions = FractionalIndex.nBetween(null, null, 50).iterator()

    fun typeId(): TypeId = TypeId(uuid(nextId++))
    fun propertyId(): PropertyId = PropertyId(uuid(nextId++))
    fun elementId(): ElementId = ElementId(uuid(nextId++))
    fun choiceId(): ChoiceId = ChoiceId(uuid(nextId++))
    fun position(): FractionalIndex = positions.next()

    suspend fun apply(vararg changes: Change): ApplyResult.Applied = apply(changes.toList())

    suspend fun apply(changes: List<Change>): ApplyResult.Applied = state.applyOrFail(fixtures.operation(changes))

    /** Applies as confirmed by the server at [serverSequence], from [device]. */
    suspend fun applyConfirmed(serverSequence: Long, device: DeviceId, vararg changes: Change): ApplyResult.Applied =
        state.applyOrFail(fixtures.operation(changes.toList(), device), ApplyContext.confirmed(serverSequence, OperationFixtures.RECEIVED_AT))

    suspend fun rejection(vararg changes: Change): ApplyResult.Rejected =
        assertIs<ApplyResult.Rejected>(applyOperation(state, fixtures.operation(changes.toList()), ApplyContext.Local))

    suspend fun undo(applied: ApplyResult.Applied, force: Boolean = false): UndoPlan = state.undo(applied, fixtures, force)

    suspend fun page(title: String = "Page"): PageId {
        val pageId = fixtures.pageId()
        apply(Change.PageCreate(pageId, null, position(), title))
        return pageId
    }

    suspend fun type(name: String): TypeId {
        val typeId = typeId()
        apply(Change.TypeCreate(typeId, name))
        return typeId
    }

    suspend fun property(
        typeId: TypeId,
        name: String,
        valueType: ValueType = ValueType.Text,
        mayBeEmpty: Boolean = false,
        shareable: Boolean = false,
        defaultValue: PropertyValue? = null,
    ): PropertyId {
        val propertyId = propertyId()
        apply(Change.PropertyCreate(propertyId, typeId, name, valueType, mayBeEmpty, shareable, defaultValue, position()))
        return propertyId
    }

    /** A subproperty of the Group property [parentId] (docs/properties.md §1.8). */
    suspend fun child(
        parentId: PropertyId,
        name: String,
        valueType: ValueType = ValueType.Text,
        mayBeEmpty: Boolean = false,
        shareable: Boolean = false,
        defaultValue: PropertyValue? = null,
    ): PropertyId {
        val propertyId = propertyId()
        apply(Change.PropertyCreateChild(propertyId, parentId, name, valueType, mayBeEmpty, shareable, defaultValue, position()))
        return propertyId
    }

    suspend fun set(pageId: PageId, path: ValuePath, value: PropertyValue, position: FractionalIndex? = null): ApplyResult.Applied =
        apply(Change.ValueSet(pageId, path, value, position))

    suspend fun value(pageId: PageId, path: ValuePath): PropertyValueRow? = state.value(pageId, path)

    fun registry(): TypeRegistry = TypeRegistry(state.allTypes, state.allProperties)

    fun pageProperties(pageId: PageId): PageProperties =
        resolvePageProperties(pageId, state.allMemberships, state.allValues, registry())
}

fun byId(propertyId: PropertyId): ValuePath = ValuePath.of(PathSegment.Property(propertyId))

fun byName(name: String): ValuePath = ValuePath.of(PathSegment.Name(name))

/** The slot of shareable properties called [name] declaring [valueType] (docs/properties.md §1.4). */
fun byShared(name: String, valueType: ValueType): ValuePath = ValuePath.of(PathSegment.Shared(name, valueType.shareKey))

fun ValuePath.property(propertyId: PropertyId): ValuePath = child(PathSegment.Property(propertyId))

fun ValuePath.name(name: String): ValuePath = child(PathSegment.Name(name))

fun ValuePath.element(elementId: ElementId): ValuePath = child(PathSegment.Element(elementId))

fun text(value: String): PropertyValue = PropertyValue.Text(value)
