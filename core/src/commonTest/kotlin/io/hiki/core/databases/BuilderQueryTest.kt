package io.hiki.core.databases

import io.hiki.core.lang.BuiltinFunction
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.FunctionInfo
import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.Keyword
import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.hikiLanguage
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** D2: the builder's subset, both directions, and the round trip `fromAst(toCode(q)) == q`. */
class BuilderQueryTest {
    private val registry = LangFixture.registry
    private val queryContext = LangFixture.context(thisTypes = setOf(LangFixture.subject), place = FormulaPlace.Query)
    private val assessment = LangFixture.assessment
    private val grade = FieldRef.Property(assessment, listOf(LangFixture.grade))
    private val kind = FieldRef.Property(assessment, listOf(LangFixture.kind))
    private val test = FieldRef.Property(assessment, listOf(LangFixture.test))
    private val bookDue = FieldRef.Property(LangFixture.book, listOf(LangFixture.bookDue))
    private val subjectTag = FieldRef.Property(LangFixture.subject, listOf(LangFixture.subjectTag))

    private fun read(text: String): BuilderQuery? {
        val analysis = LangFixture.language.analyze(text, queryContext)
        val program = assertNotNull(analysis.program, "`$text`: ${analysis.error}")
        return BuilderQuery.fromAst(program, registry)
    }

    @Test
    fun theMockupsQuery() {
        val text = """
            pages(Assessment)
              .where("school" in it.tags() && this.subjectTag in it.tags())
              .sort(desc(it.grade), it.title())
              .group(it.kind)
        """.trimIndent()
        val expected = BuilderQuery(
            sources = listOf(assessment),
            conditions = listOf(
                Condition(FieldRef.Tags, ConditionOp.Has, Operand.Literal(LangValue.Text("school"))),
                Condition(FieldRef.Tags, ConditionOp.Has, Operand.ThisField(subjectTag)),
            ),
            group = GroupKey.Field(kind),
            sorts = listOf(SortKey(grade, descending = true), SortKey(FieldRef.Title)),
        )
        assertEquals(expected, read(text))
        assertEquals(text, expected.toCode(registry, setOf(LangFixture.subject)))
    }

