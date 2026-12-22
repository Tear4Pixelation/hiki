package io.hiki.core.lang

import io.hiki.core.lang.LangFixture.context
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Completion at caret positions of the example formulas (D3.9); `|` marks the caret. */
class CompletionTest {
    private fun complete(marked: String, context: LangContext = LangFixture.subjectContext, manual: Boolean = false): Completion? {
        val caret = marked.indexOf('|')
        val text = marked.removeRange(caret, caret + 1)
        return LangFixture.language.complete(text, caret, context, manual)
    }

    private fun labels(marked: String, context: LangContext = LangFixture.subjectContext, manual: Boolean = false): List<String> =
        complete(marked, context, manual)?.items?.map { it.label }.orEmpty()

    private fun sections(marked: String, context: LangContext = LangFixture.subjectContext, manual: Boolean = false): List<String> =
        complete(marked, context, manual)?.items?.map { it.section }?.distinct().orEmpty()

    @Test
    fun afterThisDot() {
        val completion = assertNotNull(complete("this.|"))
        assertEquals(listOf("This Subject"), completion.items.map { it.section }.distinct())
        assertEquals(listOf("writtenWeight", "subjectTag", "name", "title()", "tags()", "id()"), completion.items.map { it.label })
        assertEquals(SourceRange(5, 5), completion.range)
        assertEquals(listOf("writtenWeight"), labels("this.wr|"))
        assertEquals(listOf("tags()", "subjectTag"), labels("this.ta|"), "prefix matches first, then substring matches")
    }

    @Test
    fun afterItDotInsideWhere() {
        assertEquals(listOf("grade", "kind", "test", "title()", "tags()", "id()"), labels("pages(Assessment).where(it.|)"))
        assertEquals(listOf("Each Assessment"), sections("pages(Assessment).where(it.|)"))
        assertEquals(listOf("grade"), labels("pages(Assessment).where(it.gr|)"))
        assertEquals(listOf("kind"), labels("pages(Assessment).where(it.grade > 1 && it.ki|)"))
        assertEquals(listOf("grade", "kind", "test", "title()", "tags()", "id()"), labels("pages(Assessment).sort(desc(it.|))"))
    }

    @Test
    fun afterTheGroupItIsTheGroup() {
        // A group filter or sort, also after another group call (decided 2026-11-25).
        for (text in listOf("pages(Assessment).group(it.kind).where(it.|)", "pages(Assessment).group(it.kind).sort(it.count()).where(it.|)", "pages(Assessment).group(it.kind).where(it.count() > 1).sort(it.|)")) {
            assertEquals(listOf("Each group"), sections(text), text)
            assertTrue("key" in labels(text), text)
        }
        // Inside a total, `it` is the row again.
        assertTrue("grade" in labels("pages(Assessment).group(it.kind).where(it.avg(it.|))"))
    }

    @Test
    fun ambiguousNamesAreQualified() {
        val items = labels("pages(Book, Task).where(it.|)")
        assertTrue("Book.due" in items && "Task.due" in items, items.toString())
        assertTrue("status" in items && "done" in items)
        assertTrue("owner" in labels("pages(Task, Deadline).where(it.|)"), "shared properties are one name")
    }

    @Test
    fun afterAListOfPages() {
        val completion = assertNotNull(complete("pages(Assessment).|"))
        val sections = completion.items.map { it.section }.distinct()
        assertEquals(listOf("Functions", "Values of each Assessment"), sections)
        val functions = completion.items.filter { it.section == "Functions" }.map { it.label }
        assertEquals(listOf("where(…)", "filter(…)", "sort(…)", "group(…)", "avg(…)", "sum(…)", "min(…)", "max(…)", "count()"), functions)
        assertEquals("where(", completion.items.first().insert)
        assertEquals("count()", completion.items.first { it.label == "count()" }.insert)
        assertEquals(listOf("where(…)"), labels("pages(Assessment).whe|"))
    }

    @Test
    fun afterAListOfValues() {
        assertEquals(listOf("avg()", "sum()", "min()", "max()", "count()"), labels("pages(Assessment).grade.|"))
    }

    @Test
    fun valsAreTyped() {
        val formula = "val tests = pages(Assessment).where(\"school\" in it.tags())\nval written = tests.|"
        assertTrue("where(…)" in labels(formula))
        assertEquals(listOf("tests"), labels("val tests = pages(Assessment)\nte|").filter { it == "tests" })
        assertTrue("avg(…)" in labels("val tests = pages(Assessment)\n\nif (true) tests.|"))
        assertEquals(listOf("grade"), labels("val tests = pages(Assessment)\ntests.where(it.kind == \"oral\").avg(it.gra|)"))
        assertEquals(listOf("grade"), labels("val tests = pages(Assessment)\ntests\n  .where(it.kind == \"oral\")\n  .avg(it.gr|)"), "chains over several lines")
    }

