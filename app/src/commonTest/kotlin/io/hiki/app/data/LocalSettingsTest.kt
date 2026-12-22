package io.hiki.app.data

import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarMetrics
import io.hiki.app.ui.menu.HikiColorStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Local per-device settings and pins survive a restart (a new instance over the same storage). */
class LocalSettingsTest {
    @Test
    fun sidebarSettingsRoundTrip() {
        val storage = InMemoryKeyValueStorage()
        val settings = PersistedSidebarLocalSettings(storage)
        assertTrue(settings.railExpanded.value)
        assertEquals(SidebarMetrics.DefaultRailWidthDp, settings.railWidthDp.value)
        assertEquals(emptySet(), settings.expandedPageIds.value)

        settings.setPageExpanded(PageId("a"), true)
        settings.setPageExpanded(PageId("b"), true)
        settings.setPageExpanded(PageId("a"), false)
        settings.setRailExpanded(false)
        settings.setRailWidthDp(333f)
        settings.setLastOpenedPageId(PageId("b"))

        val restarted = PersistedSidebarLocalSettings(storage)
        assertEquals(setOf(PageId("b")), restarted.expandedPageIds.value)
        assertEquals(false, restarted.railExpanded.value)
        assertEquals(333f, restarted.railWidthDp.value)
        assertEquals(PageId("b"), restarted.lastOpenedPageId.value)
    }

    @Test
    fun railWidthIsClampedAndBadValuesFallBack() {
        val storage = InMemoryKeyValueStorage(
            mapOf(
                LocalSettingKeys.RAIL_WIDTH_DP to "9999",
                LocalSettingKeys.RAIL_EXPANDED to "maybe",
                LocalSettingKeys.EXPANDED_PAGES to ",, a ,",
            ),
        )
        val settings = PersistedSidebarLocalSettings(storage)
        assertEquals(SidebarMetrics.MaxRailWidthDp, settings.railWidthDp.value)
        assertTrue(settings.railExpanded.value)
        assertEquals(setOf(PageId("a")), settings.expandedPageIds.value)
        assertNull(settings.lastOpenedPageId.value)
    }

    @Test
    fun colorStyleDefaultsToVibrantAndPersistsOncePerDevice() {
        val storage = InMemoryKeyValueStorage(mapOf("ui.colorStyle" to "neon"))
        val preferences = io.hiki.app.settings.DevicePreferences(storage)
        assertEquals(HikiColorStyle.Vibrant, preferences.colorStyle.value)
        preferences.setColorStyle(HikiColorStyle.Standard)
        assertEquals("standard", storage.read("ui.colorStyle"))
        assertEquals(HikiColorStyle.Standard, io.hiki.app.settings.DevicePreferences(storage).colorStyle.value)
    }

    @Test
    fun aValueTheWorkspaceSettingsStoredCarriesOver() {
        // Before the settings split the open workspace's local settings read and wrote these keys in this same store.
        val storage = InMemoryKeyValueStorage(mapOf("ui.colorStyle" to "standard", "comments.inline" to "icons"))
        val preferences = io.hiki.app.settings.DevicePreferences(storage)
        assertEquals(HikiColorStyle.Standard, preferences.colorStyle.value)
        assertEquals(io.hiki.app.comments.InlineComments.Icons, preferences.inline.value)
        preferences.setInline(io.hiki.app.comments.InlineComments.Beside)
        assertEquals("beside", storage.read("comments.inline"))
    }

    @Test
    fun pinnedPagesRoundTripInOrder() {
        val storage = InMemoryKeyValueStorage()
        val pins = LocalPinnedPages(storage)
        pins.setPinned(PageId("b"), true)
        pins.setPinned(PageId("a"), true)
        pins.setPinned(PageId("b"), true)
        assertEquals(listOf(PageId("b"), PageId("a")), LocalPinnedPages(storage).pinnedPageIds.value)
        pins.setPinned(PageId("b"), false)
        assertEquals(listOf(PageId("a")), LocalPinnedPages(storage).pinnedPageIds.value)
    }

    @Test
    fun twoWebTabsSharingTheStorageKeepEachOthersPinsAndExpandedPages() {
        // Two tabs, one localStorage (docs/operations.md §5.4): each loaded the empty list at start.
        val storage = InMemoryKeyValueStorage()
        val firstTab = LocalPinnedPages(storage)
        val secondTab = LocalPinnedPages(storage)
        firstTab.setPinned(PageId("a"), true)
        secondTab.setPinned(PageId("b"), true)
        assertEquals(listOf(PageId("a"), PageId("b")), LocalPinnedPages(storage).pinnedPageIds.value)
        assertEquals(listOf(PageId("a"), PageId("b")), secondTab.pinnedPageIds.value)

        val firstSidebar = PersistedSidebarLocalSettings(storage)
        val secondSidebar = PersistedSidebarLocalSettings(storage)
        firstSidebar.setPageExpanded(PageId("x"), true)
        secondSidebar.setPageExpanded(PageId("y"), true)
        assertEquals(setOf(PageId("x"), PageId("y")), PersistedSidebarLocalSettings(storage).expandedPageIds.value)
    }
}
