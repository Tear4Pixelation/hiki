package io.hiki.storage

import io.hiki.core.model.BlockId
import io.hiki.core.model.ElementId
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.properties.planDescriptionPage
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.OrphanedValues
import io.hiki.core.properties.planDeleteType
import io.hiki.core.properties.planRetype
import io.hiki.core.properties.rankTypeChoices
import io.hiki.core.properties.suggestPropertyNames
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.measureTimedValue

/**
 * Rough numbers for docs/properties.md §5.3 ("decide and measure: 10k pages"): query by type and the bulk changes on
 * a client SQLite store. Skipped unless `HIKI_MEASURE=1` is set, since it takes a while; prints its results.
 */
class PropertyScaleMeasurement {
    @Test
    fun tenThousandTypedPages() {
        if (System.getenv("HIKI_MEASURE") != "1") return
        val directory = newTestDirectory()
        try {
            runBlocking { measure(directory) }
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun measure(directory: File) {
        val store = openTestStore(directory)
        val runtime = Runtime.getRuntime()
        fun usedMegabytes(): Long {
            System.gc()
            return (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
        }
        val heapBefore = usedMegabytes()
        val book = TypeId.generate()
        val deadline = TypeId.generate()
        val due = PropertyId.generate()
        val title = PropertyId.generate()
        val pages = PropertyId.generate()
        val review = PropertyId.generate()
        val tags = PropertyId.generate()
        store.commit(
            listOf(
                Change.TypeCreate(book, "Book"),
                Change.TypeCreate(deadline, "Deadline"),
                Change.PropertyCreate(due, deadline, "due", ValueType.Date, position = FractionalIndex("a0")),
                Change.PropertyCreate(title, book, "title", ValueType.Text, position = FractionalIndex("a0")),
                Change.PropertyCreate(pages, book, "pages", ValueType.Text, position = FractionalIndex("a1")),
                Change.PropertyCreate(review, book, "review", ValueType.TypeRef(deadline), position = FractionalIndex("a2")),
                Change.PropertyCreate(tags, book, "keywords", ValueType.ListOf(ValueType.Text), position = FractionalIndex("a3")),
            ),
        )
        val pageCount = 10_000
        val positions = FractionalIndex.nBetween(null, null, pageCount)
        val setup = measureTimedValue {
            for (chunk in (0 until pageCount).chunked(PAGES_PER_OPERATION)) {
                val changes = chunk.flatMap { index ->
                    val pageId = PageId.generate()
                    val reviewPath = ValuePath.of(PathSegment.Property(review))
                    val tagsPath = ValuePath.of(PathSegment.Property(tags))
                    val topicsPath = ValuePath.of(PathSegment.Name("topics"))
                    listOf(
                        Change.PageCreate(pageId, null, positions[index], "Book $index"),
                        Change.PageAddType(pageId, book),
                        Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(title)), PropertyValue.Text("Title $index")),
                        // Every tenth page has a page count that will not convert to a number.
                        Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(pages)), PropertyValue.Text(if (index % 10 == 0) "many" else "$index")),
                        Change.ValueSet(pageId, reviewPath, PropertyValue.Instance(deadline)),
                        Change.ValueSet(pageId, reviewPath.child(PathSegment.Property(due)), PropertyValue.Date("2026-12-01")),
                        Change.ValueSet(pageId, tagsPath, PropertyValue.ListValue),
                        Change.ValueSet(pageId, tagsPath.child(PathSegment.Element(ElementId.generate())), PropertyValue.Text("fiction"), FractionalIndex("a0")),
                        // Own properties for the "+ Add property" queries (B5): 500 distinct names, a number, a list.
                        Change.ValueSet(pageId, ValuePath.of(PathSegment.Name("note ${index % 500}")), PropertyValue.Text("n")),
                        Change.ValueSet(pageId, ValuePath.of(PathSegment.Name("rating")), PropertyValue.Number("${index % 5}")),
                        Change.ValueSet(pageId, topicsPath, PropertyValue.ListValue),
                        Change.ValueSet(pageId, topicsPath.child(PathSegment.Element(ElementId.generate())), PropertyValue.Text("sea"), FractionalIndex("a0")),
                        Change.ValueSet(pageId, topicsPath.child(PathSegment.Element(ElementId.generate())), PropertyValue.Text("war"), FractionalIndex("a1")),
                    )
                }
                store.commit(changes)
            }
        }
        val heapAfterSetup = usedMegabytes()
        // B5: loaded once when "+ Add property" opens, then filtered in memory on every keystroke.
        val usage = measureTimedValue { store.loadPropertyUsage() }
        assertEquals(502, usage.value.adHocNames.size)
        val registry = store.loadTypeRegistry()
        val typed = "note 12"
        val keystrokes = measureTimedValue {
            (1..typed.length).map { length -> suggestPropertyNames(usage.value, typed.take(length)) }
        }
        assertEquals("note 12", keystrokes.value.last().first().name)
        val ranking = measureTimedValue { rankTypeChoices(registry, usage.value) }
        val books = measureTimedValue { store.findInstances(book) }
        val deadlines = measureTimedValue { store.findInstances(deadline) }
        assertEquals(pageCount, books.value.count { it.complete })
        assertEquals(pageCount, deadlines.value.count { it.complete })

