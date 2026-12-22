package io.hiki.core.lang

import io.hiki.core.lang.LangFixture.analyze
import io.hiki.core.lang.LangFixture.assertEvaluates
import io.hiki.core.lang.LangFixture.error
import io.hiki.core.lang.LangFixture.type
import kotlin.test.Test
import kotlin.test.assertEquals

/** Text joined with values (proposed 80, D9 `/link-property`) and the ranges of bracketed operands (G26). */
class TextJoinAndRangesTest {
    private fun conjuncts(query: String): List<String> =
        analyze(query).program!!.queryShape().conjuncts.map { it.text }

    @Test
    fun aNegatedBracketedConditionKeepsItsClosingBracket() {
        assertEquals(listOf("!(it.kind == \"oral\")"), conjuncts("pages(Assessment).where(!(it.kind == \"oral\"))"))
        assertEquals(listOf("!(it.kind == \"oral\")", "it.grade < 3"), conjuncts("pages(Assessment).where(!(it.kind == \"oral\") && it.grade < 3)"))
        assertEquals(listOf("(it.grade < 3 || it.grade > 5) == true"), conjuncts("pages(Assessment).where((it.grade < 3 || it.grade > 5) == true)"))
        assertEquals(listOf("-(it.grade) < -1"), conjuncts("pages(Assessment).where(-(it.grade) < -1)"))
    }

    @Test
    fun aDiagnosticInsideBracketsStillPointsInsideThem() {
        assertEquals(SourceRange(6, 10), LangFixture.errorRange("-(1 + true)"))
    }

    @Test
    fun textJoinsWithAnyValue() {
        assertEquals(LangType.Text, type("\"Weight: \" + this.writtenWeight"))
        assertEquals(LangType.Text, type("this.writtenWeight + \" of 1\""))
        assertEvaluates(LangValue.Text("Weight: 0.6"), "\"Weight: \" + this.writtenWeight")
        assertEvaluates(LangValue.Text("x1"), "\"x\" + 1")
        assertEvaluates(LangValue.Text("Tags: school"), "\"Tags: \" + this.tags()")
        assertEvaluates(LangValue.Text("Count 6"), "\"Count \" + pages(Assessment).count()")
        assertEvaluates(LangValue.Text("Sure: Yes"), "\"Sure: \" + true")
        assertEvaluates(LangValue.Text("Page Physics"), "\"Page \" + this")
    }

    @Test
    fun anEmptySideJoinsAsNothing() {
        assertEvaluates(LangValue.Text("Weight: "), "\"Weight: \" + empty")
        assertEvaluates(LangValue.Text("Homework: "), "\"Homework: \" + pages(Assessment).where(it.title() == \"Homework\").avg(it.grade)")
        assertEvaluates(LangValue.Empty, "\"\" + empty")
    }

    @Test
    fun theLinkPropertyFormOfD9Checks() {
        val physics = LangFixture.physics.value
        val weight = LangFixture.writtenWeight.value
        assertEvaluates(LangValue.Text("Physics weight: 0.6"), "\"Physics weight: \" + page(\"$physics\").getProperty(\"$weight\")")
    }

    @Test
    fun onlyTextJoinsAndNotWithListsOfPages() {
        assertEquals("Can’t use “-” with Text", error("\"a\" - 1"))
        assertEquals("“+” joins pages with pages; this is Text", error("\"a\" + pages(Assessment)"))
    }
}
