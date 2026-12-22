package io.hiki.core.lang

import io.hiki.core.lang.LangFixture.analyze
import io.hiki.core.lang.LangFixture.context
import io.hiki.core.lang.LangFixture.error
import io.hiki.core.lang.LangFixture.errorRange
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.properties.TypeRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Every error message of the mockup's hiki-lang.js has a case (D3.9), plus the ones the docs added. */
class LanguageMessagesTest {
    private val noThis = context(thisTypes = null)

    @Test
    fun syntaxErrors() {
        assertEquals("Missing closing quote", error("\"abc"))
        assertEquals("Missing closing `", error("this.`due"))
        assertEquals("Unexpected “#”", error("1 # 2"))
        assertEquals("Expected a name after “val”", error("val = 3"))
        assertEquals("Expected “=” after “val x”", error("val x 3"))
        assertEquals("The last line must be the value to compute, not a “val”", error("val x = 1"))
        assertEquals("An empty block", error("{ }"))
        assertEquals("Empty formula", error("// only a comment"))
        assertEquals("“val” must come before the value it’s used in", error("1\nval x = 2"))
        assertEquals("“x = …” must come before the value it’s used in", error("1\nx = 2"))
        assertEquals("Unexpected “2”: missing an operator?", error("1 2"))
        assertEquals("Write the condition in brackets: if (…)", error("if true 1 else 2"))
        assertEquals("Missing “)” after the condition", error("if (true 1 else 2"))
        assertEquals("An “if” needs an “else”", error("if (true) 1"))
        assertEquals("Did you mean “==”? A single “=” only names a value", error("1 = 2"))
        assertEquals("Expected a property or function after “.”", error("this."))
        assertEquals("Missing “)”", error("round(1"))
        assertEquals("The formula ends too early", error("1 +"))
        assertEquals("Unexpected “)”", error(")"))
        assertEquals("Missing “}”", error("{ 1"))
        assertEquals(
            "A named element (“s -> …”) only works as the argument of a method like .filter(…)",
            error("s -> 1"),
        )
    }

    @Test
    fun theSingleEqualsHintCarriesTheSuggestion() {
        val analysis = analyze("pages(Assessment).where(it.grade = 2)")
        assertEquals("==", analysis.error?.suggestion)
        assertEquals(SourceRange(33, 34), analysis.error?.range)
    }

    @Test
    fun namesAndScope() {
        assertEquals(
            "These pages have no type: only .tags() and .title(). Use children(Type) for a type’s properties.",
            error("children().where(it.grade > 1).count()"),
        )
        assertEquals("Unknown property “grde” on Assessment. Did you mean “grade”?", error("pages(Assessment).where(it.grde > 1).count()"))
        assertEquals("“due” is on Book and Task: write it.Book.due", error("pages(Book, Task).where(it.due > today()).count()"))
        assertEquals(
            "A formula can’t use its own property “grade”",
            error("pages(Assessment).avg(it.grade)", context(thisTypes = setOf(LangFixture.assessment), editing = LangFixture.grade)),
        )
        assertEquals("“x” is already defined", error("val x = 1\nval x = 2\nx"))
        assertEquals("“rows” is already defined", error("val rows = 1\nrows", context(predefined = mapOf("rows" to LangType.Items(emptySet())))))
        assertEquals("There is no “this” page here", error("this.grade", noThis))
        assertEquals("“it” is the element inside .where(…), .avg(…) and the like", error("it.grade"))
        assertEquals(
            "“grade” is both a property of each Assessment and a val: write it.grade or rename the val",
            error("val grade = 1\npages(Assessment).where(grade > 1).count()"),
        )
        assertEquals("“Subject” is a type: use pages(Subject)", error("Subject"))
        assertEquals("“Subject” is a type: use pages(Subject)", error("Subject(1)"))
        assertEquals("Unknown name “writtenWeight”. Did you mean “this.writtenWeight”?", error("writtenWeight"))
        assertEquals("Unknown name “tsts”. Did you mean “tests”?", error("val tests = 1\ntsts"))
        assertEquals("Unknown name “zzz”.", error("zzz"))
        assertEquals("Number has no properties", error("1.grade"))
        assertEquals("“isbn” was removed from Book", error("pages(Book).where(it.isbn == \"x\").count()"))
        assertEquals("“title” is a method: write it.title()", error("pages(Book).where(it.title == \"x\").count()"))
        assertEquals("“tags” is a method: write this.tags()", error("\"a\" in this.tags"))
    }

