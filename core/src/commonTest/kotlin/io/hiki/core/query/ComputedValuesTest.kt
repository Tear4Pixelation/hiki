package io.hiki.core.query

import io.hiki.core.databases.ComputedResult
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.planComputedFormulaRewrites
import io.hiki.core.lang.EvaluationLimits
import io.hiki.core.lang.ItemRef
import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangType
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.SchemaRename
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.rowKey
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Computed properties over the index (docs/databases.md D5.1, D5.3, D5.4): inference, cycles, values and their cache,
 * `this` on embedded instances and in groups, limits, hoisting, previews and renames.
 */
class ComputedValuesTest {
    private val positions = FractionalIndex.nBetween(null, null, 40)

    private fun computed(id: Int, type: TypeId, name: String, formula: String?, index: Int = 10, parent: PropertyId? = null) =
        PropertyDefinition(
            PropertyId(LangFixture.uuid(id)), type, name, ValueType.Computed, position = positions[index], parentId = parent,
            formula = formula?.let(::StoredCode),
        )

    private val visionGrade = """
        val tests   = pages(Assessment).where("school" in it.tags() && this.subjectTag in it.tags())
        val written = tests.where(it.kind == "written").avg(it.grade)
        val oral    = tests.where(it.kind == "oral").avg(it.grade)

        if (oral == null) written
        else written * this.writtenWeight + oral * (1 - this.writtenWeight)
    """.trimIndent()

    private val grade = computed(301, LangFixture.subject, "grade", visionGrade)

    /** Physics (weight 0.6): written 2, 3; oral 1. Maths (0.5): written 4 only. One assessment without "school". */
    private class School(val fixture: ViewFixture, val physics: PageId, val maths: PageId, val firstTest: PageId)

    private fun school(): School {
        val fixture = ViewFixture()
        val physics = fixture.page("Physics", listOf(LangFixture.subject), tags = listOf("school"))
        fixture.set(physics, fixture.slot(LangFixture.writtenWeight), PropertyValue.Number("0.6"))
        fixture.set(physics, fixture.slot(LangFixture.subjectTag), PropertyValue.Text("physics"))
        fixture.set(physics, fixture.slot(LangFixture.subjectName), PropertyValue.Text("Physics"))
        val maths = fixture.page("Maths", listOf(LangFixture.subject), tags = listOf("school"))
        fixture.set(maths, fixture.slot(LangFixture.writtenWeight), PropertyValue.Number("0.5"))
        fixture.set(maths, fixture.slot(LangFixture.subjectTag), PropertyValue.Text("maths"))
        fixture.set(maths, fixture.slot(LangFixture.subjectName), PropertyValue.Text("Maths"))
        val first = fixture.assessment("Test 1", 2.0, LangFixture.written, listOf("school", "physics"))
        fixture.assessment("Test 2", 3.0, LangFixture.written, listOf("school", "physics"))
        fixture.assessment("Oral 1", 1.0, LangFixture.oral, listOf("school", "physics"))
        fixture.assessment("Test M", 4.0, LangFixture.written, listOf("school", "maths"))
        fixture.assessment("Private", 6.0, LangFixture.written, listOf("physics"))
        return School(fixture, physics, maths, first)
    }

    private fun number(result: ComputedResult): Double = ((result as ComputedResult.Value).value as LangValue.Number).value

    private fun assertNear(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < 1e-9, "$expected vs $actual")

    @Test
    fun theVisionGradeIsComputedOnEverySubjectPage() {
        val school = school()
        val index = school.fixture.index(properties = LangFixture.properties + grade)
        val computed = index.computed
        assertEquals(LangType.Number, computed.schema().resultType(grade.id))
        // Physics: written avg 2.5 × 0.6 + oral 1 × 0.4; Maths: no oral, so written 4.
        assertNear(2.5 * 0.6 + 1.0 * 0.4, number(computed.result(ItemRef(school.physics, ValuePath.ROOT, LangFixture.subject), grade.id)))
        assertNear(4.0, number(computed.result(ItemRef(school.maths, ValuePath.ROOT, LangFixture.subject), grade.id)))
        // The formula popover's inputs: the vals on this page.
        val trace = computed.trace(ItemRef(school.physics, ValuePath.ROOT, LangFixture.subject), grade.id)
        assertEquals(listOf("tests", "written", "oral"), trace.inputs.map { it.name })
        assertEquals(LangValue.Number(2.5), trace.inputs[1].value)
        // The page's computed values, by the slot path the property would have.
        val values = computed.valuesOfPage(school.physics)
        assertEquals(setOf(ValuePath.of(grade.slotSegment)), values.keys)
    }

