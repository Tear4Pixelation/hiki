package io.hiki.app.search

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.SearchLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.core.markdown.TextRange
import io.hiki.core.search.FilterKind
import io.hiki.core.search.SearchQueries
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchModelTest {
    private fun node(id: String, title: String, vararg children: SidebarNode) = SidebarNode(PageId(id), title, iconKey = null, children = children.toList())

    // Projects / Hiki / (Design, Operations and sync), Projects / Trek planner, Inbox
    private val tree = listOf(
        node(
            "projects", "Projects",
            node("hiki", "Hiki", node("design", "Design"), node("sync", "Operations and sync")),
            node("trek", "Trek planner"),
        ),
        node("inbox", "Inbox"),
    )
    private val index = SearchTreeIndex(tree)

    @Test
    fun scopeToggleFollowsAllIsTitlePlusContent() {
        // From All, a chip narrows to just that one.
        assertEquals(SearchScope.Title, SearchScope.toggled(SearchScope.All, SearchScope.Title))
        assertEquals(SearchScope.Content, SearchScope.toggled(SearchScope.All, SearchScope.Content))
        // The selected one again, or the other one (both together), goes back to All.
        assertEquals(SearchScope.All, SearchScope.toggled(SearchScope.Title, SearchScope.Title))
        assertEquals(SearchScope.All, SearchScope.toggled(SearchScope.Title, SearchScope.Content))
        assertEquals(SearchScope.All, SearchScope.toggled(SearchScope.Content, SearchScope.Title))
        assertEquals(SearchScope.All, SearchScope.toggled(SearchScope.Content, SearchScope.Content))
        // All always selects All.
        SearchScope.entries.forEach { assertEquals(SearchScope.All, SearchScope.toggled(it, SearchScope.All)) }
        // Types (ui-types.md): selects Types from anywhere, again goes back to All; from Types a page chip selects that one.
        assertEquals(SearchScope.Types, SearchScope.toggled(SearchScope.All, SearchScope.Types))
        assertEquals(SearchScope.Types, SearchScope.toggled(SearchScope.Title, SearchScope.Types))
        assertEquals(SearchScope.All, SearchScope.toggled(SearchScope.Types, SearchScope.Types))
        assertEquals(SearchScope.Content, SearchScope.toggled(SearchScope.Types, SearchScope.Content))
    }

    @Test
    fun tabCyclesTheScopeBothWays() {
        // All → Title → Content → Types → All (ui-types.md: Tab cycles through all four).
        assertEquals(SearchScope.Title, SearchScope.cycled(SearchScope.All, forward = true))
        assertEquals(SearchScope.Content, SearchScope.cycled(SearchScope.Title, forward = true))
        assertEquals(SearchScope.Types, SearchScope.cycled(SearchScope.Content, forward = true))
        assertEquals(SearchScope.All, SearchScope.cycled(SearchScope.Types, forward = true))
        assertEquals(SearchScope.Types, SearchScope.cycled(SearchScope.All, forward = false))
        assertEquals(SearchScope.All, SearchScope.cycled(SearchScope.Title, forward = false))
        assertEquals(SearchScope.Title, SearchScope.fromName("title"))
        assertEquals(SearchScope.All, SearchScope.fromName("nonsense"))
        assertEquals(SearchScope.All, SearchScope.fromName(null))
    }

    @Test
    fun snippetStartsFortyCharactersBeforeTheMatchWithAnEllipsis() {
        val text = "0123456789".repeat(6) + "Sync offline maps"
        val snippet = SearchText.snippet(text, "sync")!!
        // 60 characters before the match: it starts 40 before it, behind "…".
        assertEquals("…" + text.substring(20), snippet.text)
        assertEquals(listOf(TextRange(41, 45)), snippet.highlights)
        assertEquals("Sync", snippet.text.substring(41, 45))
    }

    @Test
    fun snippetWithoutEllipsisAtTheStartOfTheText() {
        val text = "Route, huts and the packing list. Sync offline maps before leaving."
        val snippet = SearchText.snippet(text, "SYNC")!!
        assertEquals(text, snippet.text)
        assertEquals(listOf(TextRange(34, 38)), snippet.highlights)
        // Exactly 40 characters before: still the start of the text, no ellipsis.
        val exactly = "x".repeat(40) + "sync"
        assertEquals(exactly, SearchText.snippet(exactly, "sync")!!.text)
        val oneMore = "y" + exactly
        assertEquals("…" + exactly, SearchText.snippet(oneMore, "sync")!!.text)
        assertNull(SearchText.snippet(text, "absent"))
    }

    @Test
    fun snippetHighlightsEveryOccurrenceAndStaysOnOneLine() {
        val snippet = SearchText.snippet("sync\nand sync", "sync")!!
        assertEquals("sync and sync", snippet.text)
        assertEquals(listOf(TextRange(0, 4), TextRange(9, 13)), snippet.highlights)
        assertEquals(listOf(TextRange(15, 19)), SearchText.titleHighlights("Operations and sync", "Sync"))
        assertEquals(emptyList(), SearchText.titleHighlights("Operations", ""))
    }

    @Test
    fun noHitsWording() {
        assertEquals("No pages match “trek”.", SearchText.noHits("trek", SearchScope.All))
        assertEquals("No pages match “trek” in titles.", SearchText.noHits("trek", SearchScope.Title))
        assertEquals("No pages match “trek” in contents.", SearchText.noHits("trek", SearchScope.Content))
    }

    @Test
    fun headlineShortensThePathBeforeTheTitle() {
        // Both fit: natural widths.
        assertEquals(HeadlineWidths(100, 80), headlineWidths(available = 300, titleWidth = 100, pathWidth = 80, minimumPath = 48))
        // The path gives way first.
        assertEquals(HeadlineWidths(100, 60), headlineWidths(available = 160, titleWidth = 100, pathWidth = 80, minimumPath = 48))
        // Down to 48, then the title shortens.
        assertEquals(HeadlineWidths(52, 48), headlineWidths(available = 100, titleWidth = 100, pathWidth = 80, minimumPath = 48))
        // A path narrower than the minimum keeps its own width.
        assertEquals(HeadlineWidths(70, 30), headlineWidths(available = 100, titleWidth = 100, pathWidth = 30, minimumPath = 48))
        // No path: the title takes everything.
        assertEquals(HeadlineWidths(90, 0), headlineWidths(available = 90, titleWidth = 100, pathWidth = 0, minimumPath = 48))
        assertEquals(HeadlineWidths(0, 40), headlineWidths(available = 40, titleWidth = 100, pathWidth = 80, minimumPath = 48))
    }

    @Test
    fun selectionWrapsAround() {
        assertEquals(1, wrappedSelection(0, 1, 3))
        assertEquals(0, wrappedSelection(2, 1, 3))
        assertEquals(2, wrappedSelection(0, -1, 3))
        assertEquals(0, wrappedSelection(0, 1, 0))
    }

    @Test
    fun titleHitsRankPrefixMatchesFirstThenTreeOrder() {
        val ranked = SearchRanking.rankTitleHits(
            listOf(PageId("inbox"), PageId("sync"), PageId("projects"), PageId("gone")),
            index,
            query = "O",
        )
        // "Operations and sync" starts with "o"; "Projects" and "Inbox" contain it, in tree order; "gone" is not in the tree.
        assertEquals(listOf(PageId("sync"), PageId("projects"), PageId("inbox")), ranked)
        val content = SearchRanking.rankContentHits(listOf(ContentHit(PageId("inbox"), "x"), ContentHit(PageId("trek"), "x"), ContentHit(PageId("hiki"), "x")), index)
        assertEquals(listOf("hiki", "trek", "inbox"), content.map { it.pageId.value })
    }

    @Test
    fun allWithAQueryHasSectionsAndNeverRepeatsTitleHits() {
        val items = buildSearchList(
            rawQuery = " sync ",
            scope = SearchScope.All,
            titleHits = listOf(PageId("sync")),
            contentHits = listOf(ContentHit(PageId("trek"), "Sync offline maps"), ContentHit(PageId("sync"), "sync again")),
            index = index,
            recentPageIds = emptyList(),
        )
        assertEquals(SearchListItem.Header("Titles", 1), items[0])
        val titleRow = items[1] as SearchListItem.Page
        assertEquals("Operations and sync", titleRow.title)
        assertEquals("Projects / Hiki", titleRow.path)
        assertEquals(listOf(TextRange(15, 19)), titleRow.titleHighlights)
        assertNull(titleRow.snippet)
        assertEquals(SearchListItem.Header("In content", 1), items[2])
        val contentRow = items[3] as SearchListItem.Page
        assertEquals(PageId("trek"), contentRow.pageId)
        assertEquals("Projects", contentRow.path)
        assertEquals("Sync offline maps", contentRow.snippet!!.text)
        assertEquals(4, items.size)
    }

    @Test
    fun narrowedScopesHaveNoHeadersAndEmptySectionsAreLeftOut() {
        val titleOnly = buildSearchList("sync", SearchScope.Title, listOf(PageId("sync")), emptyList(), index, emptyList())
        assertEquals(listOf("Operations and sync"), titleOnly.map { (it as SearchListItem.Page).title })
        val contentOnly = buildSearchList("sync", SearchScope.Content, emptyList(), listOf(ContentHit(PageId("trek"), "sync")), index, emptyList())
        assertEquals(listOf(PageId("trek")), contentOnly.map { (it as SearchListItem.Page).pageId })
        val allTitlesOnly = buildSearchList("sync", SearchScope.All, listOf(PageId("sync")), emptyList(), index, emptyList())
        assertEquals(listOf<SearchListItem>(SearchListItem.Header("Titles", 1)), allTitlesOnly.take(1))
        assertTrue(allTitlesOnly.none { it is SearchListItem.Header && it.label == "In content" })
        // Top-level pages have no path.
        assertEquals("", (buildSearchList("inbox", SearchScope.Title, listOf(PageId("inbox")), emptyList(), index, emptyList()).single() as SearchListItem.Page).path)
    }

    @Test
    fun noHitsGiveTheMessageLine() {
        assertEquals(
            listOf<SearchListItem>(SearchListItem.Message("No pages match “zzz” in titles.")),
            buildSearchList("zzz ", SearchScope.Title, emptyList(), emptyList(), index, emptyList()),
        )
    }

    @Test
    fun emptyQueryListsTheFiveMostRecentlyOpenedPagesStillInTheTree() {
        val recent = listOf("trek", "gone", "inbox", "design", "hiki", "projects", "sync").map(::PageId)
        val items = buildSearchList("  ", SearchScope.Content, emptyList(), emptyList(), index, recent)
        assertEquals(SearchListItem.Header("Recent", null), items.first())
        assertEquals(listOf("trek", "inbox", "design", "hiki", "projects"), items.drop(1).map { (it as SearchListItem.Page).pageId.value })
        assertTrue(items.drop(1).all { (it as SearchListItem.Page).titleHighlights.isEmpty() })
        val nothingYet = buildSearchList("", SearchScope.All, emptyList(), emptyList(), index, emptyList())
        assertEquals(listOf(SearchListItem.Header("Recent", null), SearchListItem.Message(SearchText.NO_RECENT_PAGES)), nothingYet)
    }

    @Test
    fun recentPagesAndScopePersistPerDevice() {
        val storage = InMemoryKeyValueStorage()
        val settings = SearchLocalSettings(storage)
        assertEquals(SearchScope.All, settings.scope.value)
        listOf("a", "b", "c", "a").forEach { settings.recordOpened(PageId(it)) }
        assertEquals(listOf("a", "c", "b"), settings.recentPageIds.value.map { it.value })
        settings.setScope(SearchScope.Content)
        val reopened = SearchLocalSettings(storage)
        assertEquals(listOf("a", "c", "b"), reopened.recentPageIds.value.map { it.value })
        assertEquals(SearchScope.Content, reopened.scope.value)
        repeat(30) { reopened.recordOpened(PageId("page$it")) }
        assertEquals(SearchLocalSettings.MAX_RECENT_PAGES, reopened.recentPageIds.value.size)
        assertEquals(PageId("page29"), reopened.recentPageIds.value.first())
    }

    @Test
    fun mostVisitedRanksByVisitsThenRecencyThenTreeOrder() {
        val visits = mapOf("inbox" to 4, "design" to 2, "sync" to 2, "trek" to 9, "gone" to 20, "hiki" to 1).mapKeys { PageId(it.key) }
        // "gone" is not in the tree (trashed or deleted); "hiki" has too few visits; "sync" was opened more recently
        // than "design", so it wins the tie.
        val ranked = SearchRanking.mostVisited(visits, recentPageIds = listOf("sync", "inbox").map(::PageId), index)
        assertEquals(listOf("trek", "inbox", "sync"), ranked.map { it.value })
        // Neither recently opened: tree order breaks the tie.
        assertEquals(listOf("design", "sync"), SearchRanking.mostVisited(mapOf(PageId("sync") to 3, PageId("design") to 3), emptyList(), index).map { it.value })
    }

    @Test
    fun emptyQueryListsMostVisitedAboveRecentWithoutRepeats() {
        val recent = listOf("trek", "gone", "inbox", "design", "hiki", "projects", "sync").map(::PageId)
        val visits = mapOf("inbox" to 5, "sync" to 3, "gone" to 9).mapKeys { PageId(it.key) }
        val items = buildSearchList("", SearchScope.All, emptyList(), emptyList(), index, recent, visits)
        assertEquals(SearchListItem.Header("Most visited", 2), items[0])
        assertEquals(listOf("inbox", "sync"), items.subList(1, 3).map { (it as SearchListItem.Page).pageId.value })
        assertEquals(SearchListItem.Header("Recent", null), items[3])
        // Up to five others: "inbox" and "sync" are not repeated, "gone" is not in the tree.
        assertEquals(listOf("trek", "design", "hiki", "projects"), items.drop(4).map { (it as SearchListItem.Page).pageId.value })
        assertEquals(setOf("visited", "recent"), items.filterIsInstance<SearchListItem.Page>().map { it.section }.toSet())
        // Every page already under Most visited: Recent is left out.
        val onlyVisited = buildSearchList("", SearchScope.All, emptyList(), emptyList(), index, listOf(PageId("inbox")), visits)
        assertEquals(listOf<SearchListItem>(SearchListItem.Header("Most visited", 2)), onlyVisited.take(1))
        assertTrue(onlyVisited.none { it is SearchListItem.Header && it.label == "Recent" })
        // ↑/↓ moves across both sections.
        val state = SearchState(SearchScope.All, onScopeChanged = {})
        state.open()
        state.showItems(items)
        state.moveSelection(1)
        state.moveSelection(1)
        assertEquals(PageId("trek"), state.selectedPageId)
        state.moveSelection(-1)
        assertEquals(PageId("sync"), state.selectedPageId)
    }

    @Test
    fun visitCountsPersistPerDevice() {
        val storage = InMemoryKeyValueStorage()
        val settings = SearchLocalSettings(storage)
        listOf("a", "b", "a", "c", "a", "b").forEach { settings.recordVisit(PageId(it)) }
        val expected = mapOf("a" to 3, "b" to 2, "c" to 1)
        assertEquals(expected, settings.visitCounts.value.mapKeys { it.key.value })
        val reopened = SearchLocalSettings(storage)
        assertEquals(expected, reopened.visitCounts.value.mapKeys { it.key.value })
        // Beyond the cap the least visited page is forgotten, never the one just visited.
        repeat(SearchLocalSettings.MAX_COUNTED_PAGES) { reopened.recordVisit(PageId("page$it")) }
        val counts = reopened.visitCounts.value
        assertEquals(SearchLocalSettings.MAX_COUNTED_PAGES, counts.size)
        assertEquals(3, counts[PageId("a")])
        assertEquals(1, counts[PageId("page${SearchLocalSettings.MAX_COUNTED_PAGES - 1}")])
        // A damaged value is skipped, not fatal.
        storage.write(SearchLocalSettings.VISIT_COUNTS_KEY, "x:2,broken,y:-1,:4,z:3")
        assertEquals(mapOf("x" to 2, "z" to 3), SearchLocalSettings(storage).visitCounts.value.mapKeys { it.key.value })
    }

    @Test
    fun stateCyclesScopesWrapsSelectionAndPersistsTheScope() {
        val persisted = ArrayList<SearchScope>()
        val state = SearchState(SearchScope.All, onScopeChanged = { persisted += it })
        state.query.edit { append("sync") }
        state.open()
        assertTrue(state.isOpen)
        // The whole previous query is selected, so typing replaces it.
        assertEquals(0, state.query.selection.start)
        assertEquals(4, state.query.selection.end)
        state.showItems(buildSearchList("sync", SearchScope.All, listOf(PageId("sync")), listOf(ContentHit(PageId("trek"), "sync")), index, emptyList()))
        assertEquals(PageId("sync"), state.selectedPageId)
        state.moveSelection(1)
        assertEquals(PageId("trek"), state.selectedPageId)
        assertEquals(3, state.selectedItemIndex)
        state.moveSelection(1)
        assertEquals(PageId("sync"), state.selectedPageId)
        state.moveSelection(-1)
        assertEquals(PageId("trek"), state.selectedPageId)
        state.cycleScope(forward = true)
        assertEquals(SearchScope.Title, state.scope)
        assertEquals(0, state.selectedIndex)
        state.clickScope(SearchScope.Title)
        assertEquals(SearchScope.All, state.scope)
        assertEquals(listOf(SearchScope.Title, SearchScope.All), persisted)
        state.close()
        assertTrue(!state.isOpen)
    }

    @Test
    fun createPageEndsThePagesResultsAboveTheTypes() {
        val types = listOf(TypeSearchEntry(io.hiki.core.model.TypeId.generate(), "Sync", icon = null, detail = "Type"))
        val all = buildSearchList(" sync ", SearchScope.All, listOf(PageId("sync")), emptyList(), index, emptyList(), types = types, offerCreatePage = true)
        assertEquals(
            listOf("header:Titles", "title:sync", "create-page", "header:Types", "type:${types[0].typeId.value}"),
            all.map { it.key },
        )
        assertEquals(SearchListItem.CreatePage("sync"), all[2])
        // Selectable: the selection runs over it like a page.
        assertEquals(3, all.count { it.isSelectable })

        val noHits = buildSearchList("zzz", SearchScope.Content, emptyList(), emptyList(), index, emptyList(), offerCreatePage = true)
        assertEquals(listOf(SearchListItem.Message("No pages match “zzz” in contents."), SearchListItem.CreatePage("zzz")), noHits)
        val allNoPageHits = buildSearchList("sync", SearchScope.All, emptyList(), emptyList(), index, emptyList(), types = types, offerCreatePage = true)
        assertEquals(listOf("message", "create-page", "header:Types"), allNoPageHits.take(3).map { it.key })

        // Never in Types, never for an empty query, never unless offered.
        assertTrue(buildSearchList("zzz", SearchScope.Types, emptyList(), emptyList(), index, emptyList(), offerCreatePage = true).none { it is SearchListItem.CreatePage })
        assertTrue(buildSearchList("  ", SearchScope.All, emptyList(), emptyList(), index, emptyList(), offerCreatePage = true).none { it is SearchListItem.CreatePage })
        assertTrue(buildSearchList("zzz", SearchScope.All, emptyList(), emptyList(), index, emptyList()).none { it is SearchListItem.CreatePage })
        assertNull(createPageTitle("   "))
        assertEquals("a  b", createPageTitle("  a  b "))
    }

    @Test
    fun savedViewsAreListedInAllUnderTheTypesAndOpenTheirFirstPage() {
        fun use(page: String, title: String, descriptionOf: io.hiki.core.model.TypeId? = null) =
            io.hiki.core.databases.SavedViewUse(io.hiki.core.model.BlockId.generate(), io.hiki.core.model.PageId(page), title, descriptionOf)
        fun summary(name: String, kind: io.hiki.core.databases.ViewKind?, vararg uses: io.hiki.core.databases.SavedViewUse) =
            io.hiki.core.databases.SavedViewSummary(io.hiki.core.databases.SavedViewId.generate(), name, kind, deleted = false, readable = kind != null, uses = uses.toList())
        val described = io.hiki.core.model.TypeId.generate()
        val entries = savedViewSearchEntries(
            listOf(
                summary("Class tests", io.hiki.core.databases.ViewKind.Table, use("design", "Design"), use("inbox", "Inbox"), use("inbox", "Inbox")),
                // Only on a type's description page, or on no page: nowhere to open (left out).
                summary("Class board", io.hiki.core.databases.ViewKind.Board, use("described", "Subject", descriptionOf = described)),
                summary("Classless", io.hiki.core.databases.ViewKind.Table),
            ),
        )
        assertEquals(listOf("Class tests"), entries.map { it.name })
        assertEquals("Saved view · on 2 pages", entries.single().detail)
        assertEquals(PageId("design"), entries.single().pageId)

        val all = buildSearchList("class", SearchScope.All, emptyList(), emptyList(), index, emptyList(), savedViews = entries)
        assertEquals(listOf("header:Saved views", "saved-view:${entries[0].savedViewId.value}"), all.map { it.key })
        assertEquals(listOf(TextRange(0, 5)), (all[1] as SearchListItem.SavedView).nameHighlights)
        assertTrue(all[1].isSelectable)
        // Not in the narrowed scopes (proposed).
        assertTrue(buildSearchList("class", SearchScope.Title, emptyList(), emptyList(), index, emptyList(), savedViews = entries).none { it is SearchListItem.SavedView })
    }

    // region Better search (hiki/docs/ui-search-filters.md)

    private val bookType = TypeSearchEntry(io.hiki.core.model.TypeId("book"), "Book", "menu_book", "Type · 1 page", pageCount = 3)
    private val projectType = TypeSearchEntry(io.hiki.core.model.TypeId("project"), "Project", null, "Type · 2 pages", pageCount = 2)

    @Test
    fun suggestionsRankExactThenPrefixThenContainsThenCountThenNameAndLeaveOutChips() {
        val tags = listOf(
            io.hiki.app.properties.WorkspaceTag("unhiki", 9),
            io.hiki.app.properties.WorkspaceTag("hikers", 1),
            io.hiki.app.properties.WorkspaceTag("hiking", 4),
            io.hiki.app.properties.WorkspaceTag("Hiki", 2),
            io.hiki.app.properties.WorkspaceTag("travel", 5),
        )
        val token = SearchQueries.activeToken("#hik", 4)!!
        assertEquals(FilterKind.Tag, token.kind)
        val names = filterSuggestions(token, tags, emptyList(), emptyList()).map { it.name }
        // "hik" exact: none; prefix: hiking (4), Hiki (2), hikers (1); contains: unhiki.
        assertEquals(listOf("hiking", "Hiki", "hikers", "unhiki"), names)
        val exact = filterSuggestions(SearchQueries.activeToken("tag:hiki", 8)!!, tags, emptyList(), emptyList()).map { it.name }
        assertEquals(listOf("Hiki", "hiking", "unhiki"), exact)
        // Already chipped (any case) is left out; at most 8.
        assertEquals(listOf("hiking", "hikers", "unhiki"), filterSuggestions(token, tags, emptyList(), listOf(SearchFilter.Tag("hiki"))).map { it.name })
        val many = (1..12).map { io.hiki.app.properties.WorkspaceTag("tag$it", it) }
        assertEquals(MAX_FILTER_SUGGESTIONS, filterSuggestions(SearchQueries.activeToken("#", 1)!!, many, emptyList(), emptyList()).size)
        // Types by `@` and `type:`; the list's header and rows; no match.
        val typeToken = SearchQueries.activeToken("x @bo", 5)!!
        assertEquals(FilterKind.Type, typeToken.kind)
        val rows = buildSuggestionList(typeToken, filterSuggestions(typeToken, emptyList(), listOf(bookType, projectType), emptyList()))
        assertEquals(SearchListItem.Header("Types", 1), rows[0])
        assertEquals("Book", (rows[1] as SearchListItem.Suggestion).suggestion.name)
        assertEquals(listOf(TextRange(0, 2)), (rows[1] as SearchListItem.Suggestion).nameHighlights)
        assertEquals("Type · 3 pages", SearchText.suggestionDetail(FilterKind.Type, 3))
        val none = SearchQueries.activeToken("type:zz", 7)!!
        assertEquals(listOf(SearchListItem.Message("No types match “zz”.")), buildSuggestionList(none, emptyList()))
    }

    @Test
    fun chipsOnlyListEveryMatchingPageInTreeOrder() {
        val filters = listOf(SearchFilter.Tag("hiki"), SearchFilter.Type(bookType.typeId))
        val passing = setOf(PageId("sync"), PageId("projects"), PageId("design"))
        val rows = buildSearchList("", SearchScope.All, emptyList(), emptyList(), index, emptyList(), types = listOf(bookType), filters = filters, filteredPageIds = passing)
        assertEquals(SearchListItem.Header("Pages", 3), rows[0])
        assertEquals(listOf("projects", "design", "sync"), rows.drop(1).map { (it as SearchListItem.Page).pageId.value })
        // None: the chips in words.
        val empty = buildSearchList("", SearchScope.All, emptyList(), emptyList(), index, emptyList(), types = listOf(bookType), filters = filters, filteredPageIds = emptySet())
        assertEquals(listOf(SearchListItem.Message("No pages have #hiki, Book.")), empty)
        // The Types scope ignores the chips.
        val types = buildSearchList("", SearchScope.Types, emptyList(), emptyList(), index, emptyList(), types = listOf(bookType), filters = filters, filteredPageIds = emptySet())
        assertEquals(SearchListItem.Type::class, types.single()::class)
    }

    @Test
    fun chipsNarrowTheHitsAndTheNoHitsLineSaysWithWhat() {
        val filters = listOf(SearchFilter.Tag("hiki"))
        val parsedQuery = SearchQueries.parse("sync")
        val titleHits = SearchRanking.titleHits(parsedQuery, index, setOf(PageId("design")))
        assertEquals(emptyList(), titleHits)
        val rows = buildSearchList("sync", SearchScope.All, titleHits, emptyList(), index, emptyList(), filters = filters, filteredPageIds = setOf(PageId("design")))
        assertEquals(listOf(SearchListItem.Message("No pages match “sync” with #hiki.")), rows)
        assertEquals("No pages match “x” in titles with #hiki, Book.", SearchText.noHits("x", SearchScope.Title, "#hiki, Book"))
    }

    @Test
    fun createPageWithChipsSaysWithWhat() {
        val filters = listOf(SearchFilter.Tag("hiki"), SearchFilter.Type(bookType.typeId))
        val rows = buildSearchList(
            "Ideas", SearchScope.All, emptyList(), emptyList(), index, emptyList(), types = listOf(bookType),
            offerCreatePage = true, filters = filters, filteredPageIds = emptySet(),
        )
        assertEquals(SearchListItem.CreatePage("Ideas", "with #hiki, Book"), rows.last())
        // Choosing it hands over the chips: a Tag and a Type filter (the shell turns them into tags and types).
        assertEquals(SearchFilter.Type(bookType.typeId), FilterSuggestion(FilterKind.Type, "Book", 3, bookType.typeId).filter)
    }

    @Test
    fun wordsMatchTitlesWithParentsAndPathsPinParents() {
        val superman = listOf(node("reading", "Reading list", node("superman", "Superman", node("life", "Life"))), node("second", "Second life"))
        val supermanIndex = SearchTreeIndex(superman)
        fun titles(query: String) = SearchRanking.rankTitleHits(
            SearchRanking.titleHits(SearchQueries.parse(query), supermanIndex, null), supermanIndex, SearchQueries.parse(query),
        ).map { it.value }
        // "Super Life": Life under Superman (a parent word); not "Second life".
        assertEquals(listOf("life"), titles("Super Life"))
        assertEquals(listOf("life"), titles("Superman/Life"))
        // A parent's word alone does not list its subpages.
        assertEquals(listOf("superman"), titles("superman"))
        // A phrase keeps the words together; ranking: titles starting with the first word before the others.
        assertEquals(listOf("second"), titles("\"second life\""))
        assertEquals(listOf("life", "second"), titles("life"))
        // The path is highlighted too.
        val row = buildSearchList("super life", SearchScope.Title, listOf(PageId("life")), emptyList(), supermanIndex, emptyList()).single() as SearchListItem.Page
        assertEquals("Reading list / Superman", row.path)
        assertEquals(listOf(TextRange(15, 20)), row.pathHighlights)
    }

    @Test
    fun contentAsksTheStoreOnceAndTheSnippetHighlightsEveryWord() {
        // The content rule (every word in the title or the text, one in the text) is the store's; the app asks once.
        val request = pageSearchRequest(
            SearchQueries.parse("trek pass").contentTerms,
            listOf(SearchFilter.Tag("Hiki"), SearchFilter.Type(bookType.typeId)),
        )
        assertEquals(io.hiki.storage.PageSearchRequest(listOf("trek", "pass"), listOf("Hiki"), listOf(bookType.typeId), listFiltered = true), request)
        assertEquals(emptyList(), SearchQueries.parse("projects/pass").contentTerms, "a path query has no content hits")
        val snippet = SearchText.snippet("The route over the pass", SearchQueries.parse("route pass"))!!
        assertEquals(listOf(TextRange(4, 9), TextRange(19, 23)), snippet.highlights)
    }

    @Test
    fun tokenAtCaretAndCommittingIt() {
        assertNull(SearchQueries.activeToken("hiki", 4))
        assertEquals("ph", SearchQueries.activeToken("notes #ph", 9)!!.query)
        assertEquals("notes more" to 6, SearchQueries.withoutToken("notes #phy more", SearchQueries.activeToken("notes #phy more", 10)!!))
        assertEquals("" to 0, SearchQueries.withoutToken("#hiki", SearchQueries.activeToken("#hiki", 5)!!))
    }

    // endregion
}
