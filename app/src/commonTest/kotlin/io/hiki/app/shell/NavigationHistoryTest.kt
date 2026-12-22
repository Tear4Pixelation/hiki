package io.hiki.app.shell

import io.hiki.app.sidebar.PageId
import io.hiki.app.types.ContentDestination
import io.hiki.core.model.TypeId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NavigationHistoryTest {
    private fun page(id: String) = NavigationEntry.Page(PageId(id))

    private val everything: (NavigationEntry) -> Boolean = { true }

    @Test
    fun backAndForwardMoveThroughTheVisitedPlaces() {
        val history = NavigationHistory()
        listOf("a", "b", "c").forEach { history.record(page(it)) }

        assertEquals(page("b"), history.back(everything))
        assertEquals(page("a"), history.back(everything))
        assertNull(history.back(everything))
        assertEquals(page("a"), history.current)
        assertEquals(page("b"), history.forward(everything))
        assertEquals(page("c"), history.forward(everything))
        assertNull(history.forward(everything))
    }

    @Test
    fun openingAPageClearsForward() {
        val history = NavigationHistory()
        listOf("a", "b", "c").forEach { history.record(page(it)) }
        history.back(everything)
        history.back(everything)

        history.record(page("d"))

        assertEquals(listOf(page("a"), page("d")), history.snapshot)
        assertFalse(history.canGoForward(everything))
        assertTrue(history.canGoBack(everything))
    }

    @Test
    fun openingTheCurrentPlaceAgainRecordsNothing() {
        val history = NavigationHistory()
        assertTrue(history.record(page("a")))
        assertFalse(history.record(page("a")))
        assertEquals(1, history.snapshot.size)
    }

    @Test
    fun deletedPlacesAreSkipped() {
        val history = NavigationHistory()
        listOf("a", "gone", "b", "gone too", "c").forEach { history.record(page(it)) }
        val available: (NavigationEntry) -> Boolean = { entry -> entry != page("gone") && entry != page("gone too") }

        assertEquals(page("b"), history.back(available))
        assertEquals(page("a"), history.back(available))
        assertEquals(page("b"), history.forward(available))
        assertEquals(page("c"), history.forward(available))
    }

    @Test
    fun nothingAvailableBehindMeansNoBack() {
        val history = NavigationHistory()
        listOf("gone", "a").forEach { history.record(page(it)) }
        val available: (NavigationEntry) -> Boolean = { entry -> entry != page("gone") }

        assertFalse(history.canGoBack(available))
        assertNull(history.back(available))
        assertEquals(page("a"), history.current)
    }

    @Test
    fun theSamePlaceAsTheCurrentIsSkipped() {
        // a, x, a with x deleted: back from the second a would show the same page, so it goes nowhere.
        val history = NavigationHistory()
        listOf("a", "x", "a").forEach { history.record(page(it)) }
        assertFalse(history.canGoBack { entry -> entry != page("x") })
    }

    @Test
    fun theHistoryIsCapped() {
        val history = NavigationHistory(capacity = 3)
        listOf("a", "b", "c", "d", "e").forEach { history.record(page(it)) }

        assertEquals(listOf(page("c"), page("d"), page("e")), history.snapshot)
        assertEquals(page("d"), history.back(everything))
        assertEquals(page("c"), history.back(everything))
        assertNull(history.back(everything))
    }

    @Test
    fun typesScreensAreEntries() {
        val typeId = TypeId("book")
        assertEquals(NavigationEntry.Type(typeId), NavigationEntry.of(ContentDestination.Type(typeId, focusName = true), PageId("a")))
        assertEquals(NavigationEntry.TypesOverview, NavigationEntry.of(ContentDestination.TypesOverview, PageId("a")))
        assertEquals(page("a"), NavigationEntry.of(ContentDestination.Page, PageId("a")))
        assertNull(NavigationEntry.of(ContentDestination.Page, null))
    }

    @Test
    fun navigationKeysPerPlatform() {
        fun key(left: Boolean = false, right: Boolean = false, leftBracket: Boolean = false, rightBracket: Boolean = false, apple: Boolean = false, ctrl: Boolean = false, meta: Boolean = false, shift: Boolean = false, alt: Boolean = false) =
            navigationShortcutFor(left, right, leftBracket, rightBracket, apple, ctrl, meta, shift, alt)

        assertEquals(ShellShortcut.NavigateBack, key(left = true, alt = true))
        assertEquals(ShellShortcut.NavigateForward, key(right = true, alt = true))
        assertNull(key(left = true, alt = true, shift = true))
        assertNull(key(left = true, alt = true, ctrl = true))
        assertNull(key(left = true))
        // macOS: Alt+← moves by a word; ⌘[ / ⌘] navigate.
        assertNull(key(left = true, alt = true, apple = true))
        assertEquals(ShellShortcut.NavigateBack, key(leftBracket = true, meta = true, apple = true))
        assertEquals(ShellShortcut.NavigateForward, key(rightBracket = true, meta = true, apple = true))
    }
}