    @Test
    fun representableForms() {
        fun only(condition: Condition) = BuilderQuery(listOf(assessment), listOf(condition))
        assertEquals(only(Condition(grade, ConditionOp.Is, Operand.Literal(LangValue.Number(2.0)))), read("pages(Assessment).where(it.grade == 2)"))
        assertEquals(only(Condition(grade, ConditionOp.IsNot, Operand.Literal(LangValue.Number(-1.5)))), read("pages(Assessment).where(it.grade != -1.5)"))
        assertEquals(only(Condition(grade, ConditionOp.Greater, Operand.Literal(LangValue.Number(2.0)))), read("pages(Assessment).where(grade > 2)"), "bare shorthand")
        assertEquals(only(Condition(grade, ConditionOp.Less, Operand.Literal(LangValue.Number(2.0)))), read("pages(Assessment).where(2 > it.grade)"), "flipped")
        assertEquals(only(Condition(grade, ConditionOp.AtLeast, Operand.Literal(LangValue.Number(2.0)))), read("pages(Assessment).where(it.grade >= 2)"))
        assertEquals(only(Condition(grade, ConditionOp.AtMost, Operand.Literal(LangValue.Number(2.0)))), read("pages(Assessment).where(it.grade <= 2)"))
        assertEquals(only(Condition(grade, ConditionOp.IsEmpty)), read("pages(Assessment).where(it.grade == null)"))
        assertEquals(only(Condition(grade, ConditionOp.IsNotEmpty)), read("pages(Assessment).where(it.grade != empty)"))
        assertEquals(only(Condition(test, ConditionOp.Contains, Operand.Literal(LangValue.Text("x")))), read("pages(Assessment).where(\"x\" in it.test)"))
        assertEquals(only(Condition(FieldRef.Tags, ConditionOp.HasNot, Operand.Literal(LangValue.Text("x")))), read("pages(Assessment).where(\"x\" !in it.tags())"))
        assertEquals(only(Condition(FieldRef.Title, ConditionOp.Contains, Operand.Literal(LangValue.Text("Test")))), read("pages(Assessment).where(\"Test\" in it.title())"))
        assertEquals(
            only(Condition(kind, ConditionOp.Is, Operand.Literal(LangValue.Choice(LangFixture.oral.id, "oral")))),
            read("pages(Assessment).where(it.kind == \"oral\")"),
            "selects by choice id",
        )
        assertEquals(
            BuilderQuery(listOf(LangFixture.book), listOf(Condition(bookDue, ConditionOp.Greater, Operand.Today))),
            read("pages(Book).where(it.due > today())"),
        )
        assertEquals(
            BuilderQuery(listOf(LangFixture.book), listOf(Condition(bookDue, ConditionOp.Less, Operand.Literal(LangValue.Date("2026-12-31"))))),
            read("pages(Book).where(it.due < date(\"2026-12-31\"))"),
        )
        assertEquals(
            BuilderQuery(listOf(LangFixture.task), listOf(Condition(FieldRef.Property(LangFixture.task, listOf(LangFixture.taskDone)), ConditionOp.Is, Operand.Literal(LangValue.Checkbox(true))))),
            read("pages(Task).where(it.done == true)"),
        )
        assertEquals(
            BuilderQuery(listOf(LangFixture.book, LangFixture.task), listOf(Condition(bookDue, ConditionOp.IsNotEmpty))),
            read("pages(Book, Task).where(it.Book.due != null)"),
        )
        assertEquals(
            BuilderQuery(listOf(LangFixture.book, LangFixture.task), listOf(Condition(bookDue, ConditionOp.IsNotEmpty))),
            read("pages(Book, Task).where(Book.due != null)"),
        )
        assertEquals(
            BuilderQuery(listOf(LangFixture.task, LangFixture.deadline), listOf(Condition(FieldRef.Shared("text", "owner"), ConditionOp.Is, Operand.Literal(LangValue.Text("Mara"))))),
            read("pages(Task, Deadline).where(it.owner == \"Mara\")"),
        )
        assertEquals(
            BuilderQuery(listOf(LangFixture.book), listOf(Condition(FieldRef.Property(LangFixture.book, listOf(LangFixture.ka, LangFixture.num)), ConditionOp.Greater, Operand.Literal(LangValue.Number(1.0))))),
            read("pages(Book).where(it.ka.num > 1)"),
        )
        assertEquals(
            BuilderQuery(listOf(LangFixture.book), listOf(Condition(FieldRef.Property(LangFixture.book, listOf(LangFixture.review, LangFixture.deadlineDue)), ConditionOp.Less, Operand.Today))),
            read("pages(Book).where(it.review.due < today())"),
        )
        assertEquals(
            BuilderQuery(listOf(assessment), listOf(Condition(grade, ConditionOp.Greater, Operand.Literal(LangValue.Number(1.0))), Condition(grade, ConditionOp.Less, Operand.Literal(LangValue.Number(5.0))))),
            read("pages(Assessment).where(it.grade > 1).where(it.grade < 5)"),
            "several wheres mean and",
        )
        assertEquals(read("pages(Assessment).where(it.grade > 1 && it.grade < 5)"), read("pages(Assessment).where(it.grade > 1 and it.grade < 5)"))
        assertEquals(BuilderQuery(listOf(assessment)), read("pages(Assessment)"))
        assertEquals(BuilderQuery(listOf(assessment), group = GroupKey.Tags), read("pages(Assessment).group(it.tags())"))
        assertEquals(BuilderQuery(listOf(assessment), conditions = listOf(Condition(grade, ConditionOp.IsEmpty))), read("pages(Assessment).filter(it.grade == null)"))
    }

