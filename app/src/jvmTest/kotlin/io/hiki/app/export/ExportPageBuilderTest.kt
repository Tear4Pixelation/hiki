package io.hiki.app.export

import io.hiki.app.databases.DatabaseBackend
import io.hiki.app.databases.DatabasesFixture
import io.hiki.app.properties.StorePageProperties
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterValue
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.fieldKey
import io.hiki.core.lang.LangValue
import io.hiki.core.model.PropertyId
import io.hiki.core.model.ValueType
import io.hiki.core.query.ClosedWorldQueries
import io.hiki.core.query.ViewRequest
import io.hiki.core.query.ViewResult
import io.hiki.core.query.ViewStatus
import io.hiki.core.export.ExportBlock
import io.hiki.core.export.ExportFormat
import io.hiki.core.export.ExportInput
import io.hiki.core.export.ExportPage
import io.hiki.core.export.ExportProperty
import io.hiki.core.export.MathKey
import io.hiki.core.export.PageExport
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [ExportPageBuilder] over a real store (the databases fixture's "Grades" page: text, a database block grouped by
 * kind, Assessment and Task subpages) plus a heading, a list, a GFM table, an inline formula and inline math.
 */
class ExportPageBuilderTest {
    private lateinit var fixture: DatabasesFixture
    private lateinit var builder: ExportPageBuilder

    @BeforeTest
    fun setUp() {
        fixture = DatabasesFixture().open()
        runBlocking {
            val last = fixture.store.loadBlocks(fixture.hostPageId).maxOf { it.position }
            var position: FractionalIndex = last
            val texts = listOf("## Summary", "- first", "- second", "| a | b |\n| --- | --- |\n| 1 | 2 |", "Sum: {= 1 + 2 } and \$x^2\$")
            fixture.store.writer.submit(
                texts.map { text ->
                    position = FractionalIndex.between(position, null)
                    Change.BlockCreate(BlockId.generate(), fixture.hostPageId, position, text)
                },
            )
            fixture.store.awaitIdle()
        }
        builder = ExportPageBuilder(fixture.store.stateView, fixture.backend, StorePageProperties(fixture.store, fixture.engine))
    }

    @AfterTest
    fun tearDown() = fixture.close()

    private fun build(pageId: PageId = fixture.hostPageId, options: ExportOptions = ExportOptions()): ExportPage = runBlocking { builder.build(pageId, options) }

    @Test
    fun fileChipsExportWithTheirCurrentNames() = runBlocking {
        val renamed = io.hiki.core.files.FileId("a".repeat(32))
        val unknown = io.hiki.core.files.FileId("b".repeat(32))
        fun chip(fileId: io.hiki.core.files.FileId, name: String) = io.hiki.core.markdown.FileLinkSyntax.write(fileId, name)
        val last = fixture.store.loadBlocks(fixture.hostPageId).maxOf { it.position }
        fixture.store.writer.submit(
            listOf(Change.BlockCreate(BlockId.generate(), fixture.hostPageId, FractionalIndex.between(last, null), "See ${chip(renamed, "old.csv")} and ${chip(unknown, "kept.csv")}")),
        )
        fixture.store.awaitIdle()
        val page = ExportPageBuilder(fixture.store.stateView, null, null, fileName = { if (it == renamed) "new.csv" else null }).build(fixture.hostPageId)
        assertEquals("See ${chip(renamed, "new.csv")} and ${chip(unknown, "kept.csv")}", (page.blocks.last() as ExportBlock.Text).markdown)
    }

    @Test
    fun blocksInOrderWithTheDatabaseViewAsATableAndFormulaValues() {
        val page = build()
        assertEquals("Grades", page.title)
        assertEquals(emptyList(), page.subpages)
        val texts = page.blocks.filterIsInstance<ExportBlock.Text>().map { it.markdown }
        assertEquals(
            listOf(
                "Grades of this school year.",
                "Notes below the database.",
                "## Summary",
                "- first",
                "- second",
                "| a | b |\n| --- | --- |\n| 1 | 2 |",
                "Sum: 3 and \$x^2\$",
            ),
            texts,
        )
        val database = page.blocks[1] as ExportBlock.Database
        assertEquals("By kind", database.title)
        val table = assertNotNull(database.table)
        assertEquals(listOf("Title", "kind", "grade", "date", "Tags"), table.rows[0])
        // Five complete Assessment pages tagged "school" (Snow Crash report is incomplete: hidden); written first.
        assertEquals(6, table.rowCount)
        val algebra = table.rows.first { it[0] == "Algebra test" }
        assertEquals("written", algebra[1])
        assertEquals("1.7", algebra[2])
        assertTrue(algebra[3].contains("2026"), algebra[3])
        assertEquals("#school #maths", algebra[4])
        assertEquals(io.hiki.core.markdown.ColumnAlignment.End, table.alignments[2])
        // Grouped by kind, sorted by grade descending inside each group.
        assertEquals(listOf("Physics quiz", "Essay on Kafka", "Algebra test", "Oral exam", "Presentation"), table.rows.drop(1).map { it[0] })
    }