    @Test
    fun insidePagesSuggestsTypes() {
        val completion = assertNotNull(complete("pages(|"))
        assertEquals(listOf("Types"), completion.items.map { it.section }.distinct())
        assertEquals(listOf("Assessment", "Book", "Deadline", "Subject", "Task"), completion.items.map { it.label })
        assertEquals("Assessment)", completion.items.first().insert)
        assertEquals("6 pages", completion.items.first().detail)
        assertEquals("Assessment", assertNotNull(complete("pages(|)")).items.first().insert, "no second )")
        assertEquals(listOf("Subject"), labels("pages(Sub|"))
        assertEquals(listOf("Task"), labels("pages(Book, Ta|"))
        assertEquals(listOf("Book"), labels("children(Bo|"))
    }

    @Test
    fun insideAMethodOnPages() {
        val items = assertNotNull(complete("pages(Assessment).where(|)")).items
        assertEquals("it", items.first().label)
        assertEquals("it.", items.first().insert)
        assertEquals("it.grade", items.first { it.label == "grade" }.insert, "bare properties insert it.name")
        val sections = items.map { it.section }.distinct()
        assertEquals(listOf("Each Assessment", "This page", "Functions"), sections)
        val sort = assertNotNull(complete("pages(Assessment).sort(|)")).items
        assertEquals("Order", sort.first().section)
        assertEquals(listOf("asc(…)", "desc(…)"), sort.take(2).map { it.label })
        assertNull(labels("pages(Assessment).where(|)").firstOrNull { it == "asc(…)" }, "asc only in sort")
    }

    @Test
    fun namedLambdaElements() {
        val text = "pages(Assessment).group(pages(Subject).filter(s -> s.|))"
        assertEquals(listOf("writtenWeight", "subjectTag", "name", "title()", "tags()", "id()"), labels(text))
        assertEquals(listOf("tags()"), labels("pages(Assessment).group(pages(Subject).filter(s -> s.subjectTag in it.tag|))"), "it is the outer element")
        val free = assertNotNull(complete("pages(Assessment).group(pages(Subject).filter(s -> |))", manual = true)).items
        assertEquals("s", free.first().label)
        assertTrue(free.any { it.label == "it" && it.section == "Each Assessment" })
        assertEquals("s.subjectTag", free.first { it.label == "subjectTag" }.insert)
    }

    @Test
    fun nestedFieldsAndInstances() {
        assertEquals(listOf("due", "owner", "title()", "tags()", "id()"), labels("pages(Book).where(it.review.|)"))
        assertEquals(listOf("num"), labels("pages(Book).where(it.ka.|)"))
        assertTrue("due" in labels("pages(Book, Task).where(it.Book.|)"))
    }

    @Test
    fun elsewhere() {
        assertNull(complete("|"), "nothing opens by itself on an empty field")
        val manual = assertNotNull(complete("|", manual = true))
        assertEquals(listOf("This page", "Functions"), manual.items.map { it.section }.distinct())
        assertEquals("this.", manual.items.first().insert)
        assertTrue(labels("pa|").contains("pages(…)"))
        assertEquals(listOf("Keywords"), sections("va|").filter { it == "Keywords" })
        assertEquals("if (", assertNotNull(complete("i|")).items.first { it.label == "if" }.insert)
        assertTrue("rows" in labels("ro|", context(predefined = mapOf("rows" to LangType.Items(setOf(LangFixture.assessment))))))
        assertNull(labels("ch|", context(thisTypes = null)).firstOrNull { it == "children(…)" }, "children needs this")
    }

    @Test
    fun neverInStringsCommentsOrAfterDigits() {
        assertNull(complete("\"sch|"))
        assertNull(complete("\"school\" in it.tags() // it.|"))
        assertNull(complete("1|"))
        assertNull(complete("12a|"))
        assertNotNull(complete("\"school\" in this.|"))
    }

    @Test
    fun theExactMatchAloneDoesntOpen() {
        assertNull(complete("this.name|"))
        assertNotNull(complete("this.name|", manual = true))
    }

    @Test
    fun theRangeCoversTheWholeNameUnderTheCaret() {
        val completion = assertNotNull(complete("this.wr|itten"))
        assertEquals(SourceRange(5, 12), completion.range)
        assertEquals("wr", completion.prefix)
    }

    @Test
    fun theEditedPropertyIsNeverSuggested() {
        val editing = context(thisTypes = setOf(LangFixture.assessment), editing = LangFixture.grade)
        assertNull(labels("pages(Assessment).avg(it.|)", editing).firstOrNull { it == "grade" })
    }

    @Test
    fun atMostFortyItems() {
        val manual = assertNotNull(complete("|", manual = true))
        assertTrue(manual.items.size <= 40)
    }
}
