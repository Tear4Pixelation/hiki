package io.hiki.core.query

import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.RowMode
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.fieldKey
import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangFixture.assessment
import io.hiki.core.lang.LangFixture.book
import io.hiki.core.lang.LangFixture.oral
import io.hiki.core.lang.LangFixture.written
import io.hiki.core.lang.LangValue
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.operations.rowKey
import io.hiki.core.query.ViewFixture.Companion.property
import io.hiki.core.query.ViewFixture.Companion.view
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Views over the index (D4.3): rows, cells, groups, boards, completeness, `this`, kept rows and dependencies. */
class ViewEvaluationTest {
    private val evaluator = ViewEvaluator()
    private val grade = property(assessment, LangFixture.grade)
    private val kind = property(assessment, LangFixture.kind)

    private fun school(): Pair<ViewFixture, Map<String, io.hiki.core.model.PageId>> {
        val fixture = ViewFixture()
        val host = fixture.page("Physics", listOf(LangFixture.subject), tags = listOf("school"))
        fixture.set(host, fixture.slot(LangFixture.writtenWeight), PropertyValue.Number("0.6"))
        fixture.set(host, fixture.slot(LangFixture.subjectTag), PropertyValue.Text("physics"))
        fixture.set(host, fixture.slot(LangFixture.subjectName), PropertyValue.Text("Physics"))
        val pages = mapOf(
            "host" to host,
            "test1" to fixture.assessment("Test 1", 2.0, written, listOf("school", "physics")),
            "test2" to fixture.assessment("Test 2", 3.0, written, listOf("school", "physics")),
            "oral1" to fixture.assessment("Oral 1", 1.0, oral, listOf("school", "physics")),
            "maths" to fixture.assessment("Test 3", 4.0, written, listOf("school", "maths")),
            "noGrade" to fixture.assessment("Homework", null, oral, listOf("school", "physics")),
            "trashed" to fixture.assessment("Old", 5.0, written, listOf("school", "physics")).also { id ->
                fixture.pages[id] = fixture.pages.getValue(id).copy(deleted = true)
            },
        )
        return fixture to pages
    }

    private fun request(fixture: ViewFixture, host: io.hiki.core.model.PageId, query: String, vararg columns: FieldRef, configure: io.hiki.core.databases.ViewConfig.() -> io.hiki.core.databases.ViewConfig = { this }) =
        ViewRequest(null, host, view(query, *columns, configure = configure))

    @Test
    fun rowsAreTheMatchingCompleteItemsInSortOrderWithTheirCells() {
        val (fixture, pages) = school()
        val index = fixture.index()
        val result = evaluator.evaluate(index, request(fixture, pages.getValue("host"), "pages(Assessment).where(\"physics\" in it.tags()).sort(desc(it.grade))", grade, kind))
        assertEquals(ViewStatus.Ready, result.status)
        assertEquals(listOf("Test 2", "Test 1", "Oral 1"), result.rows.map { it.title })
        assertEquals(listOf(HiddenPage(pages.getValue("noGrade"), "Homework")), result.hiddenIncomplete, "incomplete pages are hidden and named")
        val first = result.rows.first()
        val gradeCell = first.cells.getValue(grade.fieldKey).values.single()
        assertEquals(CellState.Present(LangValue.Number(3.0)), gradeCell.state)
        assertEquals(ValueRef(pages.getValue("test2"), fixture.slot(LangFixture.grade)), gradeCell.ref)
        assertEquals(CellState.Present(LangValue.Choice(written.id, "written")), first.cells.getValue(kind.fieldKey).values.single().state)
        assertEquals(listOf("title", grade.fieldKey, kind.fieldKey), result.columns.map { it.key })
        assertEquals(true, result.columns[1].descending, "the sorted column is marked")
        assertFalse(result.textOnly)
        assertNotNull(result.builder)
    }

    @Test
    fun showIncompleteAddsIncompleteRowsWithTheirIssues() {
        val (fixture, pages) = school()
        val result = evaluator.evaluate(fixture.index(), request(fixture, pages.getValue("host"), "pages(Assessment).where(\"physics\" in it.tags())", grade) { copy(showIncomplete = true) })
        val homework = result.rows.single { it.pageId == pages.getValue("noGrade") }
        assertEquals(LangFixture.grade, homework.issues.single().propertyId)
        assertEquals(CellState.Missing, homework.cells.getValue(grade.fieldKey).values.single().state)
        assertTrue(result.hiddenIncomplete.isEmpty())
    }

    @Test
    fun trashedAndDescriptionPagesNeverShow() {
        val (fixture, pages) = school()
        fixture.page("Assessment description", listOf(assessment), descriptionOf = assessment)
        val result = evaluator.evaluate(fixture.index(), request(fixture, pages.getValue("host"), "pages(Assessment)") { copy(showIncomplete = true) })
        val titles = result.rows.map { it.title }
        assertFalse("Old" in titles)
        assertFalse("Assessment description" in titles)
        assertEquals(5, titles.size)
    }

