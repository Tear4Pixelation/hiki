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
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.measureTimedValue

/**
 * The pure part of D4.4 (no SQL), run by the JVM and wasm (Node) measurement tests when `HIKI_MEASURE=1`: index load
 * of 10k items with 13 value rows each, a view with 3 conditions and a sort, and a cell edit (apply + re-evaluation).
 * Prints its numbers. [sampled] runs a part, on the JVM while sampling where the time goes.
 */
object QueryScaleMeasurement {
    fun run(sampled: (label: String, body: () -> Unit) -> Unit) {
        fun id(number: Int) = "00000000-0000-7000-8000-" + number.toString().padStart(12, '0')
        val assessment = TypeId(id(1))
        val written = SelectChoice(ChoiceId(id(2)), "written")
        val oral = SelectChoice(ChoiceId(id(3)), "oral")
        val ids = List(9) { PropertyId(id(10 + it)) }
        val (grade, kind, test, due, note, weight, ka, num, code) = ids
        val positions = FractionalIndex.nBetween(null, null, 10)
        val properties = listOf(
            PropertyDefinition(grade, assessment, "grade", ValueType.Number, position = positions[0]),
            PropertyDefinition(kind, assessment, "kind", ValueType.Select(listOf(written, oral)), position = positions[1]),
            PropertyDefinition(test, assessment, "test", ValueType.Text, position = positions[2]),
            PropertyDefinition(due, assessment, "due", ValueType.Date, position = positions[3]),
            PropertyDefinition(note, assessment, "note", ValueType.Text, position = positions[4]),
            PropertyDefinition(weight, assessment, "weight", ValueType.Number, position = positions[5]),
            PropertyDefinition(ka, assessment, "ka", ValueType.Group, position = positions[6]),
            PropertyDefinition(num, assessment, "num", ValueType.Number, position = positions[0], parentId = ka),
            PropertyDefinition(code, assessment, "code", ValueType.Text, position = positions[1], parentId = ka),
        )
        fun slot(first: PropertyId, second: PropertyId? = null) = ValuePath(listOfNotNull(first, second).map { PathSegment.Property(it) })
        val pages = ArrayList<Page>()
        val memberships = ArrayList<TypeMembership>()
        val rows = ArrayList<PropertyValueRow>()
        val count = 10_000
        val host = PageId(id(99_999))
        pages += Page(host, null, positions[0], "Host")
        for (index in 0 until count) {
            val pageId = PageId(id(100_000 + index))
            pages += Page(pageId, null, positions[1], "Assessment $index")
            memberships += TypeMembership(pageId, assessment)
            val tags = ReservedProperties.TAGS_PATH
            rows += listOf(
                PropertyValueRow(pageId, slot(grade), PropertyValue.Number((index % 10).toString())),
                PropertyValueRow(pageId, slot(kind), PropertyValue.Select(if (index % 2 == 0) written.id else oral.id)),
                PropertyValueRow(pageId, slot(test), PropertyValue.Text("Test $index")),
                PropertyValueRow(pageId, slot(due), PropertyValue.Date("2026-12-${(index % 28 + 1).toString().padStart(2, '0')}")),
                PropertyValueRow(pageId, slot(note), PropertyValue.Text("note")),
                PropertyValueRow(pageId, slot(weight), PropertyValue.Number("0.5")),
                PropertyValueRow(pageId, slot(ka), PropertyValue.Group),
                PropertyValueRow(pageId, slot(ka, num), PropertyValue.Number(index.toString())),
                PropertyValueRow(pageId, slot(ka, code), PropertyValue.Text("K$index")),
                PropertyValueRow(pageId, tags, PropertyValue.ListValue),
                PropertyValueRow(pageId, tags.child(PathSegment.Element(ElementId(id(200_000 + index)))), PropertyValue.Text("tag${index % 3}"), positions[0]),
                PropertyValueRow(pageId, tags.child(PathSegment.Element(ElementId(id(300_000 + index)))), PropertyValue.Text("school"), positions[1]),
                PropertyValueRow(pageId, ValuePath.of(PathSegment.Name("source")), PropertyValue.Text("import")),
            )
        }
        val columns = listOf(grade, kind, due).mapIndexed { index, property ->
            FieldRef.Property(assessment, listOf(property)).fieldKey to ColumnConfig(positions[index], 110)
        }.toMap()
        val view = ViewConfig(
            name = "Table",
            query = StoredCode("pages(Assessment)\n  .where(it.grade > 3 && it.kind == \"written\" && \"tag1\" in it.tags())\n  .sort(desc(it.grade), it.title())"),
            columns = columns,
        )
        val request = ViewRequest(null, host, view)
        val evaluator = ViewEvaluator()
        val load = measureTimedValue {
            val index = QueryIndex(listOf(TypeDefinition(assessment, "Assessment")), properties, pages, memberships, "2026-11-15")
            index.loadType(assessment, memberships.map { it.pageId }, rows)
            index
        }
        val index = load.value
        println("MEASURE core load one type with $count items (${rows.size} rows, no SQL): ${load.duration}")
        val first = measureTimedValue { evaluator.evaluate(index, request) }
        println("MEASURE core first evaluation (completeness): ${first.duration}, ${first.value.rows.size} rows")
        assertTrue(first.value.rows.size in 900..1200)
        var times: List<Duration> = emptyList()
        sampled("evaluate") { times = List(20) { measureTimedValue { evaluator.evaluate(index, request) }.duration }.drop(5).sorted() }
        println("MEASURE core evaluate a view: median ${times[times.size / 2]}, max ${times.last()}")
        val edits = ArrayList<Duration>()
        for (round in 0 until 20) {
            val pageId = PageId(id(100_000 + round * 60 + 4))
            val row = PropertyValueRow(pageId, slot(grade), PropertyValue.Number((9 - round % 3).toString()))
            edits += measureTimedValue {
                val delta = index.apply(listOf(RowState(row.rowKey, row)))
                check(first.value.dependencies.affectedBy(delta, index.registry))
                evaluator.evaluate(index, request)
            }.duration
        }
        val sortedEdits = edits.drop(5).sorted()
        println("MEASURE core cell edit (apply + re-evaluation): median ${sortedEdits[sortedEdits.size / 2]}, max ${sortedEdits.last()}")
    }
}

private operator fun <T> List<T>.component6(): T = this[5]
private operator fun <T> List<T>.component7(): T = this[6]
private operator fun <T> List<T>.component8(): T = this[7]
private operator fun <T> List<T>.component9(): T = this[8]
