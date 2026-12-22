package io.hiki.core.query

import io.hiki.core.lang.ItemRef
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.RandomChanges
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.rowKey
import io.hiki.core.properties.findInstances
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The index against the store's own queries (D4.6): `findInstances` on random data gives the same items and
 * completeness; an index kept current by [QueryIndex.apply] (with unwinds, as a rebase does) equals a fresh load.
 */
class QueryIndexTest {
    private val seeds = 0 until 30
    private val steps = 60

    @Test
    fun itemsAndCompletenessMatchFindInstancesOnRandomData() = runTest {
        var compared = 0
        for (seed in seeds) {
            val view = grow(seed, steps)
            val index = fresh(view)
            for (type in view.allTypes) {
                val expected = findInstances(view, type.id)
                    .filter { index.isVisible(it.pageId) }
                    .map { Triple(it.pageId, it.path, it.complete) }
                    .sortedWith(compareBy({ it.first.value }, { it.second.storageKey }))
                val actual = index.itemsOf(setOf(type.id)).map { Triple(it.ref.pageId, it.ref.path, it.complete) }
                assertEquals(expected, actual, "seed $seed type ${type.id}")
                compared += actual.size
            }
        }
        assertTrue(compared > 50, "random data has items ($compared)")
    }

    @Test
    fun incrementalUpdatesEqualAFreshLoadAlsoAcrossUnwinds() = runTest {
        for (seed in seeds) {
            val generator = RandomChanges(seed)
            val fixtures = OperationFixtures()
            val random = Random(seed)
            val view = InMemoryStateView()
            val index = QueryIndex(emptyList(), emptyList(), emptyList(), emptyList(), TODAY)
            for (step in 0 until steps) {
                // Types load on first use, at random moments (proposed 19).
                if (random.nextInt(6) == 0) view.allTypes.forEach { if (!index.isLoaded(it.id)) load(index, view, it.id) }
                val operation = fixtures.operation(generator.operationChanges(view))
                val result = applyOperation(view, operation, ApplyContext.Local) as? ApplyResult.Applied ?: continue
                view.write(result.rowWrites)
                applyTo(index, view, result.rowWrites)
                if (random.nextInt(5) == 0) {
                    // A rebase: unwind the operation (a create is gone again), then re-apply it.
                    view.restoreBeforeImages(result.rowWrites)
                    applyTo(index, view, result.rowWrites)
                    view.write(result.rowWrites)
                    applyTo(index, view, result.rowWrites)
                }
                if (step % 15 == 14) assertSameAs(fresh(view, loaded = index.loaded), index, view, "seed $seed step $step")
            }
            assertSameAs(fresh(view, loaded = index.loaded), index, view, "seed $seed end")
        }
    }

    @Test
    fun deltasNameThePagesAndTypesTheyTouch() = runTest {
        val fixture = ViewFixture()
        val physics = fixture.assessment("Test 1", 2.0, io.hiki.core.lang.LangFixture.written)
        val index = fixture.index()
        val row = fixture.values.first { it.pageId == physics && it.propertyId == io.hiki.core.lang.LangFixture.grade }
        val delta = index.apply(listOf(RowState(row.rowKey, row.copy(value = PropertyValue.Number("3")))))
        val change = delta.pages.getValue(physics)
        assertEquals(setOf(io.hiki.core.lang.LangFixture.assessment), change.itemTypes)
        assertEquals(setOf(io.hiki.core.lang.LangFixture.grade), change.properties)
        assertTrue(!delta.schemaChanged && delta.pagesToLoad.isEmpty())
        assertEquals(io.hiki.core.lang.LangValue.Number(3.0), index.field(ItemRef(physics, typeId = io.hiki.core.lang.LangFixture.assessment), io.hiki.core.lang.LangFixture.grade))
    }

    @Test
    fun theFastValueDecoderAgreesWithTheSerializerOrStepsAside() {
        val values = listOf(
            PropertyValue.Text("plain"), PropertyValue.Text("with \"quote\""), PropertyValue.Text("line\nbreak"), PropertyValue.Text(""),
            PropertyValue.Text("ünïcode ✓"), PropertyValue.Number("-1.5"), PropertyValue.Checkbox(true), PropertyValue.Checkbox(false),
            PropertyValue.Date("2026-11-15"), PropertyValue.DateTime("2026-11-15T10:00:00Z"), PropertyValue.Empty, PropertyValue.Group,
            PropertyValue.ListValue, PropertyValue.Select(io.hiki.core.model.ChoiceId(io.hiki.core.lang.LangFixture.uuid(7))),
            PropertyValue.Instance(TypeId(io.hiki.core.lang.LangFixture.uuid(8))), PropertyValue.Tag("physics"),
        )
        for (value in values) {
            val json = io.hiki.core.operations.HikiJson.client.encodeToString(PropertyValue.serializer(), value)
            val fast = decodeStoredValue(json)
            if (fast != null) assertEquals(value, fast, json)
            val index = QueryIndex(emptyList(), emptyList(), emptyList(), emptyList(), TODAY)
            assertEquals(value, index.decodeValue(json), json)
        }
        assertEquals(null, decodeStoredValue("{\"kind\":\"text\",\"text\":\"with \\\"quote\\\"\"}"), "escapes go to the serializer")
        assertEquals(PropertyValue.Number("7"), decodeStoredValue("{\"kind\":\"number\",\"number\":\"7\"}"))
        assertEquals(PropertyValue.Tag("physics"), decodeStoredValue("{\"kind\":\"tag\",\"tag\":\"physics\"}"))
        assertEquals(io.hiki.core.lang.LangValue.Text("physics"), primitiveLangValue(PropertyValue.Tag("physics"), io.hiki.core.model.ValueType.Tag), "a tag reads as text (G21)")
    }