    /** Adds a computed property [name] with [code] to Assessment (every Assessment page then has its value). */
    private fun addComputed(name: String, code: String): PropertyId {
        val property = PropertyId.generate()
        runBlocking {
            val last = fixture.registry.liveProperties(fixture.assessment).maxOf { it.position }
            fixture.store.writer.submit(
                listOf(
                    Change.PropertyCreate(property, fixture.assessment, name, ValueType.Computed, position = FractionalIndex.between(last, null)),
                    Change.PropertySetFormula(property, StoredCode(code)),
                ),
            )
            fixture.engine.awaitApplied()
        }
        return property
    }

    private fun addHostBlock(text: String) = runBlocking {
        val last = fixture.store.loadBlocks(fixture.hostPageId).maxOf { it.position }
        fixture.store.writer.submit(listOf(Change.BlockCreate(BlockId.generate(), fixture.hostPageId, FractionalIndex.between(last, null), text)))
        fixture.store.awaitIdle()
    }

    private fun textOf(page: ExportPage): String = page.blocks.joinToString("\n") { block ->
        when (block) {
            is ExportBlock.Text -> block.markdown
            is ExportBlock.Database -> block.table?.rows.orEmpty().joinToString("\n") { it.joinToString(" | ") }
        }
    } + "\n" + page.properties.joinToString("\n") { "${it.name}: ${it.value} ${it.children}" }

    /** The site of the privacy tests: the host page, Algebra test (grade 1.7) and Oral exam (grade 2.0). */
    private val published: Set<PageId> by lazy { setOf(fixture.hostPageId, fixture.pages.getValue("Algebra test"), fixture.pages.getValue("Oral exam")) }

    private val essay: PageId get() = fixture.pages.getValue("Essay on Kafka")

    /** No title and no value only an unpublished page has (Essay on Kafka's grade 2.3, the all-pages totals) in [text]. */
    private fun assertNoLeak(text: String, vararg values: String) {
        for ((title, pageId) in fixture.pages) if (pageId !in published) assertTrue(title !in text, "an unpublished page's title leaked: $title\n$text")
        for (value in values) assertTrue(value !in text, "an unpublished value leaked: $value\n$text")
    }

    /**
     * Publishing (docs/publish.md §2.1): nothing of unpublished pages reaches the bundle. Values are computed where only
     * the site's pages exist: database rows of unpublished pages are left out, a formula over the page's own properties
     * shows normally, a rollup and a count total the published pages only, a relation to an unpublished page drops out,
     * and a linked property of an unpublished page reads "Not published" (its value can't be computed from the site).
     */
    @Test
    fun aPublishedPageLeaksNoValueOfUnpublishedPages() {
        val algebra = fixture.pages.getValue("Algebra test")
        addComputed("double", "this.grade * 2")
        addComputed("total", "pages(Assessment).grade.sum()")
        addComputed("assessments", "pages(Assessment).count()")
        addComputed("essay grade", "page(\"${essay.value}\").getProperty(\"${fixture.grade.value}\")")
        addHostBlock("Essay: {= page(\"${essay.value}\").getProperty(\"${fixture.grade.value}\") } and all: {= pages(Assessment).grade.sum() }")
        // Without the site the values read every page (so the assertions below would see a leak).
        val everything = build(algebra).properties.associate { it.name to it.value }
        assertEquals("3.4", everything["double"], "$everything")
        assertEquals(9.8, everything.getValue("total").toDouble(), 1e-9)
        assertEquals("5", everything["assessments"])
        assertEquals("2.3", everything["essay grade"])

        val options = ExportOptions(includeProperties = true, publishedPages = published)
        val host = build(options = options)
        val database = host.blocks[1] as ExportBlock.Database
        val table = assertNotNull(database.table)
        assertEquals(listOf("Algebra test", "Oral exam"), table.rows.drop(1).map { it[0] }, "only the published rows")
        assertEquals(listOf(algebra, fixture.pages.getValue("Oral exam")), database.rowPageIds)
        val hostText = textOf(host)
        assertTrue("Sum: 3 and" in hostText, hostText)
        assertTrue("Essay: Not published and all: 3.7" in hostText, hostText)
        assertNoLeak(hostText, "2.3", "9.8")

        val page = build(algebra, options)
        val shown = page.properties.associate { it.name to it.value }
        assertEquals("3.4", shown["double"], "a formula over the page's own properties shows normally")
        assertEquals(3.7, shown.getValue("total").toDouble(), 1e-9, "the rollup sums the published pages only")
        assertEquals("2", shown["assessments"], "the count counts the published pages only")
        assertEquals("–", shown["essay grade"], "a relation to an unpublished page drops out")
        assertNoLeak(textOf(page), "2.3", "9.8")
    }