    @Test
    fun viewsSortFilterAndShowComputedColumns() {
        val school = school()
        val index = school.fixture.index(properties = LangFixture.properties + grade)
        val column = ViewFixture.property(LangFixture.subject, grade.id)
        val view = ViewFixture.view("pages(Subject).where(it.grade > 1).sort(desc(it.grade))", column)
        val result = ViewEvaluator().evaluate(index, ViewRequest(null, school.physics, view))
        assertEquals(ViewStatus.Ready, result.status)
        assertEquals(listOf(school.maths, school.physics), result.rows.map { it.pageId })
        val cell = result.rows.first().cells.getValue(column.fieldKeyOf()).values.single()
        assertEquals(CellState.Computed(LangValue.Number(4.0)), cell.state)
        assertNull(cell.ref, "read-only")
        assertEquals(FieldKind.Number, result.columns.last().kind, "the kind of the result type")
        // What the view must load and what re-evaluates it: Assessment, through grade's formula.
        val requirements = ViewEvaluator().requirements(index, ViewRequest(null, school.physics, view))
        assertTrue(LangFixture.assessment in requirements.types)
        assertTrue(LangFixture.assessment in result.dependencies.types)
    }

    private fun FieldRef.fieldKeyOf(): String = fieldKey

    @Test
    fun valuesAreCachedAndDroppedOnlyWhenWhatTheyReadChanges() {
        val school = school()
        val bookPage = school.fixture.book("Dune", "2026-12-01", LangFixture.open)
        val index = school.fixture.index(properties = LangFixture.properties + grade)
        val computed = index.computed
        val physics = ItemRef(school.physics, ValuePath.ROOT, LangFixture.subject)
        val before = number(computed.result(physics, grade.id))
        val evaluations = computed.evaluations
        computed.result(physics, grade.id)
        assertEquals(evaluations, computed.evaluations, "cached")
        // An unrelated edit (a Book's pages): nothing is recomputed.
        val pagesRow = index.valueAt(bookPage, school.fixture.slot(LangFixture.bookPages))!!
        index.apply(listOf(RowState(pagesRow.rowKey, pagesRow.copy(value = PropertyValue.Number("7")))))
        computed.result(physics, grade.id)
        assertEquals(evaluations, computed.evaluations, "an unrelated property doesn't recompute")
        // An Assessment's grade: Physics' grade changes.
        val gradeRow = index.valueAt(school.firstTest, school.fixture.slot(LangFixture.grade))!!
        index.apply(listOf(RowState(gradeRow.rowKey, gradeRow.copy(value = PropertyValue.Number("5")))))
        val after = number(computed.result(physics, grade.id))
        assertNear((5.0 + 3.0) / 2 * 0.6 + 0.4, after)
        assertTrue(after != before)
        assertEquals(evaluations + 1, computed.evaluations)
        // A `this` field: only that page's value is dropped.
        val maths = ItemRef(school.maths, ValuePath.ROOT, LangFixture.subject)
        computed.result(maths, grade.id)
        val cached = computed.cachedValues
        val weightRow = index.valueAt(school.physics, school.fixture.slot(LangFixture.writtenWeight))!!
        index.apply(listOf(RowState(weightRow.rowKey, weightRow.copy(value = PropertyValue.Number("1")))))
        assertEquals(cached - 1, computed.cachedValues)
        assertNear(4.0, number(computed.result(physics, grade.id)))
    }

