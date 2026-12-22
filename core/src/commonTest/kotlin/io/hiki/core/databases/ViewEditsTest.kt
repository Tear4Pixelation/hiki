package io.hiki.core.databases

import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.queryShape
import io.hiki.core.lang.LangFixture.assessment
import io.hiki.core.lang.LangFixture.book
import io.hiki.core.lang.LangFixture.task
import io.hiki.core.model.ElementId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.Change
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.applyOrFail
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.ReservedProperties
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.tagsOf
import io.hiki.core.query.CellState
import io.hiki.core.query.MismatchReason
import io.hiki.core.query.QueryIndex
import io.hiki.core.query.ViewEvaluator
import io.hiki.core.query.ViewFixture
import io.hiki.core.query.ViewRequest
import io.hiki.core.query.ViewResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D7: "+ New" plans, cell edits and board drags, applied to a real state and read back through the view. */
class ViewEditsTest {
    private val fixtures = OperationFixtures()
    private val today = "2026-11-15"
    private val position = FractionalIndex.between(null, null)
    private var nextElement = 9000
    private val newElementId = { ElementId(LangFixture.uuid(nextElement++)) }

    /** The fixture's schema with Task.note and Book.status allowed empty and Book.status defaulting to "open". */
    private val properties: List<PropertyDefinition> = LangFixture.properties.map { property ->
        when (property.id) {
            LangFixture.taskNote -> property.copy(mayBeEmpty = true)
            LangFixture.status -> property.copy(defaultValue = PropertyValue.Select(LangFixture.open.id))
            else -> property
        }
    }
    private val registry = TypeRegistry(LangFixture.types, properties)
    private val physics = PageId(LangFixture.uuid(7001))
    private val bare = PageId(LangFixture.uuid(7002))

    private fun slot(first: io.hiki.core.model.PropertyId, second: io.hiki.core.model.PropertyId? = null) =
        ValuePath(listOfNotNull(first, second).map { registry.property(it)!!.slotSegment })

    private suspend fun world(): InMemoryStateView {
        val state = InMemoryStateView()
        LangFixture.types.forEach(state::put)
        properties.forEach(state::put)
        state.put(Page(physics, null, position, "Physics"))
        state.put(TypeMembership(physics, LangFixture.subject, position = position))
        state.put(PropertyValueRow(physics, slot(LangFixture.subjectTag), PropertyValue.Text("physics")))
        state.put(PropertyValueRow(physics, slot(LangFixture.writtenWeight), PropertyValue.Number("0.6")))
        state.put(PropertyValueRow(physics, slot(LangFixture.subjectName), PropertyValue.Text("Physics")))
        state.put(Page(bare, null, FractionalIndex.between(position, null), "Notes"))
        state.put(Page(descriptionPageIdOf(book), null, position, "", descriptionOf = book))
        return state
    }

    private fun index(state: InMemoryStateView): QueryIndex {
        val snapshot = state.snapshot()
        val index = QueryIndex(snapshot.types.values, snapshot.properties.values, snapshot.pages.values, snapshot.memberships.values, today, snapshot.previews.values)
        for (type in snapshot.types.values) {
            val holding = snapshot.memberships.values.filter { it.typeId == type.id && !it.deleted }.map { it.pageId } +
                snapshot.values.values.filter { (it.value as? PropertyValue.Instance)?.typeId == type.id && !it.deleted }.map { it.pageId }
            val pageIds = holding.distinct()
            index.loadType(type.id, pageIds, snapshot.values.values.filter { it.pageId in pageIds })
        }
        return index
    }

    private fun request(host: PageId, query: String, keep: Set<PageId> = emptySet(), configure: ViewConfig.() -> ViewConfig = { this }) =
        ViewRequest(null, host, ViewFixture.view(query, configure = configure), keepVisible = keep)

