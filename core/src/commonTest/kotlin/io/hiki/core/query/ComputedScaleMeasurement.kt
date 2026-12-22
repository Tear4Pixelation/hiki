package io.hiki.core.query

import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.fieldKey
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.ElementId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.rowKey
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.ReservedProperties
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.measureTimedValue

/**
 * The cost of computed columns (docs/databases.md D4.4, D5.3), run by the JVM and wasm (Node) measurement tests when
 * `HIKI_MEASURE=1`; no SQL. 10k Assessments (tagged "school" and one of 1k subject tags) and 1k Subjects with VISION's
 * grade formula: the Subject view with the grade column (1k rows, each reading 10k items), with and without hoisting,
 * and after an Assessment edit; then a 10k-row Assessment view with and without a per-page computed column.
 */
object ComputedScaleMeasurement {
    fun run() {
        fun id(number: Int) = "00000000-0000-7000-8000-" + number.toString().padStart(12, '0')
        val assessment = TypeId(id(1))
        val subject = TypeId(id(2))
        val written = SelectChoice(ChoiceId(id(3)), "written")
        val oral = SelectChoice(ChoiceId(id(4)), "oral")
        val grade = PropertyId(id(10)); val kind = PropertyId(id(11)); val weight = PropertyId(id(12)); val tag = PropertyId(id(13))
        val subjectGrade = PropertyId(id(14)); val weighted = PropertyId(id(15))
        val positions = FractionalIndex.nBetween(null, null, 10)
        val gradeFormula = """
            val tests   = pages(Assessment).where("school" in it.tags() && this.subjectTag in it.tags())
            val written = tests.where(it.kind == "written").avg(it.grade)
            val oral    = tests.where(it.kind == "oral").avg(it.grade)

            if (oral == null) written
            else written * this.writtenWeight + oral * (1 - this.writtenWeight)
        """.trimIndent()
        val properties = listOf(
            PropertyDefinition(grade, assessment, "grade", ValueType.Number, position = positions[0]),
            PropertyDefinition(kind, assessment, "kind", ValueType.Select(listOf(written, oral)), position = positions[1]),
            PropertyDefinition(weighted, assessment, "weighted", ValueType.Computed, position = positions[2], formula = StoredCode("this.grade * 2")),
            PropertyDefinition(weight, subject, "writtenWeight", ValueType.Number, position = positions[0]),
            PropertyDefinition(tag, subject, "subjectTag", ValueType.Text, position = positions[1]),
            PropertyDefinition(subjectGrade, subject, "grade", ValueType.Computed, position = positions[2], formula = StoredCode(gradeFormula)),
        )
        fun slot(property: PropertyId) = ValuePath.of(PathSegment.Property(property))
        val pages = ArrayList<Page>()
        val memberships = ArrayList<TypeMembership>()
        val rows = ArrayList<PropertyValueRow>()
        val subjects = 1_000
        val assessments = 10_000
        val host = PageId(id(99_999))
        pages += Page(host, null, positions[0], "Host")
        val tags = ReservedProperties.TAGS_PATH
        for (index in 0 until subjects) {
            val pageId = PageId(id(500_000 + index))
            pages += Page(pageId, null, positions[1], "Subject $index")
            memberships += TypeMembership(pageId, subject)
            rows += PropertyValueRow(pageId, slot(weight), PropertyValue.Number("0.6"))
            rows += PropertyValueRow(pageId, slot(tag), PropertyValue.Text("s$index"))
        }
        for (index in 0 until assessments) {
            val pageId = PageId(id(100_000 + index))
            pages += Page(pageId, null, positions[1], "Assessment $index")
            memberships += TypeMembership(pageId, assessment)
            rows += listOf(
                PropertyValueRow(pageId, slot(grade), PropertyValue.Number((index % 6 + 1).toString())),
                PropertyValueRow(pageId, slot(kind), PropertyValue.Select(if (index % 3 == 0) oral.id else written.id)),
                PropertyValueRow(pageId, tags, PropertyValue.ListValue),
                PropertyValueRow(pageId, tags.child(PathSegment.Element(ElementId(id(200_000 + index)))), PropertyValue.Text("school"), positions[0]),
                PropertyValueRow(pageId, tags.child(PathSegment.Element(ElementId(id(300_000 + index)))), PropertyValue.Text("s${index % subjects}"), positions[1]),
            )
        }
        val types = listOf(TypeDefinition(assessment, "Assessment"), TypeDefinition(subject, "Subject"))
        fun newIndex(): QueryIndex {
            val index = QueryIndex(types, properties, pages, memberships, "2026-11-15")
            index.loadType(assessment, memberships.filter { it.typeId == assessment }.map { it.pageId }, rows)
            index.loadType(subject, memberships.filter { it.typeId == subject }.map { it.pageId }, rows)
            return index
        }
        val gradeColumn = FieldRef.Property(subject, listOf(subjectGrade))
        val subjectView = ViewRequest(
            null, host,
            ViewConfig("Subjects", query = StoredCode("pages(Subject)"), columns = mapOf(gradeColumn.fieldKey to ColumnConfig(positions[0], 110))),
        )
        val evaluator = ViewEvaluator()

        // 1k Subjects × 10k Assessments.
        val index = newIndex()
        val hoisted = measureTimedValue { evaluator.evaluate(index, subjectView) }
        assertEquals(subjects, hoisted.value.rows.size)
        assertEquals(ViewStatus.Ready, hoisted.value.status)
        println("MEASURE computed column over $subjects pages reading $assessments items, first evaluation with hoisting: ${hoisted.duration}")
        val cached = List(5) { measureTimedValue { evaluator.evaluate(index, subjectView) }.duration }.sorted()
        println("MEASURE   the same view again (values cached): median ${cached[2]}")
        val plainIndex = newIndex()
        plainIndex.computed.hoisting = false
        val plain = measureTimedValue { evaluator.evaluate(plainIndex, subjectView) }
        assertEquals(hoisted.value.rows.map { it.cells }, plain.value.rows.map { it.cells }, "hoisting changes no value")
        println("MEASURE   without hoisting: ${plain.duration}")
        val edits = ArrayList<Duration>()
        for (round in 0 until 6) {
            val pageId = PageId(id(100_000 + round * 37))
            val row = PropertyValueRow(pageId, slot(grade), PropertyValue.Number((round % 6 + 1).toString()))
            edits += measureTimedValue {
                index.apply(listOf(RowState(row.rowKey, row)))
                evaluator.evaluate(index, subjectView)
            }.duration
        }
        val sortedEdits = edits.drop(1).sorted()
        println("MEASURE   an Assessment grade edited (every grade recomputed): median ${sortedEdits[sortedEdits.size / 2]}, max ${sortedEdits.last()}")

        // A 10k-row view with and without a per-page computed column.
        val gradeOnly = mapOf(FieldRef.Property(assessment, listOf(grade)).fieldKey to ColumnConfig(positions[0], 110))
        val withComputed = gradeOnly + (FieldRef.Property(assessment, listOf(weighted)).fieldKey to ColumnConfig(positions[1], 110))
        val bigIndex = newIndex()
        fun bigView(columns: Map<String, ColumnConfig>) = ViewRequest(null, host, ViewConfig("All", query = StoredCode("pages(Assessment).sort(it.grade)"), columns = columns))
        evaluator.evaluate(bigIndex, bigView(gradeOnly))
        val without = List(6) { measureTimedValue { evaluator.evaluate(bigIndex, bigView(gradeOnly)) }.duration }.drop(1).sorted()
        val firstWith = measureTimedValue { evaluator.evaluate(bigIndex, bigView(withComputed)) }
        val with = List(6) { measureTimedValue { evaluator.evaluate(bigIndex, bigView(withComputed)) }.duration }.drop(1).sorted()
        println(
            "MEASURE $assessments-row view: without a computed column median ${without[2]}; with one (this.grade * 2) " +
                "first ${firstWith.duration}, then median ${with[2]} (cached)",
        )
    }
}