    @Test
    fun namedLambdaElements() {
        assertEquals(
            "Unknown name “subjectTag”. Did you mean “s.subjectTag”?",
            error("pages(Assessment).group(pages(Subject).filter(s -> subjectTag in it.tags()))", context(place = FormulaPlace.Query)),
        )
        assertEquals("“s” is already defined", error("val s = 1\npages(Subject).filter(s -> s.name == \"x\").count()"))
        assertEquals("“Book” is a type; name the element differently", error("pages(Subject).filter(Book -> true).count()"))
    }

    @Test
    fun methods() {
        assertEquals("Unknown function “.wher(…)”. Did you mean “where”?", error("pages(Book).wher(true)"))
        assertEquals("“.count()” takes nothing", error("pages(Book).count(1)"))
        assertEquals("“.sort(…)” needs a property, e.g. .sort(desc(it.grade))", error("pages(Book).sort()"))
        assertEquals("“.where(…)” needs a condition, e.g. it.kind == \"oral\"", error("pages(Book).where()"))
        assertEquals("“.avg(…)” needs a property, e.g. .avg(it.grade)", error("pages(Assessment).avg()"))
        assertEquals(
            "“.where(…)” needs a yes/no condition, not Number, e.g. it.kind == \"oral\"",
            error("pages(Assessment).where(it.grade).count()"),
        )
        assertEquals("“.avg(…)” needs numbers; this is Text", error("pages(Assessment).avg(it.test)"))
        assertEquals("“.avg()” needs numbers; this is List of Text", error("pages(Assessment).test.avg()"))
        assertEquals("“.where(…)” works on a list of pages, e.g. pages(Assessment).where(…)", error("this.writtenWeight.where(true)"))
        assertEquals("“.title()” takes nothing", error("this.title(1)"))
        assertEquals("“.title()” works on a page; this is Number", error("this.writtenWeight.title()"))
        assertEquals("Sort by a single value; this is List of Text", error("pages(Book).sort(it.tags()).count()"))
    }

    @Test
    fun functions() {
        assertEquals("desc(…) only works in .sort(…)", error("desc(1)"))
        assertEquals("desc(…) only works in .sort(…)", error("pages(Book).where(desc(it.pages)).count()"))
        assertEquals("pages(…) needs a type, e.g. pages(Assessment)", error("pages(1)"))
        assertEquals("pages(…) needs a type, e.g. pages(Assessment)", error("pages(\"Book\")"))
        assertEquals("Unknown type “Assesment”. Did you mean “Assessment”?", error("pages(Assesment)"))
        assertEquals("children(…) takes one type", error("children(Book, Task)"))
        assertEquals("avg(…) needs one list, e.g. avg(pages(Subject).grade)", error("avg()"))
        assertEquals("avg(…) needs a list; this is Number", error("avg(1)"))
        assertEquals("avg(…) needs numbers; this is List of Text", error("avg(pages(Assessment).test)"))
        assertEquals("round(…) needs a number; this is Text", error("round(\"a\")"))
        assertEquals("round(x, digits) needs a number", error("round()"))
        assertEquals("today() takes nothing", error("today(1)"))
        assertEquals("date(…) needs a date like \"2026-12-31\"", error("date(\"2026-13-01\")"))
        assertEquals("date(…) needs a date like \"2026-12-31\"", error("date(\"2027-02-29\")"))
        assertEquals("Unknown function “foo(…)”.", error("foo()"))
        assertEquals("Unknown function “rond(…)”. Did you mean “round”?", error("rond(1)"))
        assertEquals("page(…) needs a page id in quotes", error("page(\"Physics\")"))
        assertEquals("There is no “this” page here", error("children(Book)", noThis))
    }

    @Test
    fun operators() {
        assertEquals("Can’t negate Text", error("-\"a\""))
        assertEquals("“!” needs a yes/no value; this is Number", error("!1"))
        assertEquals("“if” needs a yes/no condition; this is Number", error("if (1) 2 else 3"))
        assertEquals("Both branches must give the same kind of value (Number vs Text)", error("if (true) 2 else \"a\""))
        assertEquals("Can’t use “-” with Text", error("\"a\" - 1"))
        assertEquals("Can’t use “*” with Checkbox", error("2 * true"))
        assertEquals(
            "“&&” needs yes/no values; this is Number. For a fallback when a value is empty, use “?:”",
            error("1 && true"),
        )
        assertEquals("“||” needs yes/no values; this is Number", error("true or 1"))
        assertEquals("The default after “?:” must be the same kind of value (Number vs Text)", error("1 ?: \"a\""))
        assertEquals("List of Text can’t contain Number", error("1 in this.tags()"))
        assertEquals("“in” needs a list or text on the right, e.g. \"school\" in it.tags()", error("1 in 2"))
        assertEquals("“!in” needs a list or text on the right, e.g. \"school\" !in it.tags()", error("1 !in 2"))
        assertEquals("Can’t compare Number with Text", error("1 == \"a\""))
        assertEquals("“<” compares numbers or dates", error("\"a\" < \"b\""))
        assertEquals("“>=” compares numbers or dates", error("today() >= 1"))
    }

