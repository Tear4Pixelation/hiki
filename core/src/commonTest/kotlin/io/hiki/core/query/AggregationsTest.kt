package io.hiki.core.query

import io.hiki.core.databases.AggregateKind
import io.hiki.core.databases.ComputedResult
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.FooterPart
import io.hiki.core.databases.FooterValue
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.footerExample
import io.hiki.core.databases.presetsFor
import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangFixture.assessment
import io.hiki.core.lang.LangFixture.oral
import io.hiki.core.lang.LangFixture.written
import io.hiki.core.lang.LangValue
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.query.ViewFixture.Companion.property
import io.hiki.core.query.ViewFixture.Companion.view
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D6: footer presets over cell values, Split by, Custom over `rows`, group footers and group header values. */
class AggregationsTest {
    private val evaluator = ViewEvaluator()
    private val grade = property(assessment, LangFixture.grade)
    private val kind = property(assessment, LangFixture.kind)

    private fun school(): Pair<ViewFixture, PageId> {
        val fixture = ViewFixture()
        val host = fixture.page("Physics", listOf(LangFixture.subject))
        fixture.set(host, fixture.slot(LangFixture.writtenWeight), PropertyValue.Number("0.6"))
        fixture.set(host, fixture.slot(LangFixture.subjectTag), PropertyValue.Text("physics"))
        fixture.set(host, fixture.slot(LangFixture.subjectName), PropertyValue.Text("Physics"))
        fixture.assessment("Test 1", 2.0, written, listOf("physics"))
        fixture.assessment("Test 2", 3.0, written, listOf("physics"))
        fixture.assessment("Oral 1", 1.0, oral, listOf("physics"))
        fixture.assessment("Test 3", 4.0, written, listOf("maths"))
        fixture.assessment("Homework", null, oral, listOf("physics"))
        return fixture to host
    }

    private fun footer(fixture: ViewFixture, host: PageId, query: String, cells: Map<FieldRef, FooterCell>, configure: ViewConfig.() -> ViewConfig = { this }): ViewResult {
        val request = ViewRequest(null, host, view(query, grade, kind) { copy(footer = true, footerCells = cells.mapKeys { it.key.fieldKey }).configure() })
        return evaluator.evaluate(fixture.index(), request)
    }

    @Test
    fun presetsAggregateTheColumnsValues() {
        val (fixture, host) = school()
        fun single(kind: AggregateKind, showIncomplete: Boolean = false): LangValue {
            val result = footer(fixture, host, "pages(Assessment)", mapOf(grade to FooterCell.Preset(kind))) { copy(showIncomplete = showIncomplete) }
            return (result.footer!!.cells.getValue(grade.fieldKey) as FooterValue.Single).value
        }
        assertEquals(LangValue.Number(4.0), single(AggregateKind.Count))
        assertEquals(LangValue.Number(10.0), single(AggregateKind.Sum))
        assertEquals(LangValue.Number(2.5), single(AggregateKind.Average))
        assertEquals(LangValue.Number(1.0), single(AggregateKind.Min))
        assertEquals(LangValue.Number(4.0), single(AggregateKind.Max))
        assertEquals(LangValue.Number(0.0), single(AggregateKind.CountEmpty))
        assertEquals(LangValue.Number(1.0), single(AggregateKind.CountEmpty, showIncomplete = true), "the missing grade counts as empty")
        val titles = footer(fixture, host, "pages(Assessment)", mapOf(FieldRef.Title to FooterCell.Preset(AggregateKind.Count)))
        assertEquals(LangValue.Number(4.0), (titles.footer!!.cells.getValue("title") as FooterValue.Single).value, "title Count = rows")
        val nothing = footer(fixture, host, "pages(Assessment).where(it.grade > 10)", mapOf(grade to FooterCell.Preset(AggregateKind.Average)))
        assertEquals(LangValue.Empty, (nothing.footer!!.cells.getValue(grade.fieldKey) as FooterValue.Single).value, "average of nothing is empty")
        assertNull(evaluator.evaluate(fixture.index(), ViewRequest(null, host, view("pages(Assessment)", grade))).footer, "footer off")
    }

