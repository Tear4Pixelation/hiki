package io.hiki.core.embeds

import io.hiki.core.editing.InlineFormat
import io.hiki.core.editing.InlineFormatting
import io.hiki.core.editing.InlineMenus
import io.hiki.core.editing.TextWithSelection
import io.hiki.core.lang.LangFixture
import io.hiki.core.markdown.DisplayProjection
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.TextRange
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.search.TextSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D9.2: inline formulas in block text, the editor's API around them, and how they meet the existing Markdown. */
class InlineFormulasTest {
    private val physics = PageId(LangFixture.uuid(1001))
    private val grade = PropertyId(LangFixture.uuid(101))
    private val linked = "{= \"Physics grade\" + page(\"${physics.value}\").getProperty(\"${grade.value}\") }"

    private fun styles(text: String) = InlineParser.parse(text).spans.map { it.style to text.substring(it.raw.start, it.raw.end) }

    // ---- Parsing ----

    @Test
    fun aFormulaIsASpanWithItsCodeAsWritten() {
        val text = "Grade {= 1 + 2 } done"
        val formula = InlineFormulas.of(text).single()
        assertEquals(TextRange(6, 16), formula.raw)
        assertEquals(" 1 + 2 ", formula.source)
        assertEquals(listOf(InlineStyle.Formula to "{= 1 + 2 }"), styles(text))
    }

    @Test
    fun theLanguageFindsTheClosingBrace() {
        assertEquals(" \"a}b\" + \"c\" ", InlineFormulas.of("{= \"a}b\" + \"c\" } x").single().source)
        assertEquals(" { 2 } + 1 ", InlineFormulas.of("{= { 2 } + 1 }").single().source)
        assertEquals(" it.`a}b` ", InlineFormulas.of("{= it.`a}b` }").single().source)
        assertEquals(2, InlineFormulas.of("{= 1 } and {= 2 }").size)
    }

    @Test
    fun unclosedBlankOrEscapedFormulasStayText() {
        assertEquals(emptyList(), InlineFormulas.of("{= 1 + 2"))
        assertEquals(emptyList(), InlineFormulas.of("{= } and {=}"))
        assertEquals(emptyList(), InlineFormulas.of("{= 1 // a comment eats the brace }"))
        assertEquals(emptyList(), InlineFormulas.of("{= \"never closed }"))
        val escaped = InlineParser.parse("\\{= 1 }")
        assertEquals(emptyList(), escaped.spans)
        assertEquals(listOf(0), escaped.escapes)
    }

    @Test
    fun codeSpansCodeBlocksAndLinksKeepTheirText() {
        assertEquals(listOf(InlineStyle.Code to "`{= 1 }`"), styles("`{= 1 }`"))
        assertEquals(emptyList(), InlineFormulas.of("```\n{= 1 }\n```"))
        val link = "[a {= 1 }](hiki:page/${physics.value})"
        assertEquals(listOf(InlineStyle.PageLink), InlineParser.parse(link).spans.map { it.style })
        // Inside a formula, backticks, brackets and formatting markers are code.
        assertEquals(listOf(InlineStyle.Formula to "{= \"`\" }"), styles("{= \"`\" }"))
        assertEquals(listOf(InlineStyle.Formula to "{= \"[[x](hiki:page/1)\" }"), styles("{= \"[[x](hiki:page/1)\" }"))
        assertEquals(listOf(InlineStyle.Bold to "**{= 2 * 3 * 4 }**", InlineStyle.Formula to "{= 2 * 3 * 4 }"), styles("**{= 2 * 3 * 4 }**"))
    }

    @Test
    fun anInactiveBlockShowsTheFormulaWholeUnderOneDisplaySpan() {
        val display = DisplayProjection.project(InlineParser.parse("**A** {= 1 }")) { null }
        assertEquals("A {= 1 }", display.text)
        assertEquals(TextRange(2, 8), display.spans.single { it.style == InlineStyle.Formula }.range)
    }

    @Test
    fun runsCoverTheText() {
        val text = "- a {= 1 } b"
        val runs = InlineFormulas.runs(text)
        assertEquals(listOf(TextRange(0, 4), TextRange(4, 10), TextRange(10, 12)), runs.map { it.range })
        assertTrue(runs[1] is BlockRun.Formula)
        assertEquals(listOf(TextRange(0, 0)), InlineFormulas.runs("").map { it.range })
    }

    // ---- /link-property ----

    @Test
    fun linkPropertyWritesTheDecidedFormAndReadsItBack() {
        assertEquals(linked, InlineFormulas.linkPropertyText("Physics grade", physics, listOf(grade)))
        assertEquals(LinkedProperty("Physics grade", physics, listOf(grade)), InlineFormulas.linkedPropertyOf(InlineFormulas.of(linked).single().source))
        val bare = InlineFormulas.linkPropertyCode(null, physics, listOf(grade, PropertyId(LangFixture.uuid(102))))
        assertEquals("page(\"${physics.value}\").getProperty(\"${grade.value}\", \"${LangFixture.uuid(102)}\")", bare)
        assertEquals(LinkedProperty(null, physics, listOf(grade, PropertyId(LangFixture.uuid(102)))), InlineFormulas.linkedPropertyOf(bare))
        // A label can't hold the quote: it becomes ”.
        assertEquals("“Best” 1", InlineFormulas.linkedPropertyOf(InlineFormulas.linkPropertyCode("“Best\" 1", physics, listOf(grade)))!!.label)
    }

