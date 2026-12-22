package io.hiki.core.lang

import io.hiki.core.lang.LangFixture.analyze
import io.hiki.core.lang.LangFixture.assertEvaluates
import io.hiki.core.lang.LangFixture.context
import io.hiki.core.lang.LangFixture.evaluate
import io.hiki.core.lang.LangFixture.num
import io.hiki.core.lang.LangFixture.schoolData
import io.hiki.core.lang.LangFixture.type
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.ValuePath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LanguageSemanticsTest {
    private val visionFormula = """
        val tests   = pages(Assessment).where("school" in it.tags() && this.subjectTag in it.tags())
        val written = tests.where(it.kind == "written").avg(it.grade)
        val oral    = tests.where(it.kind == "oral").avg(it.grade)

        if (oral == null) written
        else written * this.writtenWeight + oral * (1 - this.writtenWeight)
    """.trimIndent()

    @Test
    fun visionGradeFormula() {
        assertEquals(LangType.Number, type(visionFormula))
        val physics = evaluate(visionFormula, schoolData()) as LangValue.Number
        assertEquals("1.9", formatNumber(physics.value))
        val maths = evaluate(visionFormula, schoolData(), thisPage = LangFixture.maths) as LangValue.Number
        assertEquals("3", formatNumber(maths.value))
    }

    @Test
    fun types() {
        assertEquals(LangType.ListOf(LangType.Number), type("pages(Assessment).grade"))
        assertEquals(LangType.ListOf(LangType.Text), type("this.tags()"))
        assertEquals(LangType.Text, type("this.title()"))
        assertEquals(LangType.Items(setOf(LangFixture.assessment)), type("children(Assessment)"))
        assertEquals(LangType.Checkbox, type("pages(Book).where(it.review.due < today()).count() > 0"))
        assertEquals(LangType.Number, type("pages(Book).avg(it.ka.num)"))
        assertEquals(LangType.Date, type("pages(Book, Task).min(it.Book.due)"))
        assertEquals(LangType.Number, type("pages(Task, Deadline).where(it.owner == \"Mara\").count()"), "shared owner is one field")
        assertEquals(LangType.ListOf(LangType.Date), type("pages(Book).review.due"))
        assertEquals(LangType.Number, type("pages(Book).where(due > today()).count()"), "bare name = it.due")
        assertEquals(LangType.Number, type("pages(Book, Task).where(Book.due > today()).count()"), "bare type qualifier")
        assertEquals(LangType.Date, type("{ val d = today()\n d }"))
        assertEquals(LangType.Number, type("if (true) null else 1"), "empty fits any branch")
        assertEquals(LangType.Text, type("\"a\" + this.title()"))
        assertEquals(LangType.Date, type("pages(Book).max(it.due)"))
        assertEquals(LangType.Number, type("max(pages(Assessment).grade)"))
    }

    @Test
    fun precedenceAndSynonyms() {
        val data = schoolData()
        assertEquals(num(7.0), evaluate("1 + 2 * 3", data))
        assertEquals(num(-6.0), evaluate("-2 * 3", data))
        assertEquals(num(1.0), evaluate("7 - 2 * 3", data))
        assertEquals(LangValue.Checkbox(true), evaluate("true || false && false", data))
        assertEquals(LangValue.Checkbox(true), evaluate("true or false and false", data))
        assertEquals(LangValue.Checkbox(false), evaluate("!true && false", data))
        assertEquals(LangValue.Checkbox(true), evaluate("not true or true", data))
        assertEquals(LangValue.Checkbox(true), evaluate("null ?: 1 > 0", data), "?: binds tighter than >")
        assertEquals(num(3.0), evaluate("1 + 2 ?: 3", data), "+ binds tighter than ?:")
        assertEquals(num(2.0), evaluate("let x = 1\ny = x + 1\ny", data))
        assertEquals(LangValue.Checkbox(true), evaluate("empty == null", data))
        assertEquals(num(5.0), evaluate("{ val a = 2\n val b = 3\n a + b }", data))
    }

    @Test
    fun emptySemantics() {
        val data = schoolData()
        assertEquals(LangValue.Checkbox(true), evaluate("null == null", data))
        assertEquals(LangValue.Checkbox(false), evaluate("null == 1", data))
        assertEquals(LangValue.Checkbox(true), evaluate("1 != null", data))
        assertEquals(LangValue.Checkbox(true), evaluate("\"\" == null", data))
        assertEquals(LangValue.Empty, evaluate("null + 1", data))
        assertEquals(LangValue.Empty, evaluate("1 / 0", data))
        assertEquals(LangValue.Empty, evaluate("pages(Assessment).where(it.grade > 100).avg(it.grade)", data))
        assertEquals(num(0.0), evaluate("pages(Assessment).where(it.grade > 100).sum(it.grade)", data))
        assertEquals(num(0.0), evaluate("pages(Assessment).where(it.grade > 100).count()", data))
        // Homework has no grade: comparisons with it are false both ways, aggregates skip it.
        assertEquals(num(5.0), evaluate("pages(Assessment).where(it.grade < 5).count()", data))
        assertEquals(num(0.0), evaluate("pages(Assessment).where(it.grade >= 5).count()", data))
        assertEquals(num(1.0), evaluate("pages(Assessment).where(it.grade == null).count()", data))
        assertEquals(num(5.0), evaluate("count(pages(Assessment).grade)", data))
        assertEquals("2.4", formatNumber((evaluate("avg(pages(Assessment).grade)", data) as LangValue.Number).value))
        // `!` of anything but true is true; `and`/`or` treat non-true as false.
        val tasks = FakeData("2026-11-15").apply {
            page(PageId(LangFixture.uuid(3001)), "Unset", types = setOf(LangFixture.task))
            page(PageId(LangFixture.uuid(3002)), "Done", types = setOf(LangFixture.task), values = mapOf(LangFixture.taskDone to LangValue.Checkbox(true)))
        }
        assertEquals(num(1.0), evaluate("pages(Task).where(!it.done).count()", tasks))
        assertEquals(num(1.0), evaluate("pages(Task).where(it.done || false).count()", tasks))
        assertEquals(num(0.0), evaluate("pages(Task).where(it.done && it.done == null).count()", tasks))
        assertEquals(num(0.0), evaluate("count(pages(Task).note)", tasks))
    }

    @Test
    fun inAndElvisAndCase() {
        val data = schoolData()
        assertEquals(num(6.0), evaluate("pages(Assessment).where(\"school\" in it.tags()).count()", data), "tags match ignoring case")
        assertEquals(num(0.0), evaluate("pages(Assessment).where(\"school\" !in it.tags()).count()", data))
        assertEquals(LangValue.Checkbox(true), evaluate("\"PHYS\" in this.title()", data), "text contains text, ignoring case")
        assertEquals(LangValue.Checkbox(false), evaluate("this.subjectTag == \"Physics\"", data), "== is case-sensitive")
        assertEquals(LangValue.Checkbox(true), evaluate("this.subjectTag == \"physics\"", data))
        assertEquals(num(4.0), evaluate("pages(Assessment).where(it.kind == \"written\" || it.grade == null).count()", data))
        assertEquals(LangValue.Text("none"), evaluate("null ?: \"none\"", data))
        assertEquals(num(0.0), evaluate("pages(Assessment).where(it.grade > 9).avg(it.grade) ?: 0", data))
        assertEquals(LangValue.Checkbox(true), evaluate("this in pages(Subject)", data))
    }

    @Test
    fun sortingIsDeterministicWithEmptiesLast() {
        val data = schoolData()
        fun titles(text: String): List<String> {
            val program = analyze(text).program!!
            val (result, failure) = Evaluator().evaluateQuery(program, EvaluationScope(ItemRef(LangFixture.physics)), data)
            assertNull(failure)
            return result!!.items.map { data.title(it) }
        }
        assertEquals(listOf("Test 3", "Test 2", "Oral 2", "Test 1", "Oral 1", "Homework"), titles("pages(Assessment).sort(desc(it.grade))"))
        assertEquals(listOf("Oral 1", "Oral 2", "Test 1", "Test 2", "Test 3", "Homework"), titles("pages(Assessment).sort(it.grade)"))
        assertEquals(listOf("Oral 1", "Oral 2", "Test 1", "Test 2", "Test 3", "Homework"), titles("pages(Assessment).sort(asc(it.grade))"))
        assertEquals(listOf("Homework", "Oral 1", "Oral 2", "Test 1", "Test 2", "Test 3"), titles("pages(Assessment).sort(it.title())"))
        assertEquals(listOf("Oral 2", "Oral 1", "Homework", "Test 3", "Test 2", "Test 1"), titles("pages(Assessment).sort(it.kind, desc(it.grade))"))
    }

    @Test
    fun groupsByValueTagsAndMatchingPages() {
        val data = schoolData()
        val other = PageId(LangFixture.uuid(2100))
        data.page(other, "Untagged", tags = listOf("school"), types = setOf(LangFixture.assessment))
        fun groups(text: String): List<Pair<String, List<String>>> {
            val program = analyze(text, context(thisTypes = setOf(LangFixture.subject), place = FormulaPlace.Query)).program ?: error(analyze(text).error.toString())
            val (result, failure) = Evaluator().evaluateQuery(program, EvaluationScope(ItemRef(LangFixture.physics)), data)
            assertNull(failure)
            return result!!.groups!!.map { group ->
                val label = when (val key = group.key) {
                    is LangValue.Item -> data.title(key.ref)
                    else -> formatValue(key)
                }
                label to group.items.map { data.title(it) }
            }
        }
        assertEquals(
            listOf("written" to listOf("Test 1", "Test 2", "Test 3"), "oral" to listOf("Oral 1", "Oral 2", "Homework"), "Empty" to listOf("Untagged")),
            groups("pages(Assessment).group(it.kind)"),
        )
        assertEquals(
            listOf("Physics" to listOf("Test 1", "Test 2", "Oral 1", "Homework"), "Maths" to listOf("Test 3", "Oral 2")),
            groups("pages(Assessment).group(pages(Subject).filter(s -> s.subjectTag in it.tags()))"),
            "a row without a match is left out",
        )
        assertEquals(
            listOf("Physics" to listOf("Test 1", "Test 2", "Oral 1", "Homework"), "Maths" to listOf("Test 3", "Oral 2"), "“No subject”" to listOf("Untagged")),
            groups("pages(Assessment).group(pages(Subject).filter(s -> s.subjectTag in it.tags()) ?: \"No subject\")"),
        )
        val tagGroups = groups("pages(Assessment).group(it.tags())").map { it.first }
        assertEquals(listOf("“School”", "“physics”", "“maths”"), tagGroups, "a page is in the group of each of its tags; text keys ignore case")
        assertNull(Evaluator().evaluateQuery(analyze("pages(Assessment)").program!!, EvaluationScope(), data).first!!.groups)
    }

    @Test
    fun pagesPlusPagesKeepsEachPageOnceAndPagesWithoutTypeIsEveryPage() {
        val data = schoolData()
        assertEquals(num(8.0), evaluate("pages().count()", data), "every page: 2 subjects and 6 assessments")
        assertEquals(num(1.0), evaluate("pages().where(it.title() == \"Maths\").count()", data))
        assertEquals(num(4.0), evaluate("(children() + pages(Assessment).where(this.subjectTag in it.tags())).count()", data), "the 3 subpages are also tagged physics: each once")
        assertEquals(num(5.0), evaluate("(children() + pages(Assessment).where(\"maths\" in it.tags())).count()", data))
        assertEquals(num(3.0), evaluate("(children() + pages(Assessment).where(empty in it.tags())).count()", data), "an empty tag matches nothing")
        assertEquals(num(8.0), evaluate("(pages(Subject) + pages() + pages(Assessment)).count()", data))
        val titles = (evaluate("pages(Subject) + children()", data) as LangValue.Items).items
        assertEquals(titles.sortedBy { it.pageId.value }, titles, "ordered by page id")
        assertEquals(LangType.Items(setOf(LangFixture.subject, LangFixture.assessment)), analyze("pages(Subject) + children(Assessment)").resultType)
        assertNotNull(analyze("children() + 1").error, "pages only join pages")
        assertTrue(analyze("pages().count()").program!!.queryShape().readsAllPages)
        assertNull(analyze("pages()").program!!.queryShape().source, "pages() is no source of types")
    }

    @Test
    fun childrenInstancesGroupsAndGetProperty() {
        val data = schoolData()
        assertEquals(num(3.0), evaluate("children(Assessment).count()", data))
        assertEquals(num(2.0), evaluate("children().where(it.title() != \"Oral 1\").count()", data))
        val bookPage = PageId(LangFixture.uuid(4001))
        data.page(bookPage, "Dune", types = setOf(LangFixture.book), values = mapOf(LangFixture.bookDue to LangValue.Date("2026-12-01")))
        data.instance(bookPage, LangFixture.review, LangFixture.deadline, mapOf(LangFixture.deadlineDue to LangValue.Date("2026-11-01"), LangFixture.deadlineOwner to LangValue.Text("Mara")))
        data.group(bookPage, LangFixture.ka, mapOf(LangFixture.num to num(42.0)))
        assertEquals(num(1.0), evaluate("pages(Book).where(it.review.due < today()).count()", data))
        assertEquals(num(1.0), evaluate("pages(Deadline).where(it.owner == \"Mara\").count()", data), "instances are items")
        assertEquals(num(42.0), evaluate("pages(Book).max(it.ka.num)", data))
        assertEquals(num(42.0), evaluate("page(\"${bookPage.value}\").getProperty(\"${LangFixture.ka}\", \"${LangFixture.num}\")", data))
        assertEquals(LangValue.Date("2026-11-01"), evaluate("page(\"${bookPage.value}\").getProperty(\"${LangFixture.review}\", \"${LangFixture.deadlineDue}\")", data))
        assertEquals(LangValue.Text(bookPage.value), evaluate("page(\"${bookPage.value}\").id()", data))
        assertEquals(LangValue.Empty, evaluate("page(\"${LangFixture.uuid(9999)}\").title()", data), "a missing page is empty")
        val instance = ItemRef(bookPage, ValuePath.of(PathSegment.Property(LangFixture.review)), LangFixture.deadline)
        assertEquals("Dune", data.title(instance), "an instance's title is its page's")
    }

    @Test
    fun datesAndDateTimes() {
        val data = schoolData()
        assertEquals(LangValue.Checkbox(true), evaluate("date(\"2026-11-14\") < today()", data))
        assertEquals(LangValue.Checkbox(true), evaluate("today() == date(\"2026-11-15\")", data))
        assertTrue(same(LangValue.Date("2026-11-15"), LangValue.DateTime("2026-11-15T00:00:00Z")))
        assertEquals(-1, compareOrdered(LangValue.Date("2026-11-15"), LangValue.DateTime("2026-11-15T00:00:01Z")))
        assertEquals(0L, epochDayOf("1970-01-01"))
        assertEquals(20406L, epochDayOf("2025-11-14"))
        assertEquals(-1L, epochDayOf("1969-12-31"))
    }

    @Test
    fun numbersRoundAndFormatTheSameEverywhere() {
        val data = schoolData()
        assertEquals(num(3.0), evaluate("round(2.5)", data))
        assertEquals(num(-3.0), evaluate("round(-2.5)", data))
        assertEquals(num(1.2), evaluate("round(1.234, 1)", data))
        assertEquals("0.33", formatNumber(1.0 / 3.0))
        assertEquals("-0.01", formatNumber(-0.005))
        assertEquals("2", formatNumber(2.0))
        assertEquals("1234567.89", formatNumber(1234567.891))
        assertEquals("0", formatNumber(-0.001))
        assertEquals("Yes", formatValue(LangValue.Checkbox(true)))
        assertEquals("3 pages", formatValue(LangValue.Items(List(3) { ItemRef(PageId(LangFixture.uuid(it))) })))
        assertEquals("“a”, 2", formatValue(LangValue.ListValue(listOf(LangValue.Text("a"), num(2.0)))))
    }

    @Test
    fun checkedProgramsKnowWhatTheyRead() {
        val analysis = analyze("pages(Assessment).where(it.grade > 1 && today() > date(\"2020-01-01\")).count()")
        assertNotNull(analysis.program)
        assertTrue(analysis.program!!.readsToday)
        assertTrue(!analyze("pages(Assessment).count()").program!!.readsToday)
    }
}