    /** Footer aggregates (D6) over the site's pages: "By kind" counts and averages the published rows only. */
    @Test
    fun databaseFooterAggregatesCountThePublishedRowsOnly() {
        val view = (fixture.gradesConfig().views.getValue(fixture.tableSlot) as ViewSlot.Local).view
        val request = ViewRequest(fixture.blockId, fixture.hostPageId, view)
        val gradeKey = fixture.field(fixture.assessment, fixture.grade).fieldKey
        fun ViewResult.footerValue(key: String) = (assertNotNull(footer).cells.getValue(key) as FooterValue.Single).value
        val everything = runBlocking { fixture.backend.evaluate(request) }
        assertEquals(LangValue.Number(5.0), everything.footerValue(FieldRef.Title.fieldKey))

        val closedWorld = assertNotNull(runBlocking { fixture.backend.closedWorld(published) })
        val result = closedWorld.evaluate(request)
        assertEquals(ViewStatus.Ready, result.status)
        assertEquals(LangValue.Number(2.0), result.footerValue(FieldRef.Title.fieldKey))
        assertEquals(1.85, (result.footerValue(gradeKey) as LangValue.Number).value, 1e-9)
    }

    /** Without a closed world (no query engine for it) computed values can't be computed from the site: "Not published". */
    @Test
    fun withoutAClosedWorldComputedValuesReadNotPublished() {
        val algebra = fixture.pages.getValue("Algebra test")
        addComputed("double", "this.grade * 2")
        val backend = object : DatabaseBackend by fixture.backend {
            override suspend fun closedWorld(pages: Set<PageId>): ClosedWorldQueries? = null
        }
        val fallback = ExportPageBuilder(fixture.store.stateView, backend, StorePageProperties(fixture.store, fixture.engine))
        val options = ExportOptions(includeProperties = true, publishedPages = published)
        val host = runBlocking { fallback.build(fixture.hostPageId, options) }
        val table = assertNotNull((host.blocks[1] as ExportBlock.Database).table)
        assertEquals(listOf("Algebra test", "Oral exam"), table.rows.drop(1).map { it[0] })
        assertTrue("Sum: Not published and" in textOf(host), textOf(host))
        assertNoLeak(textOf(host))
        val page = runBlocking { fallback.build(algebra, options) }
        assertEquals(ExportProperty("double", "Not published"), page.properties.first { it.name == "double" })
    }

    @Test
    fun defaultPageLinksExportWithTheCurrentTitleAndCustomOnesAsWritten() {
        val host = fixture.hostPageId.value
        val unknown = "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b"
        val text = "See [Old name](hiki:page/$host), [my words](hiki:page/$host \"custom\") and [Gone](hiki:page/$unknown)."
        runBlocking {
            val last = fixture.store.loadBlocks(fixture.hostPageId).maxOf { it.position }
            fixture.store.writer.submit(listOf(Change.BlockCreate(BlockId.generate(), fixture.hostPageId, FractionalIndex.between(last, null), text)))
            fixture.store.awaitIdle()
        }
        val exported = build().blocks.filterIsInstance<ExportBlock.Text>().last().markdown
        assertEquals("See [Grades](hiki:page/$host), [my words](hiki:page/$host \"custom\") and [Gone](hiki:page/$unknown).", exported)
    }

    @Test
    fun formulasKeepTheirCodeWhenValuesAreOff() {
        val page = build(options = ExportOptions(inlineFormulaValues = false))
        assertTrue(page.blocks.any { it is ExportBlock.Text && it.markdown == "Sum: {= 1 + 2 } and \$x^2\$" })
    }