    @Test
    fun thisReadsTheHostAndAnUnboundThisMatchesNothing() {
        val (fixture, pages) = school()
        val index = fixture.index()
        val bound = evaluator.evaluate(index, request(fixture, pages.getValue("host"), "pages(Assessment).where(this.subjectTag in it.tags())"))
        assertEquals(setOf("Test 1", "Test 2", "Oral 1"), bound.rows.map { it.title }.toSet())
        val inbox = fixture.page("Inbox")
        val unbound = evaluator.evaluate(fixture.index(), request(fixture, inbox, "pages(Assessment).where(this.subjectTag in it.tags())"))
        assertTrue(unbound.rows.isEmpty())
        assertEquals(listOf("subjectTag"), unbound.unboundThis)
        assertTrue(unbound.warnings.isNotEmpty())
    }

    @Test
    fun statusesForEmptyBrokenAndTextOnlyQueries() {
        val (fixture, pages) = school()
        val index = fixture.index()
        assertEquals(ViewStatus.NoSource, evaluator.evaluate(index, request(fixture, pages.getValue("host"), "")).status)
        assertIs<ViewStatus.QueryError>(evaluator.evaluate(index, request(fixture, pages.getValue("host"), "pages(Assessment).where(it.nope == 1)")).status)
        val textOnly = evaluator.evaluate(index, request(fixture, pages.getValue("host"), "pages(Assessment).where(it.grade > 2 || it.kind == \"oral\")"))
        assertTrue(textOnly.textOnly)
        assertEquals(setOf("Test 2", "Oral 1", "Test 3"), textOnly.rows.map { it.title }.toSet(), "text-only queries run fully (G7)")
    }

    @Test
    fun conditionsHoldPerItemAndPerPageCellsShowEveryMatchingItem() {
        val fixture = ViewFixture()
        val host = fixture.page("Host")
        val novel = fixture.book("Novel", "2026-12-24", LangFixture.open, review = "2026-12-01")
        fixture.deadline(novel, LangFixture.review, "2026-12-01", "Mara")
        val deadlinePage = fixture.page("Ship", listOf(LangFixture.deadline))
        fixture.set(deadlinePage, fixture.slot(LangFixture.deadlineDue), PropertyValue.Date("2026-11-20"))
        fixture.set(deadlinePage, fixture.slot(LangFixture.deadlineOwner), PropertyValue.Text("Jo"))
        val due = property(LangFixture.deadline, LangFixture.deadlineDue)
        val index = fixture.index()
        val all = evaluator.evaluate(index, request(fixture, host, "pages(Deadline)", due))
        assertEquals(listOf("Novel", "Ship").sorted(), all.rows.map { it.title }.sorted(), "instances are items of their type (G8)")
        val novelRow = all.rows.single { it.title == "Novel" }
        assertEquals("2026-12-01", (novelRow.cells.getValue(due.fieldKey).values.single().state as CellState.Present).value.let { (it as LangValue.Date).value })
        assertNotNull(novelRow.cells.getValue(due.fieldKey).values.single().ref)
        // Per item: Mara's deadline is late, Jo's is early; no item has both.
        val mixed = evaluator.evaluate(index, request(fixture, host, "pages(Deadline).where(it.owner == \"Jo\" && it.due > date(\"2026-11-25\"))", due))
        assertTrue(mixed.rows.isEmpty(), "the whole conjunction holds on one item (proposed 10)")
        // Per instance: the page row (not an item itself) holds the instance row.
        val perInstance = evaluator.evaluate(index, request(fixture, host, "pages(Deadline)", due) { copy(rowMode = RowMode.PerInstance) })
        val nested = perInstance.rows.single { it.title == "Novel" }
        assertNull(nested.item)
        assertEquals("review", nested.instanceRows.single().instanceLabel)
        assertEquals(1, nested.instanceRows.single().cells.getValue(due.fieldKey).values.size)
    }

    @Test
    fun severalValuesInOneCellAreLabelledByTheirHolder() {
        val fixture = ViewFixture()
        val host = fixture.page("Host")
        val both = fixture.page("Both", listOf(LangFixture.deadline))
        fixture.set(both, fixture.slot(LangFixture.deadlineDue), PropertyValue.Date("2026-11-20"))
        fixture.set(both, fixture.slot(LangFixture.deadlineOwner), PropertyValue.Text("Jo"))
        fixture.memberships += io.hiki.core.model.TypeMembership(both, book, position = io.hiki.core.ordering.FractionalIndex("a5"))
        fixture.deadline(both, LangFixture.review, "2026-12-01", "Mara")
        val due = property(LangFixture.deadline, LangFixture.deadlineDue)
        val result = evaluator.evaluate(fixture.index(), request(fixture, host, "pages(Deadline)", due) { copy(showIncomplete = true) })
        val values = result.rows.single().cells.getValue(due.fieldKey).values
        assertEquals(listOf("page", "review"), values.map { it.label })
    }