    @Test
    fun thisIsTheInstanceOnEmbeddedTypesAndTheHolderInGroups() {
        val fixture = ViewFixture()
        val book = fixture.book("Dune", "2026-12-01", LangFixture.open, review = "2026-11-01")
        val overdue = computed(302, LangFixture.deadline, "overdue", "this.due < today() && this.title() == \"Dune\"")
        val double = computed(303, LangFixture.book, "double", "this.ka.num * 2", index = 1, parent = LangFixture.ka)
        val index = fixture.index(properties = LangFixture.properties + overdue + double)
        val values = index.computed.valuesOfPage(book)
        val reviewPath = fixture.slot(LangFixture.review)
        val overduePath = ValuePath(reviewPath.segments + overdue.slotSegment)
        assertEquals(ComputedResult.Value(LangValue.Checkbox(true)), values.getValue(overduePath).result)
        assertEquals(ItemRef(book, reviewPath, LangFixture.deadline), values.getValue(overduePath).item)
        val doublePath = ValuePath(fixture.slot(LangFixture.ka).segments + double.slotSegment)
        assertEquals(ComputedResult.Value(LangValue.Number(2.0)), values.getValue(doublePath).result)
        // Read through the instance in a query and as a cell of `review.overdue`.
        val column = FieldRef.Property(LangFixture.book, listOf(LangFixture.review, overdue.id))
        val view = ViewFixture.view("pages(Book).where(it.review.overdue)", column)
        val result = ViewEvaluator().evaluate(index, ViewRequest(null, book, view))
        assertEquals(listOf(book), result.rows.map { it.pageId })
        assertEquals(CellState.Computed(LangValue.Checkbox(true)), result.rows.single().cells.getValue(column.fieldKeyOf()).values.single().state)
    }

    @Test
    fun cyclesAreFoundAndEveryMemberIsAnError() {
        val a = computed(311, LangFixture.task, "a", "this.b + 1")
        val b = computed(312, LangFixture.task, "b", "this.a + 1")
        val c = computed(313, LangFixture.task, "c", "this.d")
        val d = computed(314, LangFixture.task, "d", "this.e")
        val e = computed(315, LangFixture.task, "e", "this.c")
        val self = computed(316, LangFixture.task, "self", "this.self")
        val reader = computed(317, LangFixture.task, "reader", "this.a * 2")
        val registry = TypeRegistry(LangFixture.types, LangFixture.properties + listOf(a, b, c, d, e, self, reader))
        val inferred = ComputedTypes.infer(registry)
        assertEquals(setOf(setOf(a.id, b.id), setOf(c.id, d.id, e.id)), inferred.cycles.map { it.toSet() }.toSet())
        assertEquals("“a” and “b” use each other", inferred.formula(a.id)!!.error)
        assertEquals("Formula cycle: c → d → e → c", inferred.formula(c.id)!!.error)
        assertEquals("A formula can’t use its own property “self”", inferred.formula(self.id)!!.error)
        assertEquals("“a” has a formula error", inferred.formula(reader.id)!!.error)
        assertNull(inferred.resultType(a.id))
        // A draft closing a cycle is refused before it is saved (the type editor's field).
        val fixed = ComputedTypes.infer(TypeRegistry(LangFixture.types, LangFixture.properties + listOf(a, b.copy(formula = StoredCode("1")))))
        assertNull(fixed.formula(a.id)!!.error)
        val draft = hikiLanguage().analyze("this.a + 1", fixed.contextFor(b))
        assertEquals("“b” and “a” use each other", draft.error?.message)
        // Values: an error, never a loop.
        val fixture = ViewFixture()
        val task = fixture.page("T", listOf(LangFixture.task))
        val index = fixture.index(properties = registry.allProperties.toList())
        assertIs<ComputedResult.Error>(index.computed.result(ItemRef(task, ValuePath.ROOT, LangFixture.task), a.id))
    }

    @Test
    fun aCycleThroughASubpropertyPathIsFound() {
        // Book.total reads ka.half (a computed subproperty), which reads total.
        val total = computed(321, LangFixture.book, "total", "this.ka.half + 1")
        val half = computed(322, LangFixture.book, "half", "this.total / 2", index = 2, parent = LangFixture.ka)
        val inferred = ComputedTypes.infer(TypeRegistry(LangFixture.types, LangFixture.properties + listOf(total, half)))
        assertEquals(listOf(setOf(total.id, half.id)), inferred.cycles.map { it.toSet() })
        assertNotNull(inferred.formula(half.id)!!.error)
    }

