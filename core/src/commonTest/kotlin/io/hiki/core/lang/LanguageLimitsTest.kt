package io.hiki.core.lang

import io.hiki.core.lang.LangFixture.analyze
import io.hiki.core.lang.LangFixture.error
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.properties.TypeRegistry
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Sandbox limits (D3.6), the tokenizer, syntax as data, and determinism across platforms (D3.9). Runs on JVM and wasmJs. */
class LanguageLimitsTest {
    @Test
    fun deepNestingIsAnErrorNotAStackOverflow() {
        assertTrue(error("(".repeat(3_000) + "1" + ")".repeat(3_000)).startsWith("This formula is nested too deeply"))
        assertTrue(error("{".repeat(2_000) + "1" + "}".repeat(2_000)).startsWith("This formula is nested too deeply"))
        assertTrue(error("!".repeat(3_000) + "true").startsWith("This formula is nested too deeply"))
        assertTrue(error("-".repeat(3_000) + "1").startsWith("This formula is nested too deeply"))
        assertTrue(error("round(".repeat(1_000) + "1" + ")".repeat(1_000)).startsWith("This formula is nested too deeply"))
        assertTrue(error("1" + " + 1".repeat(1_000)).startsWith("This formula is nested too deeply"))
        assertTrue(error("this" + ".a".repeat(2_000)).startsWith("This formula is nested too deeply"))
        // Within the limits nesting works.
        assertEquals(null, analyze("(".repeat(40) + "1" + ")".repeat(40)).error)
        assertEquals(null, analyze("1" + " + 1".repeat(200)).error)
    }

    @Test
    fun longSourcesAreRefused() {
        val long = "1" + " ".repeat(LanguageLimits.MAX_SOURCE_LENGTH)
        assertEquals("This formula is too long (10001 characters; at most 10000)", error(long))
        // Completion and colouring stay linear and never throw on hostile text.
        val noise = buildString { val random = Random(7); repeat(9_000) { append("()\"{}.,!&|<=>+-*/?:abc 12`\n#"[random.nextInt(28)]) } }
        LangFixture.language.tokenize(noise, LangFixture.subjectContext)
        LangFixture.language.analyze(noise, LangFixture.subjectContext)
        LangFixture.language.complete(noise, noise.length / 2, LangFixture.subjectContext, manual = true)
    }

    private fun bigData(pages: Int): FakeData {
        val data = FakeData("2026-11-15")
        repeat(pages) { index ->
            data.page(PageId(LangFixture.uuid(10_000 + index)), "A$index", types = setOf(LangFixture.assessment), values = mapOf(LangFixture.grade to LangValue.Number(index % 6.0)))
        }
        return data
    }

    @Test
    fun theStepLimitStopsRunawayFormulas() {
        val program = analyze("pages(Assessment).where(pages(Assessment).where(it.grade > 2).count() > 0).count()").program!!
        val result = Evaluator(EvaluationLimits(maxSteps = 50_000)).evaluate(program, EvaluationScope(), bigData(500))
        assertEquals(EvaluationResult.Failure("This formula takes too long", null), result)
        val small = Evaluator().evaluate(program, EvaluationScope(), bigData(20))
        assertEquals(EvaluationResult.Value(LangValue.Number(20.0)), small)
    }

    @Test
    fun listAndTextLimits() {
        val data = bigData(50)
        val list = Evaluator(EvaluationLimits(maxListSize = 10)).evaluate(analyze("pages(Assessment).count()").program!!, EvaluationScope(), data)
        assertIs<EvaluationResult.Failure>(list)
        val values = Evaluator(EvaluationLimits(maxListSize = 60)).evaluate(analyze("pages(Assessment).grade.count()").program!!, EvaluationScope(), data)
        assertEquals(EvaluationResult.Value(LangValue.Number(50.0)), values)
        val text = Evaluator(EvaluationLimits(maxTextLength = 5)).evaluate(analyze("\"abc\" + \"def\"").program!!, EvaluationScope(), data)
        assertEquals("This text is too long (more than 5 characters)", (text as EvaluationResult.Failure).message)
    }

    @Test
    fun tokenKinds() {
        val text = "val t = pages(Assessment).where(\"x\" in it.tags() && rows.count() > 1.5) // c\n#"
        val context = LangFixture.context(thisTypes = setOf(LangFixture.subject), predefined = mapOf("rows" to LangType.Items(emptySet())))
        val kinds = LangFixture.language.tokenize(text, context).map { text.substring(it.range.start, it.range.end) to it.kind }
        assertEquals(
            listOf(
                "val" to TokenKind.Keyword, "t" to TokenKind.Identifier, "=" to TokenKind.Operator, "pages" to TokenKind.Function,
                "(" to TokenKind.Punctuation, "Assessment" to TokenKind.Type, ")" to TokenKind.Punctuation, "." to TokenKind.Punctuation,
                "where" to TokenKind.Function, "(" to TokenKind.Punctuation, "\"x\"" to TokenKind.String, "in" to TokenKind.Keyword,
                "it" to TokenKind.Keyword, "." to TokenKind.Punctuation, "tags" to TokenKind.Function, "(" to TokenKind.Punctuation,
                ")" to TokenKind.Punctuation, "&&" to TokenKind.Keyword, "rows" to TokenKind.Variable, "." to TokenKind.Punctuation,
                "count" to TokenKind.Function, "(" to TokenKind.Punctuation, ")" to TokenKind.Punctuation, ">" to TokenKind.Operator,
                "1.5" to TokenKind.Number, ")" to TokenKind.Punctuation, "// c" to TokenKind.Comment, "#" to TokenKind.Invalid,
            ),
            kinds,
        )
        val property = LangFixture.language.tokenize("this.grade", context).last()
        assertEquals(TokenKind.Property, property.kind)
    }