    /** Decided 2026-11-25: the row sort goes before `.group`, the group sort after it. */
    @Test
    fun rowAndGroupSorts() {
        val byKind = GroupKey.Field(kind)
        val query = BuilderQuery(
            listOf(assessment),
            group = byKind,
            sorts = listOf(SortKey(grade)),
            groupOrder = GroupOrder(GroupOrderBy.Total(GroupTotal.Average, grade), descending = true),
        )
        val code = "pages(Assessment)\n  .sort(it.grade)\n  .group(it.kind)\n  .sort(desc(it.avg(it.grade)))"
        assertEquals(code, query.toCode(registry))
        assertEquals(query, read(code))
        assertEquals(BuilderQuery(listOf(assessment), group = byKind, groupOrder = GroupOrder(GroupOrderBy.Count)), read("pages(Assessment).group(it.kind).sort(asc(it.count()))"))
        assertEquals(BuilderQuery(listOf(assessment), group = byKind, groupOrder = GroupOrder(GroupOrderBy.Key, true)), read("pages(Assessment).group(it.kind).sort(desc(it.key))"))
        // Without a group the group order isn't printed.
        assertEquals("pages(Assessment)", BuilderQuery(listOf(assessment), groupOrder = GroupOrder(GroupOrderBy.Count)).toCode(registry))
    }

    @Test
    fun groupByMatchingPage() {
        val plain = GroupKey.MatchingPage(LangFixture.subject, LangFixture.subjectTag)
        assertEquals(BuilderQuery(listOf(assessment), group = plain), read("pages(Assessment).group(pages(Subject).filter(s -> s.subjectTag in it.tags()))"))
        assertEquals(
            BuilderQuery(listOf(assessment), group = plain.copy(fallback = "No subject")),
            read("pages(Assessment).group(pages(Subject).filter(x -> x.subjectTag in it.tags()) ?: \"No subject\")"),
        )
        assertEquals(
            "pages(Assessment)\n  .group(pages(Subject).filter(s -> s.subjectTag in it.tags()) ?: \"No subject\")",
            BuilderQuery(listOf(assessment), group = plain.copy(fallback = "No subject")).toCode(registry),
        )
    }

    @Test
    fun textOnlyForms() {
        val textOnly = listOf(
            "pages(Assessment).where(it.grade > 1 || it.grade < 0)",
            "pages(Assessment).where(!(it.grade > 1))",
            "val tests = pages(Assessment)\ntests",
            "pages(Assessment) // a comment",
            "pages(Assessment).sort(it.grade).where(it.grade > 1)",
            // Group filters (2026-11-25) are a language feature: the builder leaves them to the text.
            "pages(Assessment).group(it.kind).where(it.count() > 1)",
            "pages(Assessment).group(it.kind).where(it.key == \"oral\").sort(it.count())",
            "pages(Assessment).group(it.kind).sort(it.count()).where(it.avg(grade) > 1)",
            "pages(Assessment).group(it.kind).sort(it.count(), it.key)",
            "pages(Assessment).group(it.kind).sort(it.count() + 1)",
            "pages(Assessment).group(it.kind).sort(it.avg(it.grade * 2))",
            "pages(Assessment).where(it.grade * 2 > 3)",
            "pages(Assessment).where(it.grade > this.writtenWeight * 2)",
            "pages(Assessment).where(a -> a.grade > 1)",
            "pages(Assessment).where(if (true) it.grade > 1 else false)",
            "pages(Assessment).where(it.grade > pages(Assessment).avg(it.grade))",
            "pages(Assessment).group(it.grade ?: 0)",
            "pages(Assessment).sort(it.grade * 2)",
            "pages(Assessment).where(\"x\" !in it.test)",
            "pages(Assessment).where(it.grade == it.grade)",
            "children(Assessment)",
            "{ pages(Assessment) }",
            "pages(Assessment).where(true)",
        )
        for (text in textOnly) assertNull(read(text), text)
    }