    @Test
    fun dependenciesAndCyclesArePureFunctionsOfTheFormulas() {
        val registry = TypeRegistry(LangFixture.types, LangFixture.properties + grade)
        val analysis = hikiLanguage().analyze(visionGrade, ComputedTypes.infer(registry).contextFor(grade))
        val dependencies = dependenciesOf(analysis.program!!, registry)
        assertEquals(setOf(LangFixture.assessment), dependencies.types)
        assertTrue(dependencies.readsTags)
        assertTrue(LangFixture.writtenWeight in dependencies.properties)
        assertTrue(dependencies.computed.isEmpty())
        val x = PropertyId(LangFixture.uuid(1)); val y = PropertyId(LangFixture.uuid(2)); val z = PropertyId(LangFixture.uuid(3))
        fun reads(ids: List<PropertyId>) = FormulaDependencies.NONE.copy(computed = ids.toSet())
        assertEquals(listOf(listOf(x, y, z, x)), computedCycles(mapOf(x to reads(listOf(y)), y to reads(listOf(z)), z to reads(listOf(x)))))
        assertEquals(emptyList(), computedCycles(mapOf(x to reads(listOf(y)), y to reads(listOf(z)), z to reads(emptyList()))))
    }

    @Test
    fun aFormulaReadingABrokenOrFailingOneFailsToo() {
        val fixture = ViewFixture()
        val task = fixture.page("T", listOf(LangFixture.task))
        repeat(5) { fixture.assessment("A$it", it.toDouble(), LangFixture.written) }
        val heavy = computed(331, LangFixture.task, "heavy", "pages(Assessment).where(it.grade >= 0).count()")
        val reader = computed(332, LangFixture.task, "reader", "this.heavy + 1")
        val index = fixture.index(properties = LangFixture.properties + heavy + reader)
        val item = ItemRef(task, ValuePath.ROOT, LangFixture.task)
        assertEquals(ComputedResult.Value(LangValue.Number(6.0)), index.computed.result(item, reader.id))
        // The step limit (D3.6) makes the first fail; the reader fails with "has a formula error".
        val tightIndex = QueryIndex(
            LangFixture.types, LangFixture.properties + heavy + reader, fixture.pages.values, fixture.memberships, "2026-11-15",
            computedLimits = EvaluationLimits(maxSteps = 12),
        )
        for (type in LangFixture.types) fixture.load(tightIndex, type.id)
        assertEquals(ComputedResult.Error("This formula takes too long"), tightIndex.computed.result(item, heavy.id))
        assertEquals(ComputedResult.Error("“heavy” has a formula error"), tightIndex.computed.result(item, reader.id))
    }