    @Test
    fun otherFormulasAreNotLinkedProperties() {
        assertNull(InlineFormulas.linkedPropertyOf("pages(Subject).avg(it.grade)"))
        assertNull(InlineFormulas.linkedPropertyOf("page(\"${physics.value}\").getProperty(\"${grade.value}\") // note"))
        assertNull(InlineFormulas.linkedPropertyOf("1 + page(\"${physics.value}\").getProperty(\"${grade.value}\")"))
        assertNull(InlineFormulas.linkedPropertyOf("page(\"x\").getProperty(\"${grade.value}\")"))
        assertNull(InlineFormulas.linkedPropertyOf("(("))
    }

    @Test
    fun linkablePropertiesGoIntoGroups() {
        val linkable = InlineFormulas.linkableProperties(LangFixture.registry, listOf(LangFixture.book))
        val names = linkable.map { it.names.joinToString(".") }
        assertTrue("ka" in names && "ka.num" in names, names.toString())
        assertEquals(listOf(LangFixture.ka, LangFixture.num), linkable.single { it.names == listOf("ka", "num") }.path)
        assertTrue(linkable.none { it.path.contains(LangFixture.removed) })
    }

    // ---- Typing `{=` and atomic chips ----

    @Test
    fun typingTheEqualsSignAfterABraceOpensTheCodeField() {
        assertEquals(2, InlineFormulas.openedBy("a {", "a {=", 4))
        assertEquals(2, InlineFormulas.openedBy("a { x }", "a {= x }", 4), "a later } doesn't hide the new trigger")
        assertNull(InlineFormulas.openedBy("`a {`", "`a {=`", 5), "inside inline code")
        assertNull(InlineFormulas.openedBy("\\{", "\\{=", 3), "escaped")
        assertNull(InlineFormulas.openedBy("```\n{", "```\n{=", 6), "code block")
        assertNull(InlineFormulas.openedBy("a =", "a {=", 4), "not typed in order")
    }

    @Test
    fun doneInsertsTheFormulaAndPutsTheCaretAfterTheChip() {
        assertEquals(TextWithSelection("a {= 1 + 2 } b", 12, 12), InlineFormulas.insert("a {= b", 2, 4, "  1 + 2 "))
        assertEquals(TextWithSelection("a  b", 2, 2), InlineFormulas.insert("a {= b", 2, 4, " "))
        val text = "x {= 1 } y"
        assertEquals(TextWithSelection("x {= 2 } y", 8, 8), InlineFormulas.replace(text, InlineFormulas.of(text).single(), "2"))
    }

    @Test
    fun chipsAreAtomic() {
        val text = "x {= 1 } y"
        assertEquals(TextWithSelection("x  y", 2, 2), InlineFormulas.deleteBackward(text, 8))
        assertEquals(TextWithSelection("x  y", 2, 2), InlineFormulas.deleteForward(text, 2))
        assertNull(InlineFormulas.deleteBackward(text, 9))
        assertEquals(8, InlineFormulas.snapCaret(text, 5, forward = true))
        assertEquals(2, InlineFormulas.snapCaret(text, 5, forward = false))
        assertEquals(9, InlineFormulas.snapCaret(text, 9, forward = true))
        assertEquals(TextWithSelection(text, 0, 8), InlineFormulas.snapSelection(text, 0, 4))
        assertTrue(InlineFormulas.isInside(text, 3))
        assertTrue(!InlineFormulas.isInside(text, 2) && !InlineFormulas.isInside(text, 8))
    }

    @Test
    fun menusDoNotOpenInsideAFormulaAndClearFormattingKeepsIt() {
        // `/` after a space would open the slash menu anywhere else.
        assertNull(InlineMenus.openedBy("{= 4  2 }", "{= 4 / 2 }", 6))
        assertNull(InlineMenus.openedBy("{= \"[\" }", "{= \"[[\" }", 6))
        assertNotNull(InlineMenus.openedBy("{= 1 } ", "{= 1 } /", 8))
        val cleared = InlineFormatting.clear(TextWithSelection("**a {= 1 } b**", 0, 14))
        assertEquals("a {= 1 } b", cleared.text)
        assertTrue(!InlineFormatting.isApplied(TextWithSelection("{= 1 }", 3, 3), InlineFormat.Code))
    }

    // ---- Search and export ----

    @Test
    fun searchSeesTheLabelOfALinkAndTheCodeOfAFormula() {
        assertEquals("Grade: Physics grade ok", TextSearch.searchableBlockText("Grade: $linked ok"))
        assertEquals("avg pages(Subject).avg(it.grade)", TextSearch.searchableBlockText("**avg** {= pages(Subject).avg(it.grade) }"))
        assertTrue(!TextSearch.contains(TextSearch.searchableBlockText(linked), physics.value))
    }

    @Test
    fun exportKeepsTheFormulaOrWritesItsValue() {
        val text = "Grade: $linked, mean {= 2 }"
        assertEquals(text, InlineFormulas.export(text))
        assertEquals("Grade: Physics grade 2.3, mean {= 2 }", InlineFormulas.export(text) { formula ->
            InlineFormulas.linkedPropertyOf(formula.source)?.let { "${it.label} 2.3" }
        })
    }
}