    @Test
    fun groupsOrderByChoiceThenNoValueAndCarryTheirRows() {
        val (fixture, pages) = school()
        val noKind = fixture.assessment("Draft", 2.5, null, listOf("physics"))
        LangFixture.registry.property(LangFixture.kind)
        val result = evaluator.evaluate(
            fixture.index(),
            request(fixture, pages.getValue("host"), "pages(Assessment).group(it.kind)", grade) { copy(showIncomplete = true) },
        )
        assertTrue(result.grouped)
        assertEquals(listOf("written", "oral", "No value"), result.groups.map { it.label })
        assertTrue(result.groups.last().isNoValue)
        assertEquals(listOf(noKind), result.groups.last().rows.map { it.pageId })
        assertEquals(result.groups.flatMap { it.rows }, result.rows)
        assertEquals(listOf(0, 1, 2), result.groups.map { group -> group.rows.map { it.groupIndex }.distinct().single() })
    }

    @Test
    fun tagGroupsPutARowInEachOfItsTagsAlphabetically() {
        val (fixture, pages) = school()
        val result = evaluator.evaluate(fixture.index(), request(fixture, pages.getValue("host"), "pages(Assessment).group(it.tags())"))
        assertEquals(listOf("maths", "physics", "school"), result.groups.map { it.label })
        assertEquals(4, result.groups.single { it.label == "school" }.count)
    }

    @Test
    fun matchingPageGroupsArePagesByTitleWithTheFallbackLast() {
        val (fixture, pages) = school()
        val maths = fixture.page("Maths", listOf(LangFixture.subject))
        fixture.set(maths, fixture.slot(LangFixture.writtenWeight), PropertyValue.Number("0.5"))
        fixture.set(maths, fixture.slot(LangFixture.subjectTag), PropertyValue.Text("maths"))
        fixture.set(maths, fixture.slot(LangFixture.subjectName), PropertyValue.Text("Maths"))
        fixture.assessment("Loose", 3.0, written, listOf("school"))
        val result = evaluator.evaluate(
            fixture.index(),
            request(fixture, pages.getValue("host"), "pages(Assessment).group(pages(Subject).filter(s -> s.subjectTag in it.tags()) ?: \"No subject\")"),
        )
        assertEquals(listOf("Maths", "Physics", "No subject"), result.groups.map { it.label })
        assertEquals(maths, result.groups.first().page)
        assertTrue(result.groups.last().isNoValue)
        // Group headers show the group page's preview properties (proposed 28); Subject previews nothing here.
        assertTrue(result.groups.first().headerValues.isEmpty())
    }

    @Test
    fun aBoardHasEveryChoiceAsAColumnAndOnlyPagesOfTheGroupingType() {
        val fixture = ViewFixture()
        val host = fixture.page("Host")
        fixture.book("Novel", "2026-12-24", LangFixture.open)
        fixture.deadline(fixture.page("Holder", listOf(LangFixture.task)), LangFixture.review, "2026-12-01", "x")
        val result = evaluator.evaluate(fixture.index(), request(fixture, host, "pages(Book).group(it.status)") { copy(kind = ViewKind.Board) })
        // status may not be empty: no "No value" column while no card lacks it (proposal 62, 2026-11-25).
        assertEquals(listOf("open", "done"), result.groups.map { it.label })
        assertEquals(listOf(1, 0), result.groups.map { it.count })
        assertEquals(LangFixture.status, result.boardProperty)
        val noSelect = evaluator.evaluate(fixture.index(), request(fixture, host, "pages(Book)") { copy(kind = ViewKind.Board) })
        assertTrue(noSelect.boardNeedsSelect)
    }