    private suspend fun grow(seed: Int, steps: Int): InMemoryStateView {
        val generator = RandomChanges(seed)
        val fixtures = OperationFixtures()
        val view = InMemoryStateView()
        repeat(steps) {
            val result = applyOperation(view, fixtures.operation(generator.operationChanges(view)), ApplyContext.Local)
            if (result is ApplyResult.Applied) view.write(result.rowWrites)
        }
        return view
    }

    private fun fresh(view: InMemoryStateView, loaded: Set<TypeId>? = null): QueryIndex {
        val index = QueryIndex(view.allTypes, view.allProperties, view.allPages, view.allMemberships, TODAY, view.allPreviews)
        for (type in view.allTypes) if (loaded == null || type.id in loaded) load(index, view, type.id)
        return index
    }

    private fun load(index: QueryIndex, view: InMemoryStateView, typeId: TypeId) {
        val pages = (view.allMemberships.filter { it.typeId == typeId && !it.deleted }.map { it.pageId } +
            view.allValues.filter { !it.deleted && (it.value as? PropertyValue.Instance)?.typeId == typeId }.map { it.pageId }).distinct()
        index.loadType(typeId, pages, view.allValues.filter { it.pageId in pages })
    }

    /** What the engine does with a commit: apply the rows' states now, then load the pages the delta asks for. */
    private fun applyTo(index: QueryIndex, view: InMemoryStateView, writes: List<RowWrite>) {
        val snapshot = view.snapshot()
        val states = writes.map { write ->
            val after = when (write.entityKind) {
                io.hiki.core.model.EntityKind.Page -> snapshot.pages[PageId(write.entityId)]
                io.hiki.core.model.EntityKind.Block -> snapshot.blocks[io.hiki.core.model.BlockId(write.entityId)]
                io.hiki.core.model.EntityKind.Type -> snapshot.types[TypeId(write.entityId)]
                io.hiki.core.model.EntityKind.Property -> snapshot.properties[io.hiki.core.model.PropertyId(write.entityId)]
                io.hiki.core.model.EntityKind.Membership -> snapshot.memberships[write.entityId]
                io.hiki.core.model.EntityKind.Value -> snapshot.values[write.entityId]
                io.hiki.core.model.EntityKind.Preview -> snapshot.previews[write.entityId]
                io.hiki.core.model.EntityKind.SavedView -> snapshot.savedViews[io.hiki.core.databases.SavedViewId(write.entityId)]
                io.hiki.core.model.EntityKind.CommentThread -> snapshot.commentThreads[io.hiki.core.comments.ThreadId(write.entityId)]
                io.hiki.core.model.EntityKind.Comment -> snapshot.comments[io.hiki.core.comments.CommentId(write.entityId)]
                io.hiki.core.model.EntityKind.PageIteration -> snapshot.pageIterations[io.hiki.core.iterations.IterationId(write.entityId)]
            }
            RowState(write.rowKey, after)
        }
        val delta = index.apply(states)
        for (pageId in delta.pagesToLoad) index.loadPageValues(pageId, view.allValues.filter { it.pageId == pageId })
    }

    private fun assertSameAs(expected: QueryIndex, actual: QueryIndex, view: InMemoryStateView, message: String) {
        assertEquals(expected.loaded, actual.loaded, message)
        for (type in view.allTypes) {
            val items = expected.itemsOf(setOf(type.id))
            assertEquals(items, actual.itemsOf(setOf(type.id)), "$message: items of ${type.id}")
            for (item in items) {
                assertEquals(expected.issues(item.ref), actual.issues(item.ref), "$message: issues of $item")
                assertEquals(expected.title(item.ref), actual.title(item.ref), message)
                assertEquals(expected.tags(item.ref), actual.tags(item.ref), "$message: tags of ${item.ref.pageId}")
                for (property in expected.registry.liveDefinitions(type.id)) {
                    if (item.ref.path.depth + 2 > 16) continue
                    assertEquals(expected.field(item.ref, property.id), actual.field(item.ref, property.id), "$message: ${property.id} of $item")
                }
            }
        }
        for (page in view.allPages) {
            assertEquals(expected.isVisible(page.id), actual.isVisible(page.id), "$message: visibility of ${page.id}")
            assertEquals(expected.children(page.id, null), actual.children(page.id, null), "$message: children of ${page.id}")
            if (expected.hasValues(page.id)) assertEquals(expected.rowsOf(page.id).toSet(), actual.rowsOf(page.id).toSet(), "$message: values of ${page.id}")
        }
    }

    private companion object {
        const val TODAY = "2026-11-15"
    }
}
