package io.hiki.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.hiki.core.markdown.InlineParser
import io.hiki.core.model.BlockId
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.planSetTags
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime

/** Page search on a real (JVM, bundled) SQLite store: scopes, trash, markup, and the 10k pages / 200k blocks timing. */
class PageSearchTest {
    private val dataDirectory = newTestDirectory()

    @AfterTest
    fun deleteDataDirectory() {
        dataDirectory.deleteRecursively()
    }

    private val positions = FractionalIndex.nBetween(null, null, 8)

    private fun page(pageId: PageId, title: String, parentId: PageId? = null, index: Int = 0): Change =
        Change.PageCreate(pageId, parentId, positions[index], title)

    private fun blocks(pageId: PageId, vararg texts: String): List<Change> {
        val blockPositions = FractionalIndex.nBetween(null, null, texts.size)
        return texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, blockPositions[index], text) }
    }

    private val projects = PageId.generate()
    private val hiki = PageId.generate()
    private val sync = PageId.generate()
    private val trek = PageId.generate()
    private val trashed = PageId.generate()
    private val underTrashed = PageId.generate()

    private suspend fun seededStore(): SqliteHikiStore {
        val store = openTestStore(dataDirectory)
        store.commit(
            listOf(
                page(projects, "Projects", index = 0),
                page(hiki, "Hiki", projects, 0),
                page(sync, "Operations and sync", hiki, 0),
                page(trek, "Trek planner", projects, 1),
                page(trashed, "Old sync notes", index = 1),
                page(underTrashed, "Inside the trash", trashed, 0),
            ) +
                blocks(projects, "Everything that has an end date.") +
                blocks(hiki, "# Hiki", "Local-first, always with a **server**.", "Operations **sync** through the server.") +
                blocks(sync, "Every edit is an operation. Operations sync through the server.") +
                blocks(trek, "Route, huts and the packing list.", "Sync offline maps before leaving.") +
                blocks(trashed, "sync sync sync") +
                blocks(underTrashed, "also about sync"),
        )
        store.commit(listOf(Change.PageDelete(trashed)))
        return store
    }

    @Test
    fun titleScopeFindsVisibleTitlesOnly() = runTest {
        val store = seededStore()
        val hits = store.searchPages("SYNC", inTitles = true, inContent = false)
        assertEquals(listOf(sync), hits.titleMatches)
        assertEquals(emptyList(), hits.contentMatches)
        assertEquals(listOf(projects), store.searchPages("  pro ", inTitles = true, inContent = false).titleMatches)
        store.close()
    }

    @Test
    fun contentScopeReturnsTheFirstMatchingBlockAsShown() = runTest {
        val store = seededStore()
        val hits = store.searchPages("sync", inTitles = false, inContent = true)
        assertEquals(emptyList(), hits.titleMatches)
        val byPage = hits.contentMatches.associate { it.pageId to it.text }
        // Trashed pages and pages under a trashed page are left out.
        assertEquals(setOf(hiki, sync, trek), byPage.keys)
        // The first matching block in block order, as displayed (markers hidden).
        assertEquals("Operations sync through the server.", byPage[hiki])
        assertEquals("Sync offline maps before leaving.", byPage[trek])
        store.close()
    }

    @Test
    fun bothScopesNeverRepeatTitleHitsUnderContent() = runTest {
        val store = seededStore()
        val hits = store.searchPages("sync", inTitles = true, inContent = true)
        assertEquals(listOf(sync), hits.titleMatches)
        assertEquals(setOf(hiki, trek), hits.contentMatches.map { it.pageId }.toSet())
        store.close()
    }

    @Test
    fun restoredPagesAreFoundAgain() = runTest {
        val store = seededStore()
        store.commit(listOf(Change.PageRestore(trashed)))
        val hits = store.searchPages("sync", inTitles = true, inContent = true)
        assertEquals(setOf(sync, trashed), hits.titleMatches.toSet())
        assertTrue(hits.contentMatches.any { it.pageId == underTrashed })
        store.close()
    }

    @Test
    fun markupAndLinkTargetsDoNotMatchButLaterBlocksDo() = runTest {
        val store = openTestStore(dataDirectory)
        val linking = PageId.generate()
        store.commit(
            listOf(page(projects, "Projects"), page(linking, "Links", index = 1)) +
                blocks(linking, "See " + InlineParser.pageLink("Projects", projects), "**bold** text", "a hiki:page mention"),
        )
        // "hiki:page" is in the first block's link target, so that block is skipped; the third block matches.
        val hits = store.searchPages("hiki:page", inTitles = true, inContent = true)
        assertEquals(listOf(ContentMatch(linking, "a hiki:page mention")), hits.contentMatches)
        // Markers are not part of the searchable text: the snippet hides them and "**" does not match at all. (A query
        // spanning a marker, such as "bold text", is not found: SQL narrows on the raw text; see ui-search.md.)
        assertEquals(listOf(ContentMatch(linking, "bold text")), store.searchPages("BOLD", inTitles = false, inContent = true).contentMatches)
        assertEquals(PageSearchHits.None, store.searchPages("**", inTitles = false, inContent = true))
        store.close()
    }

    @Test
    fun nonAsciiCaseAndWildcardsAreHandled() = runTest {
        val store = openTestStore(dataDirectory)
        val german = PageId.generate()
        val percent = PageId.generate()
        store.commit(
            listOf(page(german, "Grüne Wiese"), page(percent, "Budget 100%", index = 1)) + blocks(german, "ÄRGER mit dem Ü"),
        )
        assertEquals(listOf(german), store.searchPages("GRÜNE", inTitles = true, inContent = false).titleMatches)
        assertEquals(listOf(german), store.searchPages("ärger", inTitles = false, inContent = true).contentMatches.map { it.pageId })
        assertEquals(listOf(percent), store.searchPages("0%", inTitles = true, inContent = false).titleMatches)
        assertEquals(PageSearchHits.None, store.searchPages("_", inTitles = true, inContent = true))
        assertEquals(PageSearchHits.None, store.searchPages("   ", inTitles = true, inContent = true))
        store.close()
    }

    // --- PageSearchRequest: words and filters (ui-search-filters.md, "Store") ---

    private val book = TypeId.generate()

    /** [seededStore] plus tags (Hiki: hiki, Grün; Trek: travel, HIKI; the trashed page: hiki) and the type Book. */
    private suspend fun filteredStore(): SqliteHikiStore {
        val store = seededStore()
        for ((pageId, tags) in listOf(hiki to listOf("hiki", "Grün"), trek to listOf("travel", "HIKI"), trashed to listOf("hiki"))) {
            store.commit(planSetTags(pageId, tags, store.stateView.valuesOfPage(pageId)) { ElementId.generate() })
        }
        store.commit(
            listOf(Change.TypeCreate(book, "Book"), Change.PageAddType(sync, book), Change.PageAddType(trek, book), Change.PageAddType(trashed, book)),
        )
        return store
    }

    private suspend fun SqliteHikiStore.listed(tags: List<String> = emptyList(), typeIds: List<TypeId> = emptyList()): Set<PageId> =
        searchPages(PageSearchRequest(emptyList(), tags, typeIds, listFiltered = true)).filteredPages!!.toSet()

    private suspend fun SqliteHikiStore.contentPages(vararg terms: String, tags: List<String> = emptyList(), typeIds: List<TypeId> = emptyList()): Set<PageId> =
        searchPages(PageSearchRequest(terms.toList(), tags, typeIds)).contentMatches.map { it.pageId }.toSet()

    @Test
    fun tagFilterIgnoresCaseAndTheTrash() = runTest {
        val store = filteredStore()
        assertEquals(setOf(hiki, trek), store.listed(tags = listOf("Hiki")))
        assertEquals(setOf(hiki, trek), store.listed(tags = listOf(" #hiki ")))
        assertEquals(setOf(hiki), store.listed(tags = listOf("GRÜN")), "non-ASCII case")
        assertEquals(setOf(hiki), store.listed(tags = listOf("hiki", "grün")), "every tag")
        assertEquals(emptySet(), store.listed(tags = listOf("hik")), "whole tags only")
        assertEquals(emptySet(), store.listed(tags = listOf("nobody")))
        assertEquals(setOf(hiki, trek), store.contentPages("sync", tags = listOf("hiki")))
        // A removed tag no longer counts.
        store.commit(planSetTags(trek, listOf("travel"), store.stateView.valuesOfPage(trek)) { ElementId.generate() })
        assertEquals(setOf(hiki), store.listed(tags = listOf("hiki")))
        store.close()
    }

    @Test
    fun typeFilterAndBothFilters() = runTest {
        val store = filteredStore()
        assertEquals(setOf(sync, trek), store.listed(typeIds = listOf(book)), "the trashed member is left out")
        assertEquals(setOf(trek), store.listed(tags = listOf("hiki"), typeIds = listOf(book)))
        assertEquals(setOf(trek), store.contentPages("offline", tags = listOf("hiki"), typeIds = listOf(book)))
        assertEquals(emptySet(), store.contentPages("server", tags = listOf("travel"), typeIds = listOf(book)))
        assertEquals(emptySet(), store.listed(typeIds = listOf(book, TypeId.generate())))
        store.commit(listOf(Change.PageRemoveType(sync, book)))
        assertEquals(setOf(trek), store.listed(typeIds = listOf(book)))
        // Without filters: every page in the tree; without terms and listing: nothing.
        assertEquals(setOf(projects, hiki, sync, trek), store.listed())
        assertEquals(PageSearchResult.None, store.searchPages(PageSearchRequest(emptyList(), tags = listOf("hiki"))))
        assertEquals(null, store.searchPages(PageSearchRequest(listOf("sync"))).filteredPages)
        store.close()
    }

    @Test
    fun severalWordsMayBeInDifferentBlocksOrTheTitle() = runTest {
        val store = seededStore()
        // In two blocks of Hiki: the snippet is the first block holding a word.
        val acrossBlocks = store.searchPages(PageSearchRequest(listOf("OPERATIONS", "local-first")))
        assertEquals(listOf(ContentMatch(hiki, "Local-first, always with a server.")), acrossBlocks.contentMatches.map { it.copy(blockId = null) })
        // The hit names its block (a canvas opens zoomed to it, docs/canvas.md §4.4).
        assertEquals("Local-first, always with a **server**.", store.loadBlocks(hiki).first { it.id == acrossBlocks.contentMatches.single().blockId }.text)
        // One word in the title is enough, but one must be in the text.
        assertEquals(setOf(trek), store.contentPages("trek", "huts"))
        assertEquals(emptySet(), store.contentPages("trek", "planner"))
        assertEquals(emptySet(), store.contentPages("huts", "nowhere"))
        // Trashed pages and pages under them are left out; title hits stay among the content matches.
        assertEquals(setOf(hiki, sync, trek), store.contentPages("sync"))
        assertEquals(setOf(sync), store.contentPages("edit", "sync"))
        // Markup between two words no longer hides them (they are matched one by one).
        assertEquals(setOf(hiki), store.contentPages("operations", "sync", "through", "local-first"))
        store.close()
    }

    @Test
    fun everyPageWithWordsSplitAcrossBlocksIsFoundBeyondFiftyPages() = runTest {
        val store = openTestStore(dataDirectory)
        val pageIds = List(120) { PageId.generate() }
        val pagePositions = FractionalIndex.nBetween(null, null, pageIds.size)
        store.commit(
            pageIds.mapIndexed { pageIndex, pageId -> Change.PageCreate(pageId, null, pagePositions[pageIndex], "Note $pageIndex") } +
                pageIds.flatMap { blocks(it, "An intro without the words.", "The alpine route.", "Then the glacier.") },
        )
        val result = store.searchPages(PageSearchRequest(listOf("alpine", "glacier")))
        // No first candidate block holds both words: every page is confirmed over all its blocks.
        assertEquals(pageIds.toSet(), result.contentMatches.map { it.pageId }.toSet())
        assertTrue(result.contentMatches.all { it.text == "The alpine route." }, "the snippet is the first block holding a word")
        store.close()
    }

    /**
     * 10k pages with 20 blocks each (200k blocks), written straight into the tables. Prints the timings; the bound is
     * generous so a slow CI machine does not fail, the printed numbers are what docs/ui-search.md quotes.
     */
    @Test
    fun searchStaysFastForTenThousandPages() {
        val databaseFile = File(dataDirectory, "large.db")
        runBlocking { SqliteHikiStore.open(BundledSQLiteDriver(), databaseFile.absolutePath).close() }
        val pageIds = fillLargeWorkspace(databaseFile, pageCount = 10_000, blocksPerPage = 20)
        runBlocking {
            val store = SqliteHikiStore.open(BundledSQLiteDriver(), databaseFile.absolutePath)
            // Every tenth page tagged #travel (1,000 pages), for the filtered query.
            for (chunk in pageIds.filterIndexed { pageIndex, _ -> pageIndex % 10 == 0 }.chunked(100)) {
                store.commit(chunk.flatMap { pageId -> planSetTags(pageId, listOf("travel"), store.stateView.valuesOfPage(pageId)) { ElementId.generate() } })
            }
            // Warm up the connection and the page cache once.
            store.searchPages("warm", inTitles = true, inContent = true)
            val timings = listOf("sync", "page 9999", "e", "zzz-no-hit", "ärger").associateWith { query ->
                var hits = PageSearchHits.None
                val duration = measureTime { hits = store.searchPages(query, inTitles = true, inContent = true) }
                println("PageSearchTest: \"$query\" -> ${hits.titleMatches.size} title + ${hits.contentMatches.size} content hits in $duration")
                duration
            }.toMutableMap()
            // Two words (in different blocks of every page) and a tag filter with a word, as the search bar asks.
            val requests = mapOf(
                "sync garden" to PageSearchRequest(listOf("sync", "garden")),
                "#travel sync" to PageSearchRequest(listOf("sync"), tags = listOf("travel"), listFiltered = true),
            )
            for ((label, request) in requests) {
                var result = PageSearchResult.None
                val duration = measureTime { result = store.searchPages(request) }
                println("PageSearchTest: request \"$label\" -> ${result.filteredPages?.size ?: 0} filtered + ${result.contentMatches.size} content hits in $duration")
                timings[label] = duration
            }
            assertEquals(10_000, store.searchPages("page", inTitles = true, inContent = false).titleMatches.size)
            assertEquals(1_000, store.searchPages(requests.getValue("#travel sync")).filteredPages!!.size)
            assertTrue(timings.values.all { it.inWholeMilliseconds < 3_000 }, "search too slow: $timings")
            store.close()
        }
    }

    /** Writes [pageCount] top-level pages straight into the tables; returns their ids in order. */
    private fun fillLargeWorkspace(databaseFile: File, pageCount: Int, blocksPerPage: Int): List<PageId> {
        val pageIds = ArrayList<PageId>(pageCount)
        val connection = BundledSQLiteDriver().open(databaseFile.absolutePath)
        try {
            connection.prepare("BEGIN").use { it.step() }
            val pagePositions = FractionalIndex.nBetween(null, null, pageCount)
            val blockPositions = FractionalIndex.nBetween(null, null, blocksPerPage)
            val words = listOf("sync", "route", "garden", "server", "notes", "travel", "budget", "recipe", "ärger", "design")
            connection.prepare("INSERT INTO pages(id, parent_id, position, title, deleted, deleted_at) VALUES (?, NULL, ?, ?, 0, NULL)").use { insertPage ->
                connection.prepare("INSERT INTO blocks(id, page_id, position, text, text_version, deleted, text_device_id) VALUES (?, ?, ?, ?, 0, 0, NULL)").use { insertBlock ->
                    for (pageIndex in 0 until pageCount) {
                        val pageId = PageId.generate()
                        pageIds += pageId
                        insertPage.bindText(1, pageId.value)
                        insertPage.bindText(2, pagePositions[pageIndex].key)
                        insertPage.bindText(3, "Page $pageIndex ${words[pageIndex % words.size]}")
                        insertPage.step()
                        insertPage.reset()
                        for (blockIndex in 0 until blocksPerPage) {
                            val word = words[(pageIndex + blockIndex) % words.size]
                            insertBlock.bindText(1, BlockId.generate().value)
                            insertBlock.bindText(2, pageId.value)
                            insertBlock.bindText(3, blockPositions[blockIndex].key)
                            insertBlock.bindText(4, "Block $blockIndex of page $pageIndex talks about $word with **some** formatting and a longer sentence.")
                            insertBlock.step()
                            insertBlock.reset()
                        }
                    }
                }
            }
            connection.prepare("COMMIT").use { it.step() }
        } finally {
            connection.close()
        }
        return pageIds
    }
}