    @Test
    fun subpagesWithTheirPropertiesInSidebarOrder() {
        val page = build(options = ExportOptions(includeSubpages = true))
        assertEquals(
            listOf("Algebra test", "Essay on Kafka", "Physics quiz", "Oral exam", "Presentation", "Snow Crash report", "Write Q4 report", "Tax return", "Plan holidays", "Book dentist"),
            page.subpages.map { it.title },
        )
        val algebra = page.subpages.first { it.title == "Algebra test" }
        assertEquals(ExportProperty("Tags", "#school #maths"), algebra.properties[0])
        val byName = algebra.properties.associateBy { it.name }
        assertEquals("written", byName.getValue("kind").value)
        assertEquals("1.7", byName.getValue("grade").value)
        assertEquals("", byName.getValue("weight").value)
        assertEquals("Missing", page.subpages.first { it.title == "Snow Crash report" }.properties.first { it.name == "grade" }.value)
        // An instance (Deadline `review`) with its fields as children.
        val review = page.subpages.first { it.title == "Tax return" }.properties.first { it.name == "review" }
        assertEquals("Mara", review.children.first { it.name == "owner" }.value)
        assertEquals(emptyList(), build(options = ExportOptions(includeProperties = false, includeSubpages = true)).subpages[0].properties)
    }

    @Test
    fun linkedPagesComeAfterTheSubpagesOnceAndOnlyWhenReadable() {
        val other = PageId.generate()
        val unknown = PageId.generate()
        val algebra = build(options = ExportOptions(includeSubpages = true)).subpages.first { it.title == "Algebra test" }.id
        runBlocking {
            val last = fixture.store.loadBlocks(fixture.hostPageId).maxOf { it.position }
            val first = FractionalIndex.between(last, null)
            fixture.store.writer.submit(
                listOf(
                    Change.PageCreate(other, null, FractionalIndex.between(null, null), "Reading list"),
                    Change.BlockCreate(BlockId.generate(), other, FractionalIndex.between(null, null), "Back to [Grades](hiki:page/${fixture.hostPageId.value})"),
                    // The other page twice, an unknown page (not on this device: not readable) and a subpage.
                    Change.BlockCreate(BlockId.generate(), fixture.hostPageId, first, "See [Reading list](hiki:page/${other.value}) and [gone](hiki:page/${unknown.value})"),
                    Change.BlockCreate(BlockId.generate(), fixture.hostPageId, FractionalIndex.between(first, null), "Again [Reading list](hiki:page/${other.value}), [Algebra](hiki:page/${algebra.value})"),
                ),
            )
            fixture.store.awaitIdle()
        }
        // Off by default.
        assertEquals(emptyList(), build().linkedPages)
        // Without subpages a linked subpage is appended too; each page once; the unknown one never; one level deep.
        val alone = build(options = ExportOptions(includeLinkedPages = true))
        assertEquals(listOf(other, algebra), alone.linkedPages.map { it.id })
        assertTrue(alone.linkedPages.all { it.linkedPages.isEmpty() && it.subpages.isEmpty() })
        // With subpages the subpage is already in the export: only the other page, after them.
        val withSubpages = build(options = ExportOptions(includeSubpages = true, includeLinkedPages = true))
        assertEquals(listOf(other), withSubpages.linkedPages.map { it.id })
        assertEquals(other, withSubpages.allPages().last().id)
        // In the HTML export the link becomes an anchor to the appended page.
        val html = PageExport.export(ExportInput(alone), ExportFormat.Html).bytes.decodeToString()
        assertTrue(html.contains("href=\"#") && html.indexOf("Reading list</h1>") > html.indexOf("See "), "the linked page follows the page")
    }

    @Test
    fun markdownExportOfTheBuiltPage() {
        val page = build()
        val file = PageExport.export(ExportInput(page), ExportFormat.Markdown)
        assertEquals("Grades.md", file.name)
        val markdown = file.bytes.decodeToString()
        assertTrue(markdown.startsWith("# Grades\n"), markdown)
        assertTrue(markdown.contains("Grades of this school year.\n\n**By kind**\n\n| Title "), markdown)
        assertTrue(Regex("""\| Algebra test +\| written +\| +1\.7 \|""").containsMatchIn(markdown), markdown)
        // Numbers as entered ("2.0"), like the table's cells.
        assertTrue(Regex("""\| Oral exam +\| oral +\| +2\.0 \|""").containsMatchIn(markdown), markdown)
        assertTrue(markdown.contains("## Summary\n\n- first\n- second\n\n| a | b |\n| --- | --- |\n| 1 | 2 |\n\nSum: 3 and \$x^2\$\n"), markdown)
        assertEquals(setOf(MathKey("x^2", display = false)), PageExport.mathSources(page))

        val withSubpages = PageExport.export(ExportInput(build(options = ExportOptions(includeSubpages = true))), ExportFormat.Markdown)
        assertEquals("Grades.zip", withSubpages.name)
        val algebra = build(fixture.pages.getValue("Algebra test"))
        val front = PageExport.export(ExportInput(algebra), ExportFormat.Markdown).bytes.decodeToString()
        assertTrue(front.startsWith("---\n\"Tags\": \"#school #maths\"\n\"kind\": \"written\"\n\"grade\": \"1.7\"\n"), front)
    }
}