    @Test
    fun datesAndSeveralValuesPerCellAreFlattened() {
        val fixture = ViewFixture()
        val host = fixture.page("Host")
        val both = fixture.page("Both", listOf(LangFixture.deadline))
        fixture.set(both, fixture.slot(LangFixture.deadlineDue), PropertyValue.Date("2026-11-20"))
        fixture.set(both, fixture.slot(LangFixture.deadlineOwner), PropertyValue.Text("Jo"))
        fixture.deadline(both, LangFixture.review, "2026-12-01", "Mara")
        val due = property(LangFixture.deadline, LangFixture.deadlineDue)
        fun preset(kind: AggregateKind): LangValue {
            val request = ViewRequest(null, host, view("pages(Deadline)", due) { copy(footer = true, footerCells = mapOf(due.fieldKey to FooterCell.Preset(kind))) })
            return (evaluator.evaluate(fixture.index(), request).footer!!.cells.getValue(due.fieldKey) as FooterValue.Single).value
        }
        assertEquals(LangValue.Date("2026-11-20"), preset(AggregateKind.Earliest))
        assertEquals(LangValue.Date("2026-12-01"), preset(AggregateKind.Latest))
        assertEquals(LangValue.Number(2.0), preset(AggregateKind.Count), "one row, two values")
    }

    @Test
    fun splitByASelectGivesOnePartPerChoiceWithRows() {
        val (fixture, host) = school()
        fixture.assessment("Draft", 5.0, null, listOf("physics"))
        val result = footer(fixture, host, "pages(Assessment)", mapOf(grade to FooterCell.Preset(AggregateKind.Average, splitBy = kind))) { copy(showIncomplete = true) }
        val split = assertIs<FooterValue.Split>(result.footer!!.cells.getValue(grade.fieldKey))
        assertEquals(
            listOf(
                FooterPart("written", written.id, LangValue.Number(3.0)),
                FooterPart("oral", oral.id, LangValue.Number(1.0)),
                FooterPart("no kind", null, LangValue.Number(5.0)),
            ),
            split.parts,
        )
    }

    @Test
    fun customFootersRunOverTheRowsOfTheViewAndOfEachGroup() {
        val (fixture, host) = school()
        val custom = FooterCell.Custom("written ⌀", StoredCode("rows.where(it.kind == \"written\").avg(it.grade)"))
        val result = footer(fixture, host, "pages(Assessment).group(it.tags())", mapOf(grade to custom)) { copy(groupFooter = true) }
        assertEquals(FooterValue.Custom("written ⌀", ComputedResult.Value(LangValue.Number(3.0))), result.footer!!.cells.getValue(grade.fieldKey))
        val physics = result.groups.single { it.label == "physics" }
        assertEquals(FooterValue.Custom("written ⌀", ComputedResult.Value(LangValue.Number(2.5))), physics.footer!!.cells.getValue(grade.fieldKey))
        val broken = footer(fixture, host, "pages(Assessment)", mapOf(grade to FooterCell.Custom("", StoredCode("rows.avg(it.nope)"))))
        assertIs<ComputedResult.Error>((broken.footer!!.cells.getValue(grade.fieldKey) as FooterValue.Custom).result)
    }

    @Test
    fun groupHeadersShowTheGroupPagesPreviewProperties() {
        val (fixture, _) = school()
        val properties = LangFixture.properties.map { if (it.id == LangFixture.writtenWeight) it.copy(preview = true) else it }
        val result = evaluator.evaluate(
            fixture.index(properties = properties),
            ViewRequest(null, fixture.page("Overview"), view("pages(Assessment).group(pages(Subject).filter(s -> s.subjectTag in it.tags()))")),
        )
        val physics = result.groups.single()
        assertEquals("Physics", physics.label)
        val header = physics.headerValues.single()
        assertEquals("writtenWeight", header.label)
        assertEquals(CellState.Present(LangValue.Number(0.6)), header.value.state)
    }

    @Test
    fun presetsAndTheCustomExampleFollowTheFieldKind() {
        val registry = LangFixture.registry
        assertEquals(listOf(AggregateKind.Count), presetsFor(FieldRef.Title, registry))
        assertTrue(AggregateKind.Average in presetsFor(grade, registry))
        assertEquals(listOf(AggregateKind.Count, AggregateKind.CountEmpty, AggregateKind.Earliest, AggregateKind.Latest), presetsFor(property(LangFixture.book, LangFixture.bookDue), registry))
        assertEquals(listOf(AggregateKind.Count, AggregateKind.CountEmpty), presetsFor(kind, registry))
        val view = view("pages(Assessment)", grade)
        assertEquals("rows.where(it.kind == \"written\").avg(it.grade)", footerExample(view, grade, registry, listOf(assessment)))
        assertEquals("rows.count()", footerExample(view, FieldRef.Title, registry, listOf(assessment)))
    }
}