    /** Plans "+ New" for [query] on [host], applies it, and returns the plan, the state and the view with the page kept. */
    private suspend fun newPage(
        query: String,
        typeId: TypeId,
        host: PageId = physics,
        presets: Map<FieldRef, PropertyValue> = emptyMap(),
        configure: ViewConfig.() -> ViewConfig = { this },
    ): Triple<NewPagePlan, InMemoryStateView, ViewResult> {
        val state = world()
        val evaluator = ViewEvaluator()
        val program = assertNotNull(evaluator.check(index(state), request(host, query, configure = configure))?.program, query)
        val hostPage = assertNotNull(state.page(host))
        val newId = PageId(LangFixture.uuid(8000 + nextElement++))
        val plan = planNewInView(program, typeId, hostPage, state.valuesOfPage(host), registry, today, newId, position, presets, newElementId = newElementId)
        state.applyOrFail(fixtures.operation(plan.changes))
        val result = evaluator.evaluate(index(state), request(host, query, setOf(newId), configure))
        return Triple(plan, state, result)
    }

    private fun NewPagePlan.values(): Map<ValuePath, PropertyValue> =
        changes.filterIsInstance<Change.ValueSet>().filter { it.pageId == pageId }.associate { it.path to it.value }

    @Test
    fun equalityValuesThisPageAndTagsAreFilledAndTheRestIsReported() = runTest {
        val query = "pages(Assessment).where(\"school\" in it.tags() && this.subjectTag in it.tags() && it.kind == \"written\" && it.grade > 2)"
        val (plan, state, result) = newPage(query, assessment)
        assertEquals(physics, plan.parentId)
        assertEquals(listOf("\"school\" in it.tags()", "this.subjectTag in it.tags()", "it.kind == \"written\""), plan.filled.map { it.text })
        assertEquals(listOf("it.grade > 2"), plan.unmatched.map { it.text })
        assertEquals(PropertyValue.Select(LangFixture.written.id), plan.values()[slot(LangFixture.kind)])
        assertEquals(listOf("school", "physics"), tagsOf(io.hiki.core.properties.PageValueTree(plan.pageId, state.valuesOfPage(plan.pageId))))
        assertEquals(physics, state.page(plan.pageId)!!.parentId)
        // Kept visible: grade and test are required and missing, so it doesn't match yet.
        val row = result.rows.single { it.pageId == plan.pageId }
        assertEquals(false, row.matches)
        assertIs<MismatchReason.Incomplete>(row.mismatch!!.reasons.first())
    }

    @Test
    fun todayCheckboxesTextsAndExplicitEmptiesGiveAMatchingPage() = runTest {
        val query = "pages(Task).where(it.due == today() && it.done == false && it.owner == \"Mara\" && it.note == null)"
        val (plan, _, result) = newPage(query, task)
        assertEquals(4, plan.filled.size)
        assertEquals(emptyList(), plan.unmatched)
        val values = plan.values()
        assertEquals(PropertyValue.Date(today), values[slot(LangFixture.taskDue)])
        assertEquals(PropertyValue.Checkbox(false), values[slot(LangFixture.taskDone)])
        assertEquals(PropertyValue.Empty, values[slot(LangFixture.taskNote)])
        assertTrue(PropertyValue.Text("Mara") in values.values)
        val row = result.rows.single { it.pageId == plan.pageId }
        assertTrue(row.matches, "the new page matches: $row")
    }

    @Test
    fun otherConditionsAddTheFilteredPropertyEmptyWhereAllowed() = runTest {
        val (plan, _, _) = newPage("pages(Task).where(it.note != \"x\" && it.due > today())", task)
        assertEquals(PropertyValue.Empty, plan.values()[slot(LangFixture.taskNote)])
        assertEquals(null, plan.values()[slot(LangFixture.taskDue)], "due may not be empty: left missing")
        assertEquals(2, plan.unmatched.size)
    }

    @Test
    fun aTitleEqualityNamesThePageAndAGroupSubpropertyGetsItsHeader() = runTest {
        val (plan, state, _) = newPage("pages(Book).where(it.title() == \"Dune\" && it.ka.num == 3)", book)
        assertEquals("Dune", state.page(plan.pageId)!!.title)
        assertEquals(PropertyValue.Number("3"), plan.values()[slot(LangFixture.ka, LangFixture.num)])
        assertEquals(PropertyValue.Group, state.value(plan.pageId, slot(LangFixture.ka))?.value)
        assertEquals(PropertyValue.Select(LangFixture.open.id), plan.values()[slot(LangFixture.status)], "the type's default stays")
    }