    @Test
    fun keptRowsStayWithTheReasonTheyNoLongerMatch() {
        val (fixture, pages) = school()
        val maths = pages.getValue("maths")
        val request = request(fixture, pages.getValue("host"), "pages(Assessment).where(\"physics\" in it.tags() && it.grade < 3)", grade)
            .copy(keepVisible = setOf(maths, pages.getValue("noGrade"), pages.getValue("trashed"), pages.getValue("host")))
        val result = evaluator.evaluate(fixture.index(), request)
        val mathsRow = result.rows.single { it.pageId == maths }
        assertFalse(mathsRow.matches)
        val reasons = mathsRow.mismatch!!.reasons.map { (it as MismatchReason.ConditionFails).conditionText }
        assertEquals(listOf("\"physics\" in it.tags()", "it.grade < 3"), reasons)
        val failing = mathsRow.mismatch!!.reasons.first() as MismatchReason.ConditionFails
        assertNotNull(failing.condition, "the builder's condition comes along")
        assertIs<MismatchReason.Incomplete>(result.rows.single { it.pageId == pages.getValue("noGrade") }.mismatch!!.reasons.first())
        assertEquals(listOf(MismatchReason.Trashed), result.rows.single { it.pageId == pages.getValue("trashed") }.mismatch!!.reasons)
        assertEquals(listOf(MismatchReason.NotInSource), result.rows.single { it.pageId == pages.getValue("host") }.mismatch!!.reasons)
        assertTrue(result.hiddenIncomplete.none { it.pageId == pages.getValue("noGrade") }, "a kept page isn't counted as hidden")
        assertEquals(listOf(true, true), result.rows.filter { it.matches }.map { it.matches })
        // explain() gives the same for one page, and nothing for a page that matches.
        assertEquals(mathsRow.mismatch, evaluator.explain(fixture.index(), request, maths))
        assertNull(evaluator.explain(fixture.index(), request, pages.getValue("test1")))
    }

    @Test
    fun keptRowsGoIntoTheGroupTheirKeyGivesNow() {
        val (fixture, pages) = school()
        val request = request(fixture, pages.getValue("host"), "pages(Assessment).where(it.grade < 3).group(it.kind)")
            .copy(keepVisible = setOf(pages.getValue("test2")))
        val result = evaluator.evaluate(fixture.index(), request)
        val written = result.groups.single { it.label == "written" }
        assertEquals(listOf(true, false), written.rows.map { it.matches })
    }

    @Test
    fun everyPageViewLoadsAllValuesAndFollowsNewPages() {
        val (fixture, pages) = school()
        fixture.page("Notes", tags = listOf("physics"))
        val index = fixture.index()
        val request = request(fixture, pages.getValue("host"), "pages().where(\"physics\" in it.tags())")
        val requirements = evaluator.requirements(index, request)
        assertTrue(requirements.allPages, "pages() needs every page's tags")
        index.loadAllValues(fixture.values)
        val result = evaluator.evaluate(index, request)
        assertEquals(setOf("Test 1", "Test 2", "Oral 1", "Homework", "Notes"), result.rows.map { it.title }.toSet(), "pages without a type too")
        val later = fixture.page("Later", tags = listOf("physics"))
        val created = listOf(fixture.pages.getValue(later)) + fixture.values.filter { it.pageId == later }
        val delta = index.apply(created.map { RowState(it.rowKey, it) })
        assertTrue(result.dependencies.affectedBy(delta, index.registry), "a new page")
        assertTrue("Later" in evaluator.evaluate(index, request).rows.map { it.title }, "its tags are kept though it was created after the load")
    }

    @Test
    fun dependenciesIgnoreUnrelatedEditsAndCatchRelatedOnes() {
        val (fixture, pages) = school()
        val taskPage = fixture.page("Chore", listOf(LangFixture.task))
        val index = fixture.index()
        val result = evaluator.evaluate(index, request(fixture, pages.getValue("host"), "pages(Assessment).where(\"physics\" in it.tags())", grade))
        val dependencies = result.dependencies
        fun affected(row: io.hiki.core.model.Row): Boolean = dependencies.affectedBy(index.apply(listOf(RowState(row.rowKey, row))), index.registry)
        val test1 = pages.getValue("test1")
        val gradeRow = fixture.values.first { it.pageId == test1 && it.propertyId == LangFixture.grade }
        assertTrue(affected(gradeRow.copy(value = PropertyValue.Number("5"))), "a read field of a source item")
        val testRow = fixture.values.first { it.pageId == test1 && it.propertyId == LangFixture.test }
        assertTrue(affected(testRow.copy(deleted = true)), "another property of the source type: completeness may change")
        assertTrue(affected(fixture.pages.getValue(test1).copy(title = "Renamed")), "titles show in every row")
        assertFalse(affected(io.hiki.core.model.PropertyValueRow(taskPage, fixture.slot(LangFixture.taskNote), PropertyValue.Text("x"))), "a page of an unrelated type")
        assertFalse(affected(io.hiki.core.model.PropertyValueRow(test1, ValuePath.of(io.hiki.core.model.PathSegment.Name("mine")), PropertyValue.Text("x"))), "an own property")
        assertFalse(affected(fixture.pages.getValue(taskPage).copy(title = "Other")), "another page's title")
        assertTrue(affected(io.hiki.core.model.PropertyValueRow(pages.getValue("host"), fixture.slot(LangFixture.subjectTag), PropertyValue.Text("x"))), "the host page")
    }
}
