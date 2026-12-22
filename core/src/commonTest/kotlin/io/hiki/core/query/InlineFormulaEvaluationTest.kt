package io.hiki.core.query

import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangValue
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.operations.RowKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D9 through D4: inline formulas and `/link-property` chips evaluated on the index, and what they depend on. */
class InlineFormulaEvaluationTest {
    private val fixture = ViewFixture()
    private val physics = fixture.page("Physics", listOf(LangFixture.subject))
    private val dune = fixture.book("Dune", "2026-12-01", LangFixture.open)
    private val other = fixture.book("Emma", "2026-12-02", LangFixture.open)

    init {
        fixture.set(physics, fixture.slot(LangFixture.writtenWeight), PropertyValue.Number("0.6"))
        fixture.assessment("Test 1", 2.0, LangFixture.written)
        fixture.assessment("Test 2", 3.0, LangFixture.written)
    }

    private val evaluator = InlineFormulaEvaluator()

    private fun evaluate(code: String, index: QueryIndex = fixture.index()): InlineFormulaResult =
        evaluator.evaluate(index, InlineFormulaRequest(physics, code))

    private fun linkCode(page: io.hiki.core.model.PageId, path: List<io.hiki.core.model.PropertyId>, label: String? = "Num") =
        InlineFormulas.linkPropertyCode(label, page, path)

    @Test
    fun aFormulaSeesItsHostPageAsThis() {
        val result = evaluate("this.writtenWeight * 2")
        assertEquals(InlineFormulaState.Value(LangValue.Number(1.2), "1.2"), result.state)
        assertNull(result.linked)
        assertEquals(InlineFormulaState.Value(LangValue.Number(2.5), "2.5"), evaluate("pages(Assessment).avg(it.grade)").state)
        assertEquals("Physics", (evaluate("this.title()").state as InlineFormulaState.Value).display)
        assertEquals("–", (evaluate("pages(Assessment).where(it.grade > 9).avg(it.grade)").state as InlineFormulaState.Value).display)
    }

    @Test
    fun anErrorIsReportedNotThrown() {
        val result = evaluate("this.nope + 1")
        assertTrue((result.state as InlineFormulaState.Error).diagnostic.message.startsWith("Unknown property"))
    }

    @Test
    fun aLinkedPropertyChipHasPageTitlePropertyNameValueAndPlaceToEdit() {
        val result = evaluate(linkCode(dune, listOf(LangFixture.ka, LangFixture.num)))
        assertEquals(InlineFormulaState.Value(LangValue.Text("Num1"), "Num1"), result.state)
        assertEquals(
            LinkedValue("Num", dune, "Dune", "ka.num", CellState.Present(LangValue.Number(1.0)), ValueRef(dune, fixture.slot(LangFixture.ka, LangFixture.num)), broken = false),
            result.linked,
        )
        // Through an instance: shown, but not editable in place.
        val instance = evaluate(linkCode(dune, listOf(LangFixture.review, LangFixture.deadlineDue), label = null)).linked!!
        assertEquals(CellState.Present(LangValue.Date("2026-12-01")), instance.state)
        assertNull(instance.ref)
    }

    @Test
    fun aChipBreaksWhenItsPageOrPropertyGoes() {
        val trashed = fixture.page("Gone", listOf(LangFixture.book), deleted = true)
        val gone = evaluate(linkCode(trashed, listOf(LangFixture.bookPages))).linked!!
        assertTrue(gone.broken)
        assertNull(gone.pageTitle)
        val removed = evaluate(linkCode(dune, listOf(LangFixture.removed)))
        assertTrue(removed.linked!!.broken)
        assertEquals("isbn", removed.linked!!.propertyName)
        assertTrue(removed.state is InlineFormulaState.Error)
    }

    @Test
    fun aChipFollowsItsSourcePageAndIgnoresOthers() {
        val index = fixture.index()
        val result = evaluate(linkCode(dune, listOf(LangFixture.bookPages)), index)
        fun edit(page: io.hiki.core.model.PageId): IndexDelta {
            val row = PropertyValueRow(page, fixture.slot(LangFixture.bookPages), PropertyValue.Number("7"))
            return index.apply(listOf(RowState(RowKey(row.entityKind, row.entityId), row)))
        }
        assertFalse(result.dependencies.affectedBy(edit(other), index.registry))
        assertTrue(result.dependencies.affectedBy(edit(dune), index.registry))
        assertEquals(CellState.Present(LangValue.Number(7.0)), evaluate(linkCode(dune, listOf(LangFixture.bookPages)), index).linked!!.state)
    }

    @Test
    fun requirementsNameTheLinkedPageAndTheTypesRead() {
        val index = fixture.index(loadAll = false)
        val requirements = evaluator.requirements(index, InlineFormulaRequest(physics, linkCode(dune, listOf(LangFixture.bookPages))))
        assertTrue(dune in requirements.pages && physics in requirements.pages)
        val typed = evaluator.requirements(index, InlineFormulaRequest(physics, "pages(Book).count()"))
        assertTrue(LangFixture.book in typed.types)
    }
}