    @Test
    fun aBoardColumnPresetWinsOverDefaultsAndConditions() = runTest {
        val board: ViewConfig.() -> ViewConfig = { copy(kind = ViewKind.Board) }
        val status = FieldRef.Property(book, listOf(LangFixture.status))
        val (done, _, result) = newPage("pages(Book).where(it.status == \"open\").group(it.status)", book, presets = mapOf(status to PropertyValue.Select(LangFixture.done.id)), configure = board)
        assertEquals(PropertyValue.Select(LangFixture.done.id), done.values()[slot(LangFixture.status)])
        assertEquals(listOf(book), newPageTypes(result, registry))
        // "No value" of a required select: no value at all, not even the default.
        val (none, _, _) = newPage("pages(Book).group(it.status)", book, presets = mapOf(status to PropertyValue.Empty), configure = board)
        assertNull(none.values()[slot(LangFixture.status)])
    }

    @Test
    fun aTypeDescriptionHostCreatesATopLevelPage() = runTest {
        val (plan, state, _) = newPage("pages(Book)", book, host = descriptionPageIdOf(book))
        assertNull(plan.parentId)
        assertNull(state.page(plan.pageId)!!.parentId)
    }

    @Test
    fun textOnlyPartsUnboundThisAndOtherTypesFieldsAreUnmatched() = runTest {
        val (textOnly, _, _) = newPage("pages(Assessment).where(it.grade == 2 && it.grade + 1 > 2)", assessment)
        assertEquals(listOf("it.grade == 2"), textOnly.filled.map { it.text })
        assertEquals(listOf("it.grade + 1 > 2"), textOnly.unmatched.map { it.text })
        assertEquals(PropertyValue.Number("2"), textOnly.values()[slot(LangFixture.grade)])

        val (unbound, _, _) = newPage("pages(Assessment).where(this.subjectTag in it.tags())", assessment, host = bare)
        assertEquals(1, unbound.unmatched.size)
        assertEquals(emptyList(), unbound.changes.filterIsInstance<Change.ValueSet>().filter { ReservedProperties.TAGS_PATH.isPrefixOf(it.path) })

        val (other, _, result) = newPage("pages(Book, Task).where(it.Task.done == true)", book)
        assertEquals(1, other.unmatched.size)
        assertEquals(listOf(book, task), newPageTypes(result, registry))
    }

    @Test
    fun conditionsOfATextOnlyChainReadAsBuilderConditions() = runTest {
        val state = world()
        val program = assertNotNull(ViewEvaluator().check(index(state), request(physics, "pages(Assessment).where(it.grade >= 2 || it.grade == 1 && it.kind == \"oral\")"))?.program)
        val shape = program.queryShape()
        assertEquals(1, shape.conjuncts.size)
        assertNull(conditionOf(program, shape.conjuncts.single(), registry, setOf(assessment)))
        val simple = assertNotNull(ViewEvaluator().check(index(state), request(physics, "val x = 1\npages(Assessment).where(it.grade == 3 && it.kind != \"oral\")"))?.program)
        val conditions = simple.queryShape().conjuncts.map { conditionOf(simple, it, registry, setOf(assessment)) }
        assertEquals(ConditionOp.Is, conditions[0]!!.op)
        assertEquals(ConditionOp.IsNot, conditions[1]!!.op)
    }

    @Test
    fun propertyValuesConvertToTheTargetKind() {
        assertEquals(PropertyValue.Number("2.5"), propertyValueOf(LangValue.Number(2.5), io.hiki.core.model.ValueType.Number))
        assertEquals(PropertyValue.DateTime("2026-11-15T00:00:00Z"), propertyValueOf(LangValue.Date("2026-11-15"), io.hiki.core.model.ValueType.DateTime))
        assertEquals(PropertyValue.Date("2026-11-15"), propertyValueOf(LangValue.DateTime("2026-11-15T10:00:00Z"), io.hiki.core.model.ValueType.Date))
        val select = registry.property(LangFixture.kind)!!.valueType
        assertEquals(PropertyValue.Select(LangFixture.oral.id), propertyValueOf(LangValue.Text("oral"), select))
        assertNull(propertyValueOf(LangValue.Text("Oral"), select))
        // G21: a tag from a text, as the tags line stores it; a blank one doesn't fit.
        assertEquals(PropertyValue.Tag("physics"), propertyValueOf(LangValue.Text(" #physics"), io.hiki.core.model.ValueType.Tag))
        assertNull(propertyValueOf(LangValue.Text("  "), io.hiki.core.model.ValueType.Tag))
        assertNull(propertyValueOf(LangValue.Text("3"), io.hiki.core.model.ValueType.Number))
    }