    /** D2.3, G19: on a host without the property, `this.f` reads as empty, nothing matches, and the result says so. */
    @Test
    fun thisOnHostsWithAndWithoutTheProperty() {
        val text = "pages(Assessment).where(this.subjectTag in it.tags())"
        val inbox = LangFixture.context(thisTypes = emptySet(), place = FormulaPlace.Query)
        val analysis = LangFixture.language.analyze(text, inbox)
        val program = assertNotNull(analysis.program, analysis.error.toString())
        assertEquals(listOf("subjectTag"), program.unboundThis)
        assertEquals("This page has no “subjectTag”, so nothing matches here", analysis.diagnostics.single().message)
        assertEquals(io.hiki.core.lang.Severity.Warning, analysis.diagnostics.single().severity)
        assertEquals(io.hiki.core.lang.SourceRange(29, 39), analysis.diagnostics.single().range)
        assertEquals(BuilderQuery(listOf(assessment), listOf(Condition(FieldRef.Tags, ConditionOp.Has, Operand.ThisField(subjectTag)))), BuilderQuery.fromAst(program, registry))
        val data = LangFixture.schoolData()
        val inboxPage = io.hiki.core.model.PageId(LangFixture.uuid(5000))
        data.page(inboxPage, "Inbox")
        val (result, _) = io.hiki.core.lang.Evaluator().evaluateQuery(program, io.hiki.core.lang.EvaluationScope(io.hiki.core.lang.ItemRef(inboxPage)), data)
        assertEquals(emptyList(), result!!.items)
        val onPhysics = LangFixture.language.analyze(text, queryContext).program!!
        assertEquals(emptyList(), onPhysics.unboundThis)
        val (physicsResult, _) = io.hiki.core.lang.Evaluator().evaluateQuery(onPhysics, io.hiki.core.lang.EvaluationScope(io.hiki.core.lang.ItemRef(LangFixture.physics, typeId = LangFixture.subject)), data)
        assertEquals(4, physicsResult!!.items.size)
        // Outside queries an unknown this-property stays an error.
        assertEquals("Unknown property “grade” on Subject.", LangFixture.error("this.grade"))
    }

    @Test
    fun printingUsesTheSyntaxTables() {
        val words = HIKI_SYNTAX.copy(
            keywords = HIKI_SYNTAX.keywords + mapOf(Keyword.And to listOf("and"), Keyword.Null to listOf("nothing")),
            functions = HIKI_SYNTAX.functions + (BuiltinFunction.Pages to FunctionInfo("all", "All pages of a type")),
        )
        val query = BuilderQuery(listOf(assessment), listOf(Condition(grade, ConditionOp.IsEmpty), Condition(FieldRef.Tags, ConditionOp.Has, Operand.Literal(LangValue.Text("x")))))
        val code = assertNotNull(query.toCode(registry, syntax = words))
        assertEquals("all(Assessment)\n  .where(it.grade == nothing and \"x\" in it.tags())", code)
        val program = assertNotNull(hikiLanguage(words).analyze(code, queryContext).program)
        assertEquals(query, BuilderQuery.fromAst(program, registry))
    }

    @Test
    fun unprintableValues() {
        assertNull(BuilderQuery(listOf(assessment), listOf(Condition(test, ConditionOp.Is, Operand.Literal(LangValue.Text("a\"b"))))).toCode(registry))
        assertNull(BuilderQuery(listOf(LangFixture.deadline), listOf(Condition(FieldRef.Property(LangFixture.deadline, listOf(LangFixture.deadlineDue), holder = listOf(LangFixture.review)), ConditionOp.IsEmpty))).toCode(registry))
        assertNull(BuilderQuery(emptyList()).toCode(registry))
        assertEquals("0.1", numberLiteral(0.1))
        assertEquals("-2.5", numberLiteral(-2.5))
        assertEquals("123456789012", numberLiteral(123456789012.0))
    }

    @Test
    fun aRelabelledChoicePrintsItsCurrentLabel() {
        val query = BuilderQuery(listOf(assessment), listOf(Condition(kind, ConditionOp.Is, Operand.Literal(LangValue.Choice(LangFixture.oral.id, "old label")))))
        assertEquals("pages(Assessment)\n  .where(it.kind == \"oral\")", query.toCode(registry))
    }

    @Test
    fun operatorsPerFieldKind() {
        assertEquals(listOf(ConditionOp.Contains, ConditionOp.Is), operatorsFor(FieldRef.Title, registry))
        assertEquals(ConditionOp.Has, operatorsFor(FieldRef.Tags, registry).first())
        assertEquals(ConditionOp.Is, operatorsFor(grade, registry).first())
        assertEquals(listOf(ConditionOp.Is, ConditionOp.IsNot, ConditionOp.IsEmpty, ConditionOp.IsNotEmpty), operatorsFor(kind, registry))
        assertEquals(FieldKind.Date, fieldKind(bookDue, registry))
        assertEquals(FieldKind.Text, fieldKind(FieldRef.Shared("text", "owner"), registry))
    }

