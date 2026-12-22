package io.hiki.app.editor

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals

class PagePickerTest {
    private val projects = PageId("projects")
    private val roadMap = PageId("road-map")
    private val roadTrip = PageId("road-trip")
    private val inbox = PageId("inbox")
    private val inboxRoad = PageId("inbox-road")
    private val notes = PageId("notes")

    /** Projects[Road map, Notes], Road trip, Inbox[Old road]; the current page is Notes. */
    private val pages = listOf(
        LinkablePage(projects, "Projects"),
        LinkablePage(roadMap, "Road map", listOf(projects), listOf("Projects")),
        LinkablePage(notes, "Notes", listOf(projects), listOf("Projects")),
        LinkablePage(roadTrip, "Road trip"),
        LinkablePage(inbox, "Inbox"),
        LinkablePage(inboxRoad, "Old road", listOf(inbox), listOf("Inbox")),
    )

    private fun ranked(query: String, recent: List<PageId> = emptyList()): List<PageId> =
        PagePicker.rank(pages, query, currentPageId = notes, recentPageIds = recent).map { it.id }

    @Test
    fun emptyQueryListsRecentPagesThenTheCurrentTreeThenTheRest() {
        assertEquals(listOf(inbox, projects, roadMap, roadTrip, inboxRoad), ranked("", recent = listOf(inbox)))
    }

    @Test
    fun theCurrentPageIsLeftOut() {
        assertEquals(emptyList(), ranked("notes"))
    }

    @Test
    fun titlePrefixBeatsAWordPrefixBeatsAnyMatch() {
        // Both start with "road": the top-level Road trip before Projects / Road map (fewer ancestors).
        assertEquals(listOf(roadTrip, roadMap, inboxRoad), ranked("road"))
        assertEquals(listOf(inboxRoad), ranked("ld ro"))
    }

    @Test
    fun recentAndSameTreeOrderWithinOneMatchKind() {
        // Same match kind and depth: recently opened first, else the current page's tree (Projects) first.
        assertEquals(listOf(inboxRoad, roadMap), ranked("ad", recent = listOf(inboxRoad)).filter { it in setOf(roadMap, inboxRoad) })
        assertEquals(listOf(roadMap, inboxRoad), ranked("ad").filter { it in setOf(roadMap, inboxRoad) })
    }

    @Test
    fun wordsMayMatchAncestorsInAnyOrder() {
        assertEquals(listOf(roadMap), ranked("road projects"))
        assertEquals(listOf(roadMap), ranked("proj road"))
        assertEquals(listOf(inboxRoad), ranked("inbox road"))
    }

    @Test
    fun everyWordMustMatch() {
        assertEquals(listOf(roadMap), ranked("map road"))
    }

    @Test
    fun createPageIsOfferedWhenNoTitleIsExactlyTheQuery() {
        val entries = PagePicker.entries(pages, " road ", notes, emptyList())
        assertEquals(InlineMenuEntry.CreatePage("road"), entries.last())
        assertEquals(4, entries.size)
        assertEquals(
            listOf(InlineMenuEntry.Page(pages[1])),
            PagePicker.entries(pages, "road map", notes, emptyList()),
            "an exact title (any case) needs no Create page",
        )
        assertEquals(5, PagePicker.entries(pages, "", notes, emptyList()).size, "no Create page for an empty query")
    }

    @Test
    fun atMostEightPages() {
        val many = (1..20).map { LinkablePage(PageId("p$it"), "Page $it") }
        val entries = PagePicker.entries(many, "page", PageId("other"), emptyList())
        assertEquals(PagePicker.MAX_PAGES + 1, entries.size)
    }
}