    @Test
    fun cellEditsSetClearToEmptyOrMissingAndSkipUnstoredCells() = runTest {
        val state = world()
        val taskPage = PageId(LangFixture.uuid(7100))
        state.applyOrFail(fixtures.operation(planNewPageOfTypesForTest(taskPage, task)))
        state.applyOrFail(fixtures.operation(Change.ValueSet(taskPage, slot(LangFixture.taskNote), PropertyValue.Text("n")), Change.ValueSet(taskPage, slot(LangFixture.taskDue), PropertyValue.Date(today))))
        val rows = state.valuesOfPage(taskPage)
        fun cell(property: io.hiki.core.model.PropertyId) =
            io.hiki.core.query.CellValue(io.hiki.core.query.ValueRef(taskPage, slot(property)), null, null, CellState.Empty, property)

        val set = planCellEdit(cell(LangFixture.taskNote), PropertyValue.Text("m"), registry, rows)
        assertEquals(listOf(Change.ValueSet(taskPage, slot(LangFixture.taskNote), PropertyValue.Text("m"), baseVersion = rows.single { it.path == slot(LangFixture.taskNote) }.version)), set)
        assertEquals(emptyList(), planCellEdit(cell(LangFixture.taskNote), PropertyValue.Text("n"), registry, rows), "no change")
        val cleared = planCellEdit(cell(LangFixture.taskNote), null, registry, rows)
        assertEquals(PropertyValue.Empty, (cleared.single() as Change.ValueSet).value)
        val missing = planCellEdit(cell(LangFixture.taskDue), null, registry, rows)
        assertIs<Change.ValueDelete>(missing.single())
        state.applyOrFail(fixtures.operation(missing))
        assertEquals(true, state.value(taskPage, slot(LangFixture.taskDue))!!.deleted)
        val title = io.hiki.core.query.CellValue(null, null, null, CellState.Empty)
        assertEquals(emptyList(), planCellEdit(title, PropertyValue.Text("x"), registry, rows))
    }

    @Test
    fun boardDragsMoveRefuseEmptyRequiredValuesAndIgnoreTheirOwnColumn() = runTest {
        val state = world()
        val bookPage = PageId(LangFixture.uuid(7200))
        state.applyOrFail(fixtures.operation(planNewPageOfTypesForTest(bookPage, book)))
        val rows = state.valuesOfPage(bookPage)
        val move = assertIs<BoardMove.Move>(planBoardMove(bookPage, LangFixture.status, LangFixture.done.id, registry, rows))
        state.applyOrFail(fixtures.operation(move.changes))
        assertEquals(PropertyValue.Select(LangFixture.done.id), state.value(bookPage, slot(LangFixture.status))!!.value)
        assertEquals(BoardMove.Unchanged, planBoardMove(bookPage, LangFixture.status, LangFixture.done.id, registry, state.valuesOfPage(bookPage)))
        assertEquals(BoardMove.Refused("status"), planBoardMove(bookPage, LangFixture.status, null, registry, state.valuesOfPage(bookPage)))
        val optional = TypeRegistry(LangFixture.types, properties.map { if (it.id == LangFixture.status) it.copy(mayBeEmpty = true) else it })
        val empty = assertIs<BoardMove.Move>(planBoardMove(bookPage, LangFixture.status, null, optional, state.valuesOfPage(bookPage)))
        assertEquals(PropertyValue.Empty, (empty.changes.single() as Change.ValueSet).value)
    }

    private suspend fun planNewPageOfTypesForTest(pageId: PageId, typeId: TypeId): List<Change> =
        io.hiki.core.properties.planNewPageOfTypes(Change.PageCreate(pageId, null, position, "P"), listOf(typeId), registry)
}