    /** G48: a computed value failing on one item (the step limit) fails that item's cell only, not the view. */
    @Test
    fun aValueFailingOnOneItemFailsOnlyThatItemsCellAndTheAggregatesOverIt() {
        val school = school()
        // Physics (weight 0.6) takes the expensive branch and runs out of steps; Maths (0.5) is 1.
        val risky = computed(341, LangFixture.subject, "risky", "if (this.writtenWeight > 0.55) pages(Assessment).where(it.grade >= 0).count() else 1")
        val reader = computed(342, LangFixture.subject, "reader", "this.risky + 1")
        val fixture = school.fixture
        val index = QueryIndex(
            LangFixture.types, LangFixture.properties + risky + reader, fixture.pages.values, fixture.memberships, "2026-11-15",
            computedLimits = EvaluationLimits(maxSteps = 12),
        )
        for (type in LangFixture.types) fixture.load(index, type.id)
        val physics = ItemRef(school.physics, ValuePath.ROOT, LangFixture.subject)
        val maths = ItemRef(school.maths, ValuePath.ROOT, LangFixture.subject)
        assertEquals(ComputedResult.Error("This formula takes too long"), index.computed.result(physics, risky.id))
        assertEquals(ComputedResult.Error("“risky” has a formula error"), index.computed.result(physics, reader.id), "a reader on the same item fails")
        assertEquals(ComputedResult.Value(LangValue.Number(2.0)), index.computed.result(maths, reader.id), "other items still evaluate")

        val riskyColumn = ViewFixture.property(LangFixture.subject, risky.id)
        val readerColumn = ViewFixture.property(LangFixture.subject, reader.id)
        val presets = listOf(
            io.hiki.core.databases.AggregateKind.Sum, io.hiki.core.databases.AggregateKind.Count,
            io.hiki.core.databases.AggregateKind.CountEmpty, io.hiki.core.databases.AggregateKind.Max,
        )
        fun footerOf(kind: io.hiki.core.databases.AggregateKind, query: String = "pages(Subject).sort(it.risky)"): io.hiki.core.databases.FooterValue {
            val view = ViewFixture.view(query, riskyColumn, readerColumn) {
                copy(footer = true, footerCells = mapOf(riskyColumn.fieldKey to io.hiki.core.databases.FooterCell.Preset(kind)))
            }
            val result = ViewEvaluator().evaluate(index, ViewRequest(null, school.physics, view))
            assertEquals(ViewStatus.Ready, result.status, "the view still evaluates")
            return result.footer!!.cells.getValue(riskyColumn.fieldKey)
        }
        // The rows: both shown, the failing one with an error cell; sorting reads the error as empty (last).
        val view = ViewFixture.view("pages(Subject).sort(it.risky)", riskyColumn, readerColumn)
        val result = ViewEvaluator().evaluate(index, ViewRequest(null, school.physics, view))
        assertEquals(ViewStatus.Ready, result.status)
        assertEquals(listOf(school.maths, school.physics), result.rows.map { it.pageId })
        fun cell(page: PageId, column: FieldRef) = result.rows.single { it.pageId == page }.cells.getValue(column.fieldKeyOf()).values.single().state
        assertEquals(CellState.Error("This formula takes too long"), cell(school.physics, riskyColumn))
        assertEquals(CellState.Error("“risky” has a formula error"), cell(school.physics, readerColumn))
        assertEquals(CellState.Computed(LangValue.Number(1.0)), cell(school.maths, riskyColumn))
        assertEquals(CellState.Computed(LangValue.Number(2.0)), cell(school.maths, readerColumn))
        // A condition reading the error treats it as empty: the failing row doesn't match, the rest does.
        val filtered = ViewEvaluator().evaluate(index, ViewRequest(null, school.physics, ViewFixture.view("pages(Subject).where(it.risky >= 0)", riskyColumn)))
        assertEquals(ViewStatus.Ready, filtered.status)
        assertEquals(listOf(school.maths), filtered.rows.map { it.pageId })
        val explanation = ViewEvaluator().explain(index, ViewRequest(null, school.physics, ViewFixture.view("pages(Subject).where(it.risky >= 0)", riskyColumn)), school.physics)
        assertIs<MismatchReason.ConditionFails>(explanation!!.reasons.single())
        // Footers (proposed 100): value presets over an error are an error; counts count present and empty cells only.
        val (sum, count, countEmpty, max) = presets.map { footerOf(it) as io.hiki.core.databases.FooterValue.Single }
        assertEquals("“risky” has a formula error", sum.error)
        assertEquals(LangValue.Empty, sum.value)
        assertEquals("“risky” has a formula error", max.error)
        assertEquals(io.hiki.core.databases.FooterValue.Single(io.hiki.core.databases.AggregateKind.Count, LangValue.Number(1.0)), count)
        assertEquals(io.hiki.core.databases.FooterValue.Single(io.hiki.core.databases.AggregateKind.CountEmpty, LangValue.Number(0.0)), countEmpty)
        // Without the failing row the footer is a number again.
        assertEquals(
            io.hiki.core.databases.FooterValue.Single(io.hiki.core.databases.AggregateKind.Sum, LangValue.Number(1.0)),
            footerOf(io.hiki.core.databases.AggregateKind.Sum, "pages(Subject).where(it.risky >= 0)"),
        )
        // A custom footer is a formula: its aggregate over the failing value fails, the view doesn't.
        val custom = ViewFixture.view("pages(Subject)", riskyColumn) {
            copy(footer = true, footerCells = mapOf(riskyColumn.fieldKey to io.hiki.core.databases.FooterCell.Custom("Total", StoredCode("rows.sum(it.risky)"))))
        }
        val customResult = ViewEvaluator().evaluate(index, ViewRequest(null, school.physics, custom))
        assertEquals(ViewStatus.Ready, customResult.status)
        assertEquals(
            io.hiki.core.databases.FooterValue.Custom("Total", ComputedResult.Error("“risky” has a formula error")),
            customResult.footer!!.cells.getValue(riskyColumn.fieldKey),
        )
    }

