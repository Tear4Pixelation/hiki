package io.hiki.app.types

import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.model.OperationId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Book with a Group property `ka` (preview on) and its subproperties `num` (Text, previewed, preview name "KA number")
 * and `issued` (Date, may be empty), written to [TypesFixture]'s session store; the type editor reads and writes
 * through the session's real [StoreTypeEditorSource].
 */
class NestedTypes(val fixture: TypesFixture) {
    val ka: PropertyId = PropertyId.generate()
    lateinit var num: PropertyDefinition
    lateinit var issued: PropertyDefinition
    lateinit var source: TypeEditorSource
    lateinit var editing: TypeEditing

    fun open(): NestedTypes = runBlocking {
        val last = fixture.registry().liveProperties(fixture.book).maxOf { it.position }
        val numId = PropertyId.generate()
        val issuedId = PropertyId.generate()
        val first = FractionalIndex.between(null, null)
        fixture.store.writer.submit(
            listOf(
                Change.PropertyCreate(ka, fixture.book, "ka", ValueType.Group, position = FractionalIndex.between(last, null)),
                Change.PropertySetPreview(ka, true),
                Change.PropertyCreateChild(numId, ka, "num", ValueType.Text, position = first),
                Change.PropertySetPreview(numId, true),
                Change.PropertySetPreviewName(numId, "KA number"),
                Change.PropertyCreateChild(issuedId, ka, "issued", ValueType.Date, mayBeEmpty = true, position = FractionalIndex.between(first, null)),
            ),
        )
        val registry = fixture.registry()
        num = registry.property(numId)!!
        issued = registry.property(issuedId)!!
        // The session's source: page titles come from its page tree (the retype dialog's rows).
        source = fixture.types.source
        val host = object : TypeEditorHost {
            override fun submit(changes: List<Change>): Deferred<SubmitResult> = fixture.scope.async { fixture.store.writer.submit(changes) }

            override suspend fun undoIfNewest(operationId: OperationId): HistoryOutcome = HistoryOutcome.Nothing
        }
        editing = TypeEditing(source, host, fixture.scope)
        withTimeout(5_000) { while (editing.registry?.property(numId) == null) delay(5) }
        this@NestedTypes
    }

    fun screen(): TypeScreenState = runBlocking {
        val state = editing.screen(fixture.book, fixture.scope)
        withTimeout(5_000) { while (state.pages == null || state.type == null) delay(5) }
        state
    }

    /** The store's registry now. */
    fun registry(): TypeRegistry = fixture.registry()

    /** Where `ka`'s group lives on a page of Book. */
    val kaPath: ValuePath get() = ValuePath.of(registry().property(ka)!!.slotSegment)

    /** Gives the page [title] a `ka` group, with `num` = [num] if not null. */
    fun setKa(title: String, num: String? = null) = runBlocking {
        val pageId = fixture.pageId(title)
        val changes = mutableListOf<Change>(Change.ValueSet(pageId, kaPath, PropertyValue.Group))
        if (num != null) changes += Change.ValueSet(pageId, kaPath.child(this@NestedTypes.num.slotSegment), PropertyValue.Text(num))
        fixture.store.writer.submit(changes)
    }
}