        // The type editor (ui-types.md T2–T5), with a 600-block description on Book.
        val descriptionPage = descriptionPageIdOf(book)
        val blockPositions = FractionalIndex.nBetween(null, null, DESCRIPTION_BLOCKS)
        val descriptionBlocks = List(DESCRIPTION_BLOCKS) { Change.BlockCreate(BlockId.generate(), descriptionPage, blockPositions[it], "Line $it of the description") }
        store.commit(planDescriptionPage(book, null) + descriptionBlocks.take(400))
        store.commit(descriptionBlocks.drop(400))
        val summaries = measureTimedValue { store.loadTypeSummaries() }
        assertEquals(pageCount, summaries.value.single { it.typeId == book }.pageCount)
        assertEquals(0, summaries.value.single { it.typeId == book }.incompletePageCount)
        val usedBy = measureTimedValue { store.pagesOfType(book) }
        assertEquals(pageCount, usedBy.value.size)
        val removePreview = measureTimedValue { store.previewRemoveProperty(title) }
        assertEquals(pageCount, removePreview.value.valueCount)
        val duplicatePlan = measureTimedValue { store.planDuplicateType(book)!! }
        val duplicate = measureTimedValue { store.commit(duplicatePlan.value.changes) }
        assertEquals(DESCRIPTION_BLOCKS, store.loadBlocks(descriptionPageIdOf(duplicatePlan.value.typeId)).size)

        val isbn = PropertyId.generate()
        store.commit(listOf(Change.PropertyCreate(isbn, book, "isbn", ValueType.Text, position = FractionalIndex("a4"))))
        val fill = measureTimedValue { store.commit(listOf(Change.PropertyFillMissing(isbn, PropertyValue.Text("unknown")))) }
        val preview = measureTimedValue { store.writer.inTransaction { view, _ -> planRetype(view, pages, ValueType.Number) } }
        assertEquals(pageCount / 10, preview.value.preview.fails.size)
        val convert = measureTimedValue { store.commit(preview.value.changes) }
        val revertMark = (convert.value.inverse.first().change as Change.ValueRevertBulk).mark
        val revert = measureTimedValue { store.commit(listOf(Change.ValueRevertBulk(revertMark))) }
        // T2 again with every Book page incomplete (isbn missing everywhere, 1k pages with a non-number page count).
        val incompleteSummaries = measureTimedValue { store.loadTypeSummaries() }
        assertEquals(pageCount, incompleteSummaries.value.single { it.typeId == book }.incompletePageCount)
        // B.3: deleting Deadline, embedded in all 10k pages: the dialog's dry run, then the operation (kept as groups).
        val deletionPreview = measureTimedValue { store.previewTypeDeletion(deadline) }
        assertEquals(pageCount, deletionPreview.value.instances.size)
        val deletion = measureTimedValue {
            store.commit(planDeleteType(deadline, OrphanedValues.Keep, deletionPreview.value.dependentProperties))
        }
        val heapAtEnd = usedMegabytes()
        store.close()
        val databaseBytes = File(directory, "client.db").length()

        println(
            """
            |Property scale measurement ($pageCount Book pages, 8 typed rows each incl. an embedded Deadline and a list,
            |plus 5 own rows: one of 500 note names, a number, a list of two):
            |  setup (${(pageCount + PAGES_PER_OPERATION - 1) / PAGES_PER_OPERATION} operations): ${setup.duration}
            |  B5 loadPropertyUsage (${usage.value.adHocNames.size} names): ${usage.duration}
            |  B5 suggestPropertyNames, ${typed.length} keystrokes: ${keystrokes.duration} in all
            |  B5 rankTypeChoices: ${ranking.duration}
            |  findInstances(Book), all complete: ${books.duration}
            |  findInstances(Deadline), embedded at depth 1: ${deadlines.duration}
            |  T2 loadTypeSummaries (all complete): ${summaries.duration}; all incomplete: ${incompleteSummaries.duration}
            |  T3 pagesOfType(Book), $pageCount pages: ${usedBy.duration}
            |  T4 previewRemoveProperty(title), $pageCount values: ${removePreview.duration}
            |  T5 planDuplicateType(Book) read: ${duplicatePlan.duration}; applied ($DESCRIPTION_BLOCKS-block description): ${duplicate.duration}
            |  property.fillMissing on $pageCount pages: ${fill.duration}
            |  retype preview (planRetype, Text -> Number): ${preview.duration}
            |  setValueType + convertValues: ${convert.duration}
            |  value.revertBulk of the conversion: ${revert.duration}
            |  B.3 previewTypeDeletion(Deadline), ${deletionPreview.value.instances.size} instances: ${deletionPreview.duration}
            |  B.3 planDeleteType(Deadline) applied, instances to groups: ${deletion.duration}
            |  heap used: before ${heapBefore} MB, after setup ${heapAfterSetup} MB, at end ${heapAtEnd} MB
            |  database file: ${databaseBytes / (1024 * 1024)} MB (never synced: the outbox and before-images hold every operation)
            """.trimMargin(),
        )
    }

    private companion object {
        /** 13 changes per page, below the 500-change limit. */
        const val PAGES_PER_OPERATION = 35

        /** Blocks of Book's description, above the 500-change limit, to show the duplicate copies it in one change. */
        const val DESCRIPTION_BLOCKS = 600
    }
}