    @Test
    fun selectLiteralsAreCheckedAgainstTheChoices() {
        val analysis = analyze("pages(Assessment).where(it.kind == \"wirtten\").count()")
        assertEquals("“wirtten” isn’t a choice of kind (written, oral)", analysis.error?.message)
        assertEquals("\"written\"", analysis.error?.suggestion)
        assertEquals("“oralx” isn’t a choice of kind (written, oral)", error("pages(Assessment).where(\"oralx\" == it.kind).count()"))
        assertNull(analyze("pages(Assessment).where(it.kind != \"oral\").count()").error)
    }

    @Test
    fun resultTypesPerPlace() {
        val query = context(thisTypes = setOf(LangFixture.subject), place = FormulaPlace.Query)
        assertEquals("A query must give pages, e.g. pages(Book).where(…); this gives Number", error("1", query))
        assertNull(analyze("pages(Assessment).where(it.grade > 2)", query).error)
        val computed = context(thisTypes = setOf(LangFixture.subject), place = FormulaPlace.Computed)
        val pagesError = analyze("pages(Assessment)", computed).error!!
        assertEquals("A formula can’t give a list of pages here; add .count() for how many", pagesError.message)
        assertEquals(".count()", pagesError.suggestion)
        assertEquals("A formula can’t give a page or a group here; this gives Subject page", error("this", computed))
        assertNull(analyze("pages(Assessment).grade", computed).error, "a list of values is fine")
        assertNull(analyze("this.tags()", computed).error)
        val footer = context(place = FormulaPlace.FooterCustom, predefined = mapOf("rows" to LangType.Items(setOf(LangFixture.assessment))))
        assertNull(analyze("rows", footer).error, "a footer shows a count of pages")
        assertNull(analyze("rows.avg(it.grade)", footer).error)
        val inline = context(thisTypes = setOf(LangFixture.subject), place = FormulaPlace.InlineFormula)
        assertTrue(error("pages(Book)", inline).startsWith("A formula can’t give a list of pages"))
    }

    @Test
    fun duplicateTypeNamesFromSyncAreAnError() {
        val clash = TypeRegistry(LangFixture.types + TypeDefinition(TypeId(LangFixture.uuid(9)), "Book"), LangFixture.properties)
        val clashContext = context(schema = LangSchema(clash))
        assertEquals("Two types are called Book: rename one of them", error("pages(Book)", clashContext))
    }

    @Test
    fun getProperty() {
        val physics = LangFixture.physics.value
        assertEquals(LangType.Number, LangFixture.type("page(\"$physics\").getProperty(\"${LangFixture.writtenWeight}\")"))
        assertEquals(LangType.Number, LangFixture.type("page(\"$physics\").getProperty(\"${LangFixture.ka}\", \"${LangFixture.num}\")"))
        assertEquals(LangType.Date, LangFixture.type("page(\"$physics\").getProperty(\"${LangFixture.review}\", \"${LangFixture.deadlineDue}\")"))
        assertEquals("No property has the id “nope”", error("page(\"$physics\").getProperty(\"nope\")"))
        assertEquals("“isbn” was removed", error("page(\"$physics\").getProperty(\"${LangFixture.removed}\")"))
        assertEquals("“num” is a subproperty: start with its group’s id", error("page(\"$physics\").getProperty(\"${LangFixture.num}\")"))
        assertEquals("“grade” isn’t inside the property before it", error("page(\"$physics\").getProperty(\"${LangFixture.ka}\", \"${LangFixture.grade}\")"))
        assertEquals("“.getProperty(…)” needs property ids in quotes", error("this.getProperty(1)"))
        assertEquals("“.getProperty(…)” needs a property id", error("this.getProperty()"))
    }

    @Test
    fun errorRangesPointAtTheCulprit() {
        assertEquals(SourceRange(27, 31), errorRange("pages(Assessment).where(it.grde > 1).count()"))
        assertEquals(SourceRange(6, 15), errorRange("pages(Assesment)"))
        assertEquals(SourceRange(0, 3), errorRange("zzz"))
    }

    @Test
    fun didYouMeanIsWithinTwoEditsAndIgnoresCase() {
        assertEquals("grade", closest("GRADE", listOf("grade", "kind")))
        assertEquals("grade", closest("grda", listOf("grade", "kind")))
        assertNull(closest("xyzzy", listOf("grade", "kind")))
    }
}