    @Test
    fun symbolsEndingInALetterDontRunIntoNames() {
        val tokens = lex("\"a\" !in x !inside", HIKI_SYNTAX).filter { it.kind != LexKind.Space }.map { it.text }
        assertEquals(listOf("\"a\"", "!in", "x", "!", "inside"), tokens)
        assertEquals(LangType.Checkbox, LangFixture.type("\"a\" !in this.tags()"))
    }

    @Test
    fun quotedNames() {
        val schema = LangSchema(TypeRegistry(LangFixture.types + io.hiki.core.model.TypeDefinition(TypeId(LangFixture.uuid(8)), "Class tests"), LangFixture.properties))
        val context = LangFixture.context(schema = schema)
        assertEquals(null, LangFixture.language.analyze("pages(`Class tests`).count()", context).error)
        assertEquals("`Class tests`", HIKI_SYNTAX.name("Class tests"))
        assertEquals("`val`", HIKI_SYNTAX.name("val"))
        assertEquals("grade", HIKI_SYNTAX.name("grade"))
    }

    /** Another syntax (only word operators, `let` first, `nothing` for null) passes the same checks with its spellings. */
    @Test
    fun aChangedSyntaxTableChangesEverySpelling() {
        val words = HIKI_SYNTAX.copy(
            keywords = HIKI_SYNTAX.keywords + mapOf(
                Keyword.And to listOf("and"), Keyword.Or to listOf("or"), Keyword.Not to listOf("not"),
                Keyword.Val to listOf("let", "val"), Keyword.Null to listOf("nothing"),
            ),
            operators = HIKI_SYNTAX.operators + (Operator.Elvis to "??"),
            functions = HIKI_SYNTAX.functions + (BuiltinFunction.Pages to FunctionInfo("all", "All pages of a type")),
        )
        val language = hikiLanguage(words)
        assertEquals("“and” needs yes/no values; this is Number. For a fallback when a value is empty, use “??”", error("1 and true", language = language))
        assertEquals("Unexpected “&”", error("true && true", language = language))
        assertEquals("The last line must be the value to compute, not a “let”", error("let x = 1", language = language))
        assertEquals(null, language.analyze("all(Assessment).where(not (it.grade == nothing)).count() ?? 0", LangFixture.subjectContext).error)
        assertEquals("Unknown function “pages(…)”. Did you mean “page”?", error("pages(Book)", language = language))
        assertTrue(language.reference().flatMap { it.entries }.any { it.code == "all(Assessment)" })
        assertTrue(language.complete("al", 2, LangFixture.subjectContext, manual = false)!!.items.any { it.label == "all(…)" })
        assertTrue(language.complete("an", 2, LangFixture.subjectContext, manual = false)!!.items.any { it.label == "and" })
    }

    /**
     * Random formulas over random data give these exact results; the same constant on JVM and wasm proves the
     * evaluation (and number formatting) deterministic across platforms.
     */
    @Test
    fun evaluationIsDeterministicAcrossPlatforms() {
        val random = Random(2026)
        val data = FakeData("2026-11-15")
        repeat(40) { index ->
            data.page(
                PageId(LangFixture.uuid(20_000 + index)), "P${random.nextInt(1000)}", tags = listOf("t${random.nextInt(3)}"),
                types = setOf(LangFixture.assessment),
                values = buildMap {
                    if (random.nextInt(5) > 0) put(LangFixture.grade, LangValue.Number(random.nextInt(1, 600) / 100.0))
                    put(LangFixture.kind, if (random.nextBoolean()) LangValue.Choice(LangFixture.written.id, "written") else LangValue.Choice(LangFixture.oral.id, "oral"))
                },
            )
        }
        val atoms = listOf("it.grade", "2.5", "1", "it.grade * 3", "(it.grade ?: 0) / 7")
        val conditions = listOf("it.grade > 2", "it.kind == \"oral\"", "\"t1\" in it.tags()", "it.grade == null", "it.grade <= 3.3")
        val results = StringBuilder()
        repeat(300) {
            val condition = conditions[random.nextInt(conditions.size)] + if (random.nextBoolean()) " || " + conditions[random.nextInt(conditions.size)] else ""
            val atom = atoms[random.nextInt(atoms.size)]
            val aggregate = listOf("avg", "sum", "min", "max")[random.nextInt(4)]
            val formula = "round(pages(Assessment).where($condition).$aggregate($atom) / 3, 4) ?: -1"
            val analysis = analyze(formula)
            val program = analysis.program ?: kotlin.error("`$formula`: ${analysis.error}")
            val value = (Evaluator().evaluate(program, EvaluationScope(), data) as EvaluationResult.Value).value
            results.append(formatValue(value)).append(';')
        }
        val sorted = analyze("pages(Assessment).sort(desc(it.grade), it.title())").program!!
        val order = Evaluator().evaluateQuery(sorted, EvaluationScope(), data).first!!.items.joinToString(",") { data.title(it) }
        assertEquals(EXPECTED_CHECKSUM, checksum(results.toString() + order), results.toString().take(200))
    }

    private fun checksum(text: String): String {
        var hash = 1469598103934665603L
        for (character in text) {
            hash = hash xor character.code.toLong()
            hash *= 1099511628211L
        }
        return hash.toULong().toString(16)
    }

    private companion object {
        const val EXPECTED_CHECKSUM = "f8c920a527f6cf07"
    }
}
