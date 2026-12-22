package io.hiki.app.editor

import io.hiki.core.lang.LangValue
import io.hiki.core.lang.SourceRange
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.ValuePath
import io.hiki.core.query.CellState
import io.hiki.core.query.InlineFormulaRequest
import io.hiki.core.query.InlineFormulaResult
import io.hiki.core.query.InlineFormulaState
import io.hiki.core.query.LinkedValue
import io.hiki.core.query.ValueRef
import io.hiki.core.query.ViewDependencies
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.lang.Diagnostic
import kotlin.test.Test
import kotlin.test.assertEquals

class InlineFormulaChipsTest {
    @Test
    fun offsetsMapAroundAChipAndHiddenIndentation() {
        // "  - a {= x } b": indentation [0, 2) hidden, the formula [6, 12) shown as 3 characters.
        val map = OffsetMap(14, listOf(OffsetMap.Replacement(0, 2, 0), OffsetMap.Replacement(6, 12, 3)))
        assertEquals(9, map.outputLength)
        assertEquals(0, map.toOutput(1), "inside the indentation: its place")
        assertEquals(0, map.toOutput(2))
        assertEquals(4, map.toOutput(6), "before the chip")
        assertEquals(4, map.toOutput(9), "inside the chip: its start")
        assertEquals(7, map.toOutput(12), "after the chip")
        assertEquals(9, map.toOutput(14))
        assertEquals(2, map.toSource(0), "the place of the hidden indentation is after it")
        assertEquals(6, map.toSource(4))
        assertEquals(6, map.toSource(5), "the chip's left half: its start")
        assertEquals(12, map.toSource(6), "its right half: its end")
        assertEquals(12, map.toSource(7))
        assertEquals(14, map.toSource(9))
    }

    @Test
    fun theFieldShowsEachFormulaAsItsChip() {
        val raw = "Sum {= 1 + 2 } and {= 3 }"
        val chipped = ChippedText.forField(raw, 0, null)
        assertEquals(2, chipped.chips.size)
        val first = chipped.chips[0]
        assertEquals(4, first.output.first)
        assertEquals(ChipKind.Formula, first.content.kind)
        assertEquals("fx …", first.content.label)
        assertEquals(raw.length, chipped.map.toSource(chipped.map.outputLength))
        assertEquals(first.formula.raw.end, chipped.map.toSource(first.output.last + 1))
    }

    private val pageId = PageId("018f2a7c-0000-7000-8000-000000000001")
    private val propertyId = PropertyId("018f2a7c-0000-7000-8000-000000000002")

    private fun result(code: String, state: InlineFormulaState, linked: LinkedValue? = null) =
        InlineFormulaResult(InlineFormulaRequest(pageId, code), state, linked, ViewDependencies.of(emptySet(), emptySet(), null, false, io.hiki.core.properties.TypeRegistry(emptyList(), emptyList())))

    @Test
    fun aLinkedPropertyShowsPagePropertyAndValueOrItsLabel() {
        val code = InlineFormulas.linkPropertyCode(null, pageId, listOf(propertyId))
        val ref = ValueRef(pageId, ValuePath.of(PathSegment.Property(propertyId)))
        val linked = LinkedValue(null, pageId, "Physics", "grade", CellState.Present(LangValue.Number(2.3)), ref, broken = false)
        val chip = ChipContent.of(code, result(code, InlineFormulaState.Value(LangValue.Number(2.3), "2.3"), linked))
        assertEquals(ChipKind.Linked, chip.kind)
        assertEquals("Physics · grade 2.3", chip.label)
        // With a label: the label and the value only.
        val labelled = InlineFormulas.linkPropertyCode("Physics grade: ", pageId, listOf(propertyId))
        val withLabel = linked.copy(label = "Physics grade: ")
        assertEquals("Physics grade 2.3", ChipContent.of(labelled, result(labelled, InlineFormulaState.Value(LangValue.Text("Physics grade: 2.3"), "Physics grade: 2.3"), withLabel)).label)
        // Computed: `fx` before the value.
        val computed = linked.copy(state = CellState.Computed(LangValue.Number(2.0)), ref = null)
        val computedChip = ChipContent.of(code, result(code, InlineFormulaState.Value(LangValue.Number(2.0), "2"), computed))
        assertEquals(ChipKind.LinkedComputed, computedChip.kind)
        assertEquals("Physics · grade fx 2", computedChip.label)
    }

    @Test
    fun aBrokenLinkShowsItsStoredLabelAndAFailingFormulaAnError() {
        val code = InlineFormulas.linkPropertyCode("Grade", pageId, listOf(propertyId))
        val broken = LinkedValue("Grade", pageId, null, null, CellState.Missing, null, broken = true)
        val chip = ChipContent.of(code, result(code, InlineFormulaState.Value(LangValue.Text("Grade"), "Grade"), broken))
        assertEquals(ChipKind.Broken, chip.kind)
        assertEquals("Grade", chip.label)
        val noLabel = InlineFormulas.linkPropertyCode(null, pageId, listOf(propertyId))
        assertEquals("Deleted page", ChipContent.of(noLabel, result(noLabel, InlineFormulaState.Failed("gone"), broken.copy(label = null))).label)
        val error = ChipContent.of("nope(", result("nope(", InlineFormulaState.Error(Diagnostic(SourceRange(0, 1), "Unknown name"))))
        assertEquals("fx Formula error", error.label)
    }
}