    /** `fromAst(toCode(q)) == q` for random builder queries (D2.6). */
    @Test
    fun roundTripOverRandomBuilderQueries() {
        val random = Random(42)
        val types = listOf(assessment, LangFixture.book, LangFixture.task, LangFixture.subject)
        repeat(400) { round ->
            val sources = types.shuffled(random).take(random.nextInt(1, 3))
            val fields = buildList {
                add(FieldRef.Title)
                add(FieldRef.Tags)
                for (typeId in sources) for (property in registry.liveDefinitions(typeId)) {
                    if (property.isGroup || property.valueType is io.hiki.core.model.ValueType.TypeRef) continue
                    val path = registry.propertyChain(property.id).map { it.id }
                    add(FieldRef.Property(typeId, path))
                }
            }
            val conditions = List(random.nextInt(0, 4)) {
                val field = fields[random.nextInt(fields.size)]
                val op = operatorsFor(field, registry).let { it[random.nextInt(it.size)] }
                Condition(field, op, randomOperand(field, op, random))
            }
            val group = when (random.nextInt(4)) {
                0 -> null
                1 -> GroupKey.Tags
                2 -> GroupKey.Field(fields.filter { it != FieldRef.Tags }.random(random))
                else -> GroupKey.MatchingPage(LangFixture.subject, LangFixture.subjectTag, if (random.nextBoolean()) "None" else null)
            }
            val sorts = List(random.nextInt(0, 3)) { SortKey(fields.filter { it != FieldRef.Tags }.random(random), random.nextBoolean()) }
            // The group sort (2026-11-25): by key, count, or a total of a number (or, for min/max, a date) field.
            val groupOrder = if (group == null || random.nextInt(3) == 0) null else {
                val total = GroupTotal.entries.random(random)
                val totals = fields.filter { field ->
                    val fieldKind = fieldKind(field, registry)
                    fieldKind == FieldKind.Number || (fieldKind == FieldKind.Date && (total == GroupTotal.Min || total == GroupTotal.Max))
                }
                val by = when (random.nextInt(3)) {
                    0 -> GroupOrderBy.Key
                    1 -> GroupOrderBy.Count
                    else -> if (totals.isEmpty()) GroupOrderBy.Count else GroupOrderBy.Total(total, totals.random(random))
                }
                GroupOrder(by, random.nextBoolean())
            }
            val query = BuilderQuery(sources, conditions, group, sorts, groupOrder)
            val code = assertNotNull(query.toCode(registry, setOf(LangFixture.subject)), "round $round: $query")
            val analysis = LangFixture.language.analyze(code, queryContext)
            val program = assertNotNull(analysis.program, "round $round: `$code`: ${analysis.error}")
            assertEquals(query, BuilderQuery.fromAst(program, registry), "round $round: `$code`")
        }
    }

    private fun randomOperand(field: FieldRef, op: ConditionOp, random: Random): Operand {
        if (op == ConditionOp.IsEmpty || op == ConditionOp.IsNotEmpty) return Operand.None
        if (field == FieldRef.Tags) return if (random.nextBoolean()) Operand.Literal(LangValue.Text("t${random.nextInt(9)}")) else Operand.ThisField(subjectTag)
        return when (fieldKind(field, registry)) {
            FieldKind.Number -> Operand.Literal(LangValue.Number(random.nextInt(-500, 500) / 10.0))
            FieldKind.Date -> if (random.nextBoolean()) Operand.Today else Operand.Literal(LangValue.Date("2026-0${random.nextInt(1, 10)}-1${random.nextInt(0, 10)}"))
            FieldKind.Checkbox -> Operand.Literal(LangValue.Checkbox(random.nextBoolean()))
            FieldKind.Select -> {
                val choices = (registry.property((field as FieldRef.Property).path.last())!!.valueType as io.hiki.core.model.ValueType.Select).choices
                val choice = choices.random(random)
                Operand.Literal(LangValue.Choice(choice.id, choice.label))
            }
            FieldKind.Text, FieldKind.Title -> if (random.nextInt(4) == 0 && op != ConditionOp.Contains) Operand.ThisField(FieldRef.Property(LangFixture.subject, listOf(LangFixture.subjectName))) else Operand.Literal(LangValue.Text("v${random.nextInt(99)}"))
            else -> Operand.None
        }
    }
}
