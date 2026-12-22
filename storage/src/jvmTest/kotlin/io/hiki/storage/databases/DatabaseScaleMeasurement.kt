package io.hiki.storage.databases

import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.fieldKey
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.ReservedProperties
import io.hiki.core.query.ViewRequest
import io.hiki.core.query.ViewResult
import io.hiki.storage.commit
import io.hiki.storage.newTestDirectory
import io.hiki.storage.openTestStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue

/**
 * The D4.4 targets on a client SQLite store with 10k pages (13 value rows each) and 200k blocks. Skipped unless
 * `HIKI_MEASURE=1`; prints its results (docs/databases.md D4.4 "As built").
 */
class DatabaseScaleMeasurement {
    @Test
    fun tenThousandPagesTwoHundredThousandBlocks() {
        if (System.getenv("HIKI_MEASURE") != "1") return
        val directory = newTestDirectory()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking { measure(directory, scope) }
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    private suspend fun measure(directory: java.io.File, scope: CoroutineScope) {
        val store = openTestStore(directory)
        val runtime = Runtime.getRuntime()
        fun usedMegabytes(): Double {
            repeat(3) { System.gc() }
            return (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
        }
        val assessment = TypeId.generate()
        val grade = PropertyId.generate()
        val kind = PropertyId.generate()
        val test = PropertyId.generate()
        val due = PropertyId.generate()
        val note = PropertyId.generate()
        val weight = PropertyId.generate()
        val ka = PropertyId.generate()
        val num = PropertyId.generate()
        val code = PropertyId.generate()
        val written = SelectChoice(ChoiceId.generate(), "written")
        val oral = SelectChoice(ChoiceId.generate(), "oral")
        store.commit(
            listOf(
                Change.TypeCreate(assessment, "Assessment"),
                Change.PropertyCreate(grade, assessment, "grade", ValueType.Number, position = FractionalIndex("a0")),
                Change.PropertyCreate(kind, assessment, "kind", ValueType.Select(listOf(written, oral)), position = FractionalIndex("a1")),
                Change.PropertyCreate(test, assessment, "test", ValueType.Text, position = FractionalIndex("a2")),
                Change.PropertyCreate(due, assessment, "due", ValueType.Date, position = FractionalIndex("a3")),
                Change.PropertyCreate(note, assessment, "note", ValueType.Text, position = FractionalIndex("a4")),
                Change.PropertyCreate(weight, assessment, "weight", ValueType.Number, position = FractionalIndex("a5")),
                Change.PropertyCreate(ka, assessment, "ka", ValueType.Group, position = FractionalIndex("a6")),
                Change.PropertyCreateChild(num, ka, "num", ValueType.Number, position = FractionalIndex("a0")),
                Change.PropertyCreateChild(code, ka, "code", ValueType.Text, position = FractionalIndex("a1")),
            ),
        )
        fun slot(first: PropertyId, second: PropertyId? = null) = ValuePath(listOfNotNull(first, second).map { PathSegment.Property(it) })
        val host = PageId.generate()
        store.commit(listOf(Change.PageCreate(host, null, FractionalIndex("a0"), "Host")))
        val pageCount = 10_000
        val blocksPerPage = 20
        val positions = FractionalIndex.nBetween(null, null, pageCount)
        val blockPositions = FractionalIndex.nBetween(null, null, blocksPerPage)
        val pages = ArrayList<PageId>(pageCount)
        val setup = measureTimedValue {
            for (chunk in (0 until pageCount).chunked(10)) {
                val changes = chunk.flatMap { index ->
                    val pageId = PageId.generate().also(pages::add)
                    val tags = ReservedProperties.TAGS_PATH
                    // 13 value rows: 6 typed values, the ka group and its 2 values, the tags list and 2 tags, 1 own value.
                    listOf(
                        Change.PageCreate(pageId, null, positions[index], "Assessment $index"),
                        Change.PageAddType(pageId, assessment),
                        Change.ValueSet(pageId, slot(grade), PropertyValue.Number((index % 10).toString())),
                        Change.ValueSet(pageId, slot(kind), PropertyValue.Select(if (index % 2 == 0) written.id else oral.id)),
                        Change.ValueSet(pageId, slot(test), PropertyValue.Text("Test $index")),
                        Change.ValueSet(pageId, slot(due), PropertyValue.Date("2026-12-${(index % 28 + 1).toString().padStart(2, '0')}")),
                        Change.ValueSet(pageId, slot(note), PropertyValue.Text("note")),
                        Change.ValueSet(pageId, slot(weight), PropertyValue.Number("0.5")),
                        Change.ValueSet(pageId, slot(ka), PropertyValue.Group),
                        Change.ValueSet(pageId, slot(ka, num), PropertyValue.Number(index.toString())),
                        Change.ValueSet(pageId, slot(ka, code), PropertyValue.Text("K$index")),
                        Change.ValueSet(pageId, tags, PropertyValue.ListValue),
                        Change.ValueSet(pageId, tags.child(PathSegment.Element(ElementId.generate())), PropertyValue.Text("tag${index % 3}"), FractionalIndex("a0")),
                        Change.ValueSet(pageId, tags.child(PathSegment.Element(ElementId.generate())), PropertyValue.Text("school"), FractionalIndex("a1")),
                        Change.ValueSet(pageId, ValuePath.of(PathSegment.Name("source")), PropertyValue.Text("import")),
                    ) + (0 until blocksPerPage).map { blockIndex ->
                        Change.BlockCreate(BlockId.generate(), pageId, blockPositions[blockIndex], "Block $blockIndex of page $index with some text")
                    }
                }
                store.commit(changes)
            }
        }
        println("MEASURE setup: ${pageCount} pages, ${pageCount * blocksPerPage} blocks written in ${setup.duration}")

        val gradeColumn = FieldRef.Property(assessment, listOf(grade))
        val kindColumn = FieldRef.Property(assessment, listOf(kind))
        val dueColumn = FieldRef.Property(assessment, listOf(due))
        val view = ViewConfig(
            name = "Table",
            query = StoredCode("pages(Assessment)\n  .where(it.grade > 3 && it.kind == \"written\" && \"tag1\" in it.tags())\n  .sort(desc(it.grade), it.title())"),
            columns = listOf(gradeColumn, kindColumn, dueColumn).mapIndexed { index, field -> field.fieldKey to ColumnConfig(FractionalIndex("a$index"), 110) }.toMap(),
        )
        val request = ViewRequest(null, host, view)

        val heapBefore = usedMegabytes()
        val engine = DatabaseEngine(store, scope, { "2026-11-15" })
        val indexBuild = measureTimedValue { engine.registry() }.duration
        val typeLoad = measureTimedValue { engine.holders(listOf(assessment)) }.duration
        val heapAfter = usedMegabytes()
        println("MEASURE index of pages, memberships, registry: $indexBuild")
        println("MEASURE load one type with $pageCount items (one SQL read + index): $typeLoad")
        println("MEASURE index memory: ${"%.1f".format(heapAfter - heapBefore)} MB")

        run {
            val arguments = listOf(io.hiki.core.sql.SqlValue.Text(assessment.value), io.hiki.core.sql.SqlValue.Text(assessment.value))
            val sqlOnly = measureTimedValue { store.read { it.query(DatabaseEngine.SELECT_TYPE_VALUES, arguments) { row -> row.text(2).length } }.size }
            val probe = io.hiki.core.query.QueryIndex(emptyList(), emptyList(), emptyList(), emptyList(), "2026-11-15")
            val read = measureTimedValue { store.read { DatabaseEngine.loadTypeRows(it, assessment, probe) }.second.size }
            println("MEASURE   of which (again, warm) the SQL read alone: ${sqlOnly.duration}; read and decode: ${read.duration}, ${read.value} rows")
        }
        val first = measureTimedValue { engine.evaluate(request) }
        println("MEASURE first evaluation (completeness of every item): ${first.duration}, ${first.value.rows.size} rows")
        println("MEASURE index memory after the first evaluation: ${"%.1f".format(usedMegabytes() - heapBefore)} MB")
        val evaluations = List(15) { measureTimedValue { engine.evaluate(request) }.duration }.drop(5).sorted()
        println("MEASURE evaluate a view (3 conditions, sort, $pageCount items -> ${first.value.rows.size} rows): median ${evaluations[evaluations.size / 2]}, max ${evaluations.last()}")
        assertTrue(first.value.rows.size in 900..1200, "about 1k rows (${first.value.rows.size})")

        val results = Channel<ViewResult>(Channel.UNLIMITED)
        val observer = scope.launch { engine.observeView(request).collect { results.send(it) } }
        withTimeout(30_000) { results.receive() }
        val edits = ArrayList<Duration>()
        fun gradeOf(result: ViewResult, pageId: PageId): Double? =
            ((result.rows.firstOrNull { it.pageId == pageId }?.cells?.get(gradeColumn.fieldKey)?.values?.singleOrNull()?.state
                as? io.hiki.core.query.CellState.Present)?.value as? io.hiki.core.lang.LangValue.Number)?.value
        for (round in 0 until 20) {
            // Pages 6k + 4 are written and tagged tag1: they match whenever their grade is above 3.
            val pageId = pages[round * 60 + 4]
            val newGrade = 9.0 - round % 3
            val started = TimeSource.Monotonic.markNow()
            store.writer.enqueue(listOf(Change.ValueSet(pageId, slot(grade), PropertyValue.Number(newGrade.toInt().toString()))))
            while (gradeOf(withTimeout(30_000) { results.receive() }, pageId) != newGrade) Unit
            edits += started.elapsedNow()
        }
        val sortedEdits = edits.drop(5).sorted()
        println("MEASURE cell edit -> updated view (commit, event, index, re-evaluation): median ${sortedEdits[sortedEdits.size / 2]}, max ${sortedEdits.last()}")
        observer.cancel()
        engine.close()
        store.close()
    }
}
