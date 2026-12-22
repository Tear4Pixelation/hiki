package io.hiki.storage.databases

import io.hiki.storage.applyAsFeed
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.fieldValue
import io.hiki.core.databases.newDatabaseBlock
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.lang.LangValue
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.query.CellState
import io.hiki.core.query.MismatchReason
import io.hiki.core.query.ViewRequest
import io.hiki.core.query.ViewResult
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.commit
import io.hiki.storage.newTestDirectory
import io.hiki.storage.openTestStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The engine against a real client store (D4.3, D4.6): live results, invalidation by dependency, rebases, today. */
class DatabaseEngineTest {
    private val directory = newTestDirectory()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var today = "2026-11-15"

    private val assessment = TypeId.generate()
    private val task = TypeId.generate()
    private val grade = PropertyId.generate()
    private val kind = PropertyId.generate()
    private val due = PropertyId.generate()
    private val note = PropertyId.generate()
    private val written = SelectChoice(ChoiceId.generate(), "written")
    private val oral = SelectChoice(ChoiceId.generate(), "oral")
    private val host = PageId.generate()
    private val gradeColumn = FieldRef.Property(assessment, listOf(grade))

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.deleteRecursively()
    }

    /** Runs [body] with a minute's limit, so a lost signal fails the test instead of hanging the build. */
    private fun guarded(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(60_000) { body() } }

    private fun slot(property: PropertyId) = ValuePath.of(PathSegment.Property(property))

    /** Setup written as confirmed operations from another device (so a rebase can't unwind it), or as local commits. */
    private var confirmSetup = false
    private var nextSequence = 1L
    private val otherDevice = DeviceId.generate()

    private suspend fun SqliteHikiStore.setup(changes: List<Change>) {
        if (!confirmSetup) {
            commit(changes)
            return
        }
        val sequence = nextSequence++
        val operation = Operation(
            operationId = OperationId.generate(), deviceId = otherDevice, deviceSequence = sequence,
            createdAt = Instant.parse("2026-11-15T10:00:00Z"), changes = changes,
        )
        writer.rebase { applyAsFeed(operation, sequence, Instant.parse("2026-11-15T10:00:00Z")) }
    }

    private suspend fun schoolStore(): SqliteHikiStore {
        val store = openTestStore(directory)
        store.setup(
            listOf(
                Change.TypeCreate(assessment, "Assessment"),
                Change.TypeCreate(task, "Task"),
                Change.PropertyCreate(grade, assessment, "grade", ValueType.Number, position = FractionalIndex("a0")),
                Change.PropertyCreate(kind, assessment, "kind", ValueType.Select(listOf(written, oral)), position = FractionalIndex("a1")),
                Change.PropertyCreate(due, assessment, "due", ValueType.Date, mayBeEmpty = true, position = FractionalIndex("a2")),
                Change.PropertyCreate(note, task, "note", ValueType.Text, position = FractionalIndex("a0")),
                Change.PageCreate(host, null, FractionalIndex("a0"), "Physics"),
            ),
        )
        return store
    }

    private suspend fun SqliteHikiStore.assessmentPage(title: String, gradeValue: String, choice: SelectChoice = written, due: String? = null): PageId {
        val page = PageId.generate()
        setup(
            listOf(
                Change.PageCreate(page, host, FractionalIndex("a1"), title),
                Change.PageAddType(page, assessment),
                Change.ValueSet(page, slot(grade), PropertyValue.Number(gradeValue)),
                Change.ValueSet(page, slot(kind), PropertyValue.Select(choice.id)),
                Change.ValueSet(page, slot(this@DatabaseEngineTest.due), due?.let { PropertyValue.Date(it) } ?: PropertyValue.Empty),
            ),
        )
        return page
    }

    private fun view(query: String) = ViewConfig(
        name = "Table",
        query = StoredCode(query),
        columns = mapOf(gradeColumn.fieldKey to ColumnConfig(FractionalIndex("a0"), 110)),
    )

    private fun engine(store: SqliteHikiStore, followRenames: Boolean = true) = DatabaseEngine(store, scope, { today }, followRenames)

    private class Results(val channel: Channel<ViewResult>) {
        suspend fun next(): ViewResult = withTimeout(5_000) { channel.receive() }

        /** Nothing more arrives within a short while (after the engine has applied everything). */
        suspend fun assertQuiet(engine: DatabaseEngine) {
            engine.awaitApplied()
            delay(150)
            assertTrue(channel.tryReceive().isFailure, "no re-evaluation expected")
        }
    }

    private fun observe(engine: DatabaseEngine, request: ViewRequest): Results {
        val channel = Channel<ViewResult>(Channel.UNLIMITED)
        scope.launch { engine.observeView(request).collect { channel.send(it) } }
        return Results(channel)
    }

    private fun ViewResult.titles(): List<String> = rows.map { it.title }

    @Test
    fun computedValuesOfAPageAreLiveAndDraftsPreviewWithoutSaving() = guarded {
        // D5.4: a Task's computed `average` reads every Assessment's grade; `this.note` is read on the page itself.
        val store = schoolStore()
        val first = store.assessmentPage("Test 1", "2")
        store.assessmentPage("Test 2", "4")
        val average = PropertyId.generate()
        val chore = PageId.generate()
        store.commit(
            listOf(
                Change.PropertyCreate(average, task, "average", ValueType.Computed, position = FractionalIndex("a1")),
                Change.PropertySetFormula(average, StoredCode("val all = pages(Assessment).avg(it.grade)\nall + (if (this.note == \"x\") 10 else 0)")),
                Change.PageCreate(chore, null, FractionalIndex("a2"), "Chore"),
                Change.PageAddType(chore, task),
                Change.ValueSet(chore, slot(note), PropertyValue.Text("y")),
            ),
        )
        val engine = engine(store)
        val schema = engine.computedSchema()
        assertEquals(io.hiki.core.lang.LangType.Number, schema.resultType(average))
        val channel = Channel<Map<ValuePath, io.hiki.core.query.ComputedValue>>(Channel.UNLIMITED)
        scope.launch { engine.observeComputed(chore).collect { channel.send(it) } }
        suspend fun next() = withTimeout(5_000) { channel.receive() }.getValue(slot(average)).result
        assertEquals(io.hiki.core.databases.ComputedResult.Value(LangValue.Number(3.0)), next())
        // An Assessment's grade (read through pages(…)) and the page's own note both update it.
        store.commit(listOf(Change.ValueSet(first, slot(grade), PropertyValue.Number("4"), baseVersion = 0)))
        assertEquals(io.hiki.core.databases.ComputedResult.Value(LangValue.Number(4.0)), next())
        store.commit(listOf(Change.ValueSet(chore, slot(note), PropertyValue.Text("x"), baseVersion = 0)))
        assertEquals(io.hiki.core.databases.ComputedResult.Value(LangValue.Number(14.0)), next())
        // The popover's inputs.
        val trace = engine.traceComputed(io.hiki.core.lang.ItemRef(chore, ValuePath.ROOT, task), average)
        assertEquals(listOf("all"), trace.inputs.map { it.name })
        // A draft: evaluated on the page without saving.
        val preview = engine.previewFormula(io.hiki.core.query.FormulaPreviewRequest(task, average, "pages(Assessment).count()", all = true))
        assertEquals(io.hiki.core.databases.ComputedResult.Value(LangValue.Number(2.0)), preview.value)
        assertEquals(listOf("Chore"), preview.pages.map { it.title })
        assertEquals(StoredCode("val all = pages(Assessment).avg(it.grade)\nall + (if (this.note == \"x\") 10 else 0)"), store.loadTypeRegistry().property(average)!!.formula)
        // A view showing the computed column re-evaluates when an Assessment changes.
        val column = FieldRef.Property(task, listOf(average))
        val results = observe(engine, ViewRequest(null, host, ViewConfig("Table", query = StoredCode("pages(Task)"), columns = mapOf(column.fieldKey to ColumnConfig(FractionalIndex("a0"), 110)))))
        assertEquals(CellState.Computed(LangValue.Number(14.0)), results.next().rows.single().cells.getValue(column.fieldKey).values.single().state)
        store.commit(listOf(Change.ValueSet(first, slot(grade), PropertyValue.Number("6"), baseVersion = 0)))
        assertEquals(CellState.Computed(LangValue.Number(15.0)), results.next().rows.single().cells.getValue(column.fieldKey).values.single().state)
        engine.close()
        store.close()
    }

    /** G47: a live view whose computed column reads `children()` re-evaluates when a subpage is added or removed. */
    @Test
    fun aLiveViewWithAComputedColumnReadingChildrenFollowsTheSubpages() = guarded {
        val store = schoolStore()
        val subpages = PropertyId.generate()
        val chore = PageId.generate()
        store.commit(
            listOf(
                Change.PropertyCreate(subpages, task, "subpages", ValueType.Computed, position = FractionalIndex("a1")),
                Change.PropertySetFormula(subpages, StoredCode("children().count()")),
                Change.PageCreate(chore, null, FractionalIndex("a2"), "Chore"),
                Change.PageAddType(chore, task),
                Change.ValueSet(chore, slot(note), PropertyValue.Text("y")),
            ),
        )
        val engine = engine(store)
        val column = FieldRef.Property(task, listOf(subpages))
        val results = observe(engine, ViewRequest(null, host, ViewConfig("Table", query = StoredCode("pages(Task)"), columns = mapOf(column.fieldKey to ColumnConfig(FractionalIndex("a0"), 110)))))
        fun ViewResult.count() = rows.single().cells.getValue(column.fieldKey).values.single().state
        assertEquals(CellState.Computed(LangValue.Number(0.0)), results.next().count())
        val step = PageId.generate()
        store.commit(listOf(Change.PageCreate(step, chore, FractionalIndex("a0"), "Step 1")))
        assertEquals(CellState.Computed(LangValue.Number(1.0)), results.next().count())
        // A page elsewhere doesn't re-evaluate it.
        store.commit(listOf(Change.PageCreate(PageId.generate(), null, FractionalIndex("a3"), "Elsewhere")))
        results.assertQuiet(engine)
        store.commit(listOf(Change.PageDelete(step)))
        assertEquals(CellState.Computed(LangValue.Number(0.0)), results.next().count())
        engine.close()
        store.close()
    }

    /** `pages()` reads every page's tags from one load; `+` joins it with the subpages, each page once. */
    @Test
    fun aLiveViewOfSubpagesPlusEveryTaggedPageFollowsNewTags() = guarded {
        val store = schoolStore()
        store.assessmentPage("Test 1", "2")
        fun tagged(pageId: PageId, tag: String) = io.hiki.core.properties.planSetTags(pageId, listOf(tag), emptyList()) { io.hiki.core.model.ElementId.generate() }
        val note = PageId.generate()
        store.commit(listOf(Change.PageCreate(note, null, FractionalIndex("a5"), "Note")) + tagged(note, "physics"))
        val engine = engine(store)
        val results = observe(engine, ViewRequest(null, host, view("children() + pages().where(\"physics\" in it.tags())")))
        assertEquals(listOf("Note", "Test 1"), results.next().titles().sorted())
        val later = PageId.generate()
        store.commit(listOf(Change.PageCreate(later, null, FractionalIndex("a6"), "Later")))
        assertEquals(listOf("Note", "Test 1"), results.next().titles().sorted(), "a new page re-evaluates the view")
        store.commit(tagged(later, "Physics"))
        assertEquals(listOf("Later", "Note", "Test 1"), results.next().titles().sorted(), "its new tag is read")
        engine.close()
        store.close()
    }

    @Test
    fun aLiveViewFollowsEditsOfWhatItReadsAndIgnoresTheRest() = guarded {
        val store = schoolStore()
        val first = store.assessmentPage("Test 1", "2")
        store.assessmentPage("Test 2", "3")
        val chore = PageId.generate()
        store.commit(listOf(Change.PageCreate(chore, null, FractionalIndex("a2"), "Chore"), Change.PageAddType(chore, task)))
        val engine = engine(store)
        val results = observe(engine, ViewRequest(null, host, view("pages(Assessment).where(it.grade < 3).sort(it.grade)")))
        assertEquals(listOf("Test 1"), results.next().titles())

        store.commit(listOf(Change.ValueSet(first, slot(grade), PropertyValue.Number("2.5"), baseVersion = 0)))
        val edited = results.next()
        assertEquals(CellState.Present(LangValue.Number(2.5)), edited.rows.single().cells.getValue(gradeColumn.fieldKey).values.single().state)

        // A new page of the source type shows up (its values load into the index on the way).
        store.assessmentPage("Test 0", "1")
        assertEquals(listOf("Test 0", "Test 1"), results.next().titles())

        // Unrelated: a Task's value, an own property, another page's title, block text.
        store.commit(listOf(Change.ValueSet(chore, slot(note), PropertyValue.Text("x"))))
        store.commit(listOf(Change.ValueSet(first, ValuePath.of(PathSegment.Name("mine")), PropertyValue.Text("x"))))
        store.commit(listOf(Change.PageRename(chore, "Chores")))
        store.commit(listOf(Change.BlockCreate(BlockId.generate(), first, FractionalIndex("a0"), "typing")))
        results.assertQuiet(engine)

        // Trash: the page disappears from the view.
        store.commit(listOf(Change.PageDelete(first)))
        assertEquals(listOf("Test 0"), results.next().titles())
        engine.close()
        store.close()
    }

    @Test
    fun pulledOperationsUpdateTheViewThroughTheRebasedRows() = guarded {
        confirmSetup = true
        val store = schoolStore()
        val first = store.assessmentPage("Test 1", "2")
        val engine = engine(store)
        val results = observe(engine, ViewRequest(null, host, view("pages(Assessment).where(it.grade < 3)")))
        assertEquals(listOf("Test 1"), results.next().titles())
        val remote = Operation(
            operationId = OperationId.generate(), deviceId = otherDevice, deviceSequence = nextSequence, createdAt = Instant.parse("2026-11-15T10:00:00Z"),
            changes = listOf(Change.ValueSet(first, slot(grade), PropertyValue.Number("5"), baseVersion = 0)),
        )
        store.writer.rebase { applyAsFeed(remote, nextSequence++, Instant.parse("2026-11-15T10:00:00Z")) }
        assertEquals(emptyList(), results.next().titles())
        engine.close()
        store.close()
    }

    @Test
    fun todayRollsOverAtTheDevicesMidnight() = guarded {
        val store = schoolStore()
        store.assessmentPage("Due soon", "2", due = "2026-11-16")
        val engine = engine(store)
        val results = observe(engine, ViewRequest(null, host, view("pages(Assessment).where(it.due > today())")))
        assertEquals(listOf("Due soon"), results.next().titles())
        today = "2026-11-16"
        engine.refreshToday()
        assertEquals(emptyList(), results.next().titles())
        // A view that doesn't read today() stays quiet.
        val other = observe(engine, ViewRequest(null, host, view("pages(Assessment)")))
        assertEquals(1, other.next().rows.size)
        today = "2026-11-17"
        engine.refreshToday()
        other.assertQuiet(engine)
        engine.close()
        store.close()
    }

    @Test
    fun explainAndHoldersComeFromTheIndex() = guarded {
        val store = schoolStore()
        val high = store.assessmentPage("High", "5")
        val engine = engine(store)
        val request = ViewRequest(null, host, view("pages(Assessment).where(it.grade < 3)"), keepVisible = setOf(high))
        val explanation = assertNotNull(engine.explain(request, high))
        assertEquals("it.grade < 3", (explanation.reasons.single() as MismatchReason.ConditionFails).conditionText)
        val kept = engine.evaluate(request)
        assertEquals(false, kept.rows.single().matches)
        assertEquals(mapOf(assessment to emptySet<List<PropertyId>>()), engine.holders(listOf(assessment)))
        engine.close()
        store.close()
    }

    @Test
    fun newInAViewFillsTheQuerysValuesAndStaysVisibleUntilItMatches() = guarded {
        val store = schoolStore()
        val existing = store.assessmentPage("Test 1", "2")
        val engine = engine(store)
        val query = "pages(Assessment).where(it.kind == \"oral\" && it.grade > 3 && it.due == today())"
        val plan = engine.planNewInView(ViewRequest(null, host, view(query)), assessment)
        assertEquals(host, plan.parentId)
        assertEquals(listOf("it.grade > 3"), plan.unmatched.map { it.text })
        store.commit(plan.changes)
        engine.awaitApplied()
        val created = assertNotNull(store.stateView.page(plan.pageId))
        assertTrue(created.position > store.stateView.page(existing)!!.position, "after the host's last subpage")
        assertEquals(PropertyValue.Select(oral.id), store.stateView.value(plan.pageId, slot(kind))?.value)
        assertEquals(PropertyValue.Date(today), store.stateView.value(plan.pageId, slot(due))?.value)

        // Kept visible: grade is missing, so it is incomplete and fails `it.grade > 3`.
        val request = ViewRequest(null, host, view(query), keepVisible = setOf(plan.pageId))
        val results = observe(engine, request)
        val first = results.next().rows.single { it.pageId == plan.pageId }
        assertEquals(false, first.matches)
        assertEquals(listOf("Incomplete", "ConditionFails"), first.mismatch!!.reasons.map { it::class.simpleName })

        // A cell edit (D7) through the row's cell ref makes it match.
        val cell = first.cells.getValue(gradeColumn.fieldKey).values.single()
        store.commit(io.hiki.core.databases.planCellEdit(cell, PropertyValue.Number("5"), engine.registry(), engine.pageRows(plan.pageId)))
        val second = results.next().rows.single { it.pageId == plan.pageId }
        assertTrue(second.matches)
        assertNull(engine.explain(request, plan.pageId))
        engine.close()
        store.close()
    }

    @Test
    fun aRenamePulledOverAPendingQueryEditRewritesItsOldNames() = guarded {
        confirmSetup = true
        val store = schoolStore()
        store.assessmentPage("Test 1", "2")
        val blockId = BlockId.generate()
        val slotId = ViewSlotId.generate()
        val registry = store.loadTypeRegistry()
        store.setup(listOf(newDatabaseBlock(blockId, host, FractionalIndex("a0"), listOf(assessment), registry, slotId)))
        val engine = engine(store)
        // Pending here: a query naming grade. Meanwhile another device renamed grade to score.
        val query = StoredCode("pages(Assessment).where(it.grade < 3)")
        store.commit(listOf(Change.DatabaseSet(blockId, DatabaseField.View(slotId, ViewField.Query), fieldValue(StoredCode.serializer(), query))))
        val remote = Operation(
            operationId = OperationId.generate(), deviceId = otherDevice, deviceSequence = nextSequence, createdAt = Instant.parse("2026-11-15T10:00:00Z"),
            changes = listOf(Change.PropertyRename(grade, "score")),
        )
        store.writer.rebase { applyAsFeed(remote, nextSequence++, Instant.parse("2026-11-15T10:00:00Z")) }
        engine.awaitApplied()
        engine.awaitApplied()
        val config = assertNotNull(parseDatabaseBlock(store.stateView.block(blockId)!!.text))
        val stored = (config.views.getValue(slotId) as io.hiki.core.databases.ViewSlot.Local).view.query.text
        assertEquals("pages(Assessment).where(it.score < 3)", stored)
        engine.close()
        store.close()
    }

    @Test
    fun aReplacingFeedRebuildsTheIndex() = guarded {
        confirmSetup = true
        val store = schoolStore()
        store.assessmentPage("Test 1", "2")
        val engine = engine(store)
        val results = observe(engine, ViewRequest(null, host, view("pages(Assessment)")))
        assertEquals(1, results.next().rows.size)
        // A whole-state feed with nothing staged (A18 `replace`): the confirmed state becomes empty.
        store.writer.rebase { applyStagedFeed(replace = true) }
        val after = results.next()
        assertTrue(after.rows.isEmpty(), "the (empty) feed replaced everything")
        engine.close()
        store.close()
    }
}