    /** G47: a view showing a computed column that reads `children()` re-evaluates when a subpage changes. */
    @Test
    fun viewsWithAComputedColumnReadingChildrenFollowTheSubpages() {
        val school = school()
        val fixture = school.fixture
        val kids = computed(351, LangFixture.subject, "kids", "children().count()")
        val total = computed(352, LangFixture.task, "total", "pages(Subject).sum(it.kids)")
        val notes = fixture.page("Notes", parent = school.physics)
        val loose = fixture.page("Loose")
        fixture.page("Chore", listOf(LangFixture.task))
        val index = fixture.index(properties = LangFixture.properties + kids + total)
        val column = ViewFixture.property(LangFixture.subject, kids.id)
        val request = ViewRequest(null, school.maths, ViewFixture.view("pages(Subject)", column))
        val first = ViewEvaluator().evaluate(index, request)
        fun countOn(result: ViewResult, page: PageId) = result.rows.single { it.pageId == page }.cells.getValue(column.fieldKeyOf()).values.single().state
        assertEquals(CellState.Computed(LangValue.Number(1.0)), countOn(first, school.physics))
        fun affected(dependencies: ViewDependencies, row: io.hiki.core.model.Row): Boolean =
            dependencies.affectedBy(index.apply(listOf(RowState(row.rowKey, row))), index.registry)
        assertFalse(affected(first.dependencies, fixture.pages.getValue(loose).copy(title = "Still loose")), "a page that isn't a subpage of a Subject")
        // A new subpage of Physics: the view re-evaluates and shows the new count.
        val added = io.hiki.core.model.Page(PageId(fixture.id()), school.physics, positions[3], "Lab")
        assertTrue(affected(first.dependencies, added), "a new subpage of a page holding the type")
        val second = ViewEvaluator().evaluate(index, request)
        assertEquals(CellState.Computed(LangValue.Number(2.0)), countOn(second, school.physics))
        assertTrue(affected(second.dependencies, fixture.pages.getValue(notes).copy(parentId = null)), "a subpage moved out")
        assertEquals(CellState.Computed(LangValue.Number(1.0)), countOn(ViewEvaluator().evaluate(index, request), school.physics))
        // A nested read: a Task view reading `total` (which reads `kids`) follows any subpage.
        val taskColumn = ViewFixture.property(LangFixture.task, total.id)
        val tasks = ViewEvaluator().evaluate(index, ViewRequest(null, school.maths, ViewFixture.view("pages(Task)", taskColumn)))
        assertTrue(tasks.dependencies.anyChildren)
        assertTrue(affected(tasks.dependencies, io.hiki.core.model.Page(PageId(fixture.id()), school.maths, positions[4], "Maths notes")))
    }

    @Test
    fun chainsLongerThanTheNestingLimitAreErrors() {
        val chain = (0 until 18).map { level ->
            computed(400 + level, LangFixture.task, "c$level", if (level == 0) "1" else "this.c${level - 1} + 1", index = level % 30)
        }
        val inferred = ComputedTypes.infer(TypeRegistry(LangFixture.types, LangFixture.properties + chain))
        assertNull(inferred.formula(chain[15].id)!!.error, "16 levels are fine")
        assertEquals("Formulas read each other too deeply (more than 16 computed properties)", inferred.formula(chain[16].id)!!.error)
        assertEquals("“c16” has a formula error", inferred.formula(chain[17].id)!!.error)
        val fixture = ViewFixture()
        val task = fixture.page("T", listOf(LangFixture.task))
        val index = fixture.index(properties = LangFixture.properties + chain)
        assertEquals(ComputedResult.Value(LangValue.Number(16.0)), index.computed.result(ItemRef(task, ValuePath.ROOT, LangFixture.task), chain[15].id))
    }

    @Test
    fun hoistingGivesTheSameResultsAsThePlainEvaluation() {
        val formulas = listOf(
            visionGrade,
            "pages(Assessment).where(\"school\" in it.tags()).avg(it.grade) ?: 0",
            "pages(Assessment).where(it.grade > pages(Assessment).avg(it.grade) && this.subjectTag in it.tags()).count()",
            "pages(Assessment).where(\"school\" in it.tags() && it.kind == \"written\" && this.writtenWeight > 0.55).sort(desc(it.grade)).count()",
            "{ val all = pages(Subject).avg(it.writtenWeight)\n this.writtenWeight - all }",
            "pages(Assessment).filter(a -> a.grade > 1 && this.subjectTag in a.tags()).sum(it.grade)",
            "if (this.writtenWeight > 0.55) pages(Assessment).count() else children().count()",
        )
        val random = kotlin.random.Random(7)
        for (seed in 0 until 4) {
            val fixture = ViewFixture()
            val subjects = (0 until 6).map { number ->
                val page = fixture.page("S$number", listOf(LangFixture.subject), tags = listOf("school"))
                fixture.set(page, fixture.slot(LangFixture.writtenWeight), PropertyValue.Number((random.nextInt(10) / 10.0).toString()))
                fixture.set(page, fixture.slot(LangFixture.subjectTag), PropertyValue.Text(listOf("physics", "maths")[random.nextInt(2)]))
                fixture.set(page, fixture.slot(LangFixture.subjectName), PropertyValue.Text("S$number"))
                page
            }
            repeat(30) { number ->
                val tags = listOfNotNull("school".takeIf { random.nextInt(4) != 0 }, listOf("physics", "maths")[random.nextInt(2)])
                fixture.assessment("A$number", random.nextInt(1, 7).toDouble(), listOf(LangFixture.written, LangFixture.oral)[random.nextInt(2)], tags)
            }
            for ((position, formula) in formulas.withIndex()) {
                val property = computed(500 + position, LangFixture.subject, "f$position", formula, index = 20 + position)
                for (steps in listOf(2_000_000L, 150L, 400L)) {
                    val index = fixture.index(properties = LangFixture.properties + property)
                    val plain = ComputedProperties(index, limits = EvaluationLimits(maxSteps = steps)).also { it.hoisting = false }
                    val hoisted = ComputedProperties(index, limits = EvaluationLimits(maxSteps = steps))
                    for (subject in subjects + subjects) {
                        val item = ItemRef(subject, ValuePath.ROOT, LangFixture.subject)
                        assertEquals(plain.result(item, property.id), hoisted.result(item, property.id), "seed $seed, `$formula`, $steps steps")
                        // Evaluated afresh each time: the cache of hoisted parts is what is reused.
                        hoisted.invalidate(IndexDelta(mapOf(subject to PageChange(subject)), false, emptySet(), emptySet()))
                        plain.clear()
                    }
                }
            }
        }
    }

    @Test
    fun previewsEqualSavedResults() {
        val school = school()
        val index = school.fixture.index(properties = LangFixture.properties + grade)
        val request = FormulaPreviewRequest(LangFixture.subject, grade.id, visionGrade, all = true)
        val preview = previewFormula(index, request)
        assertNull(preview.analysis.error)
        assertEquals(listOf("Maths", "Physics"), preview.pages.map { it.title })
        assertEquals(ItemRef(school.maths, ValuePath.ROOT, LangFixture.subject), preview.item)
        for ((item, value) in preview.perPage) assertEquals(index.computed.result(item, grade.id), value)
        val broken = previewFormula(index, request.copy(text = "this.writenWeight"))
        assertNotNull(broken.analysis.error)
        assertNull(broken.value)
        assertTrue(previewRequirements(index, request).types.contains(LangFixture.assessment))
    }

    @Test
    fun renamesRewriteComputedFormulas() {
        val registry = TypeRegistry(LangFixture.types, LangFixture.properties + grade)
        val plan = planComputedFormulaRewrites(registry, listOf(SchemaRename.PropertyRenamed(LangFixture.writtenWeight, "weight"), SchemaRename.TypeRenamed(LangFixture.assessment, "Test")))
        val rewritten = plan.changes.single()
        assertEquals(io.hiki.core.databases.FormulaTarget.Computed(grade.id), rewritten.target)
        assertEquals(visionGrade, rewritten.from, "a compare-and-set from the text stored now (G23)")
        assertTrue("this.weight" in rewritten.to && "pages(Test)" in rewritten.to)
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun aDraftReadingAnotherPagePropertyKeepsRowsOfThePageFresh() {
        // The today() dependency: a new date drops the values of formulas that read it.
        val fixture = ViewFixture()
        val task = fixture.page("T", listOf(LangFixture.task))
        fixture.set(task, fixture.slot(LangFixture.taskDue), PropertyValue.Date("2026-11-20"))
        val late = computed(341, LangFixture.task, "late", "this.due < today()")
        val index = fixture.index(properties = LangFixture.properties + late, today = "2026-11-15")
        val item = ItemRef(task, ValuePath.ROOT, LangFixture.task)
        assertEquals(ComputedResult.Value(LangValue.Checkbox(false)), index.computed.result(item, late.id))
        index.today = "2026-11-21"
        assertEquals(ComputedResult.Value(LangValue.Checkbox(true)), index.computed.result(item, late.id))
        assertEquals(ComputedResult.NoFormula, ComputedProperties(fixture.index(properties = LangFixture.properties + late.copy(formula = null))).result(item, late.id))
        assertIs<PropertyValueRow>(index.valueAt(task, fixture.slot(LangFixture.taskDue)))
    }
}
