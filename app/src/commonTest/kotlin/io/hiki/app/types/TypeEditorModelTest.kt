package io.hiki.app.types

import io.hiki.app.search.SearchListItem
import io.hiki.app.search.SearchScope
import io.hiki.app.search.SearchTreeIndex
import io.hiki.app.search.TypeSearchEntry
import io.hiki.app.search.buildSearchList
import io.hiki.core.model.TypeId
import io.hiki.core.properties.ConversionPreview
import io.hiki.storage.TypeSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The type editor's pure rules (hiki/docs/ui-types.md). */
class TypeEditorModelTest {
    @Test
    fun fallbackNamesShowAsAnEmptyField() {
        // The names themselves come from core (nextFreeTypeName(UNTITLED_TYPE_NAME), T6).
        assertTrue(isFallbackTypeName("Untitled type"))
        assertTrue(isFallbackTypeName("Untitled type 12"))
        assertFalse(isFallbackTypeName("Untitled type 1"))
        assertFalse(isFallbackTypeName("Untitled types"))
    }

    @Test
    fun overviewAndSearchLinesCount() {
        val book = TypeSummary(TypeId("book"), "Book", "menu_book", propertyCount = 6, pageCount = 1, incompletePageCount = 0, descriptionFirstLine = "A book I own")
        assertEquals("6 properties · used by 1 page · A book I own", TypeTexts.overviewSupportingLine(book))
        assertEquals("6 properties · used by 1 page", TypeTexts.overviewSupportingLine(book.copy(descriptionFirstLine = null)))
        assertEquals("Type · 6 properties · 1 page", TypeTexts.searchDetail(book))
        assertEquals("1 type. A type is a set of properties a page can implement.", TypeTexts.overviewSubtitle(1))
    }

    @Test
    fun iconPickerSuggestsByTheTypesNameAndSearchesKeywords() {
        val suggested = iconPickerContent("", "Book").sections.first()
        assertEquals("Suggested for “Book”", suggested.title)
        assertTrue("menu_book" in suggested.icons && "bookmark" in suggested.icons)
        assertTrue(suggested.icons.size <= MAX_SUGGESTED_ICONS)
        assertEquals("163 icons", iconPickerContent("", "Book").countText)
        // Keywords: "food" finds restaurant; names with underscores as spaces.
        assertTrue("restaurant" in iconPickerContent("food", "Recipe").cells)
        assertTrue("menu_book" in iconPickerContent("menu book", "x").cells)
        assertEquals("No icon matches “zzz”.", noIconMatch("zzz"))
        assertTrue(iconPickerContent("zzz", "Book").cells.isEmpty())
        // No word of 3+ letters: no suggestions.
        assertEquals(listOf("All icons"), iconPickerContent("", "TV").sections.map { it.title })
    }

    @Test
    fun allListsTypesOnlyOnAStrongMatchBelowThePages() {
        assertTrue(isStrongTypeMatch("Book", "book"))
        assertTrue(isStrongTypeMatch("Book", "Boo"))
        assertFalse(isStrongTypeMatch("Book", "Bo"))
        assertFalse(isStrongTypeMatch("Notebook", "book"))
        val types = listOf("Book", "Bookmark", "Booking", "Bookshelf", "Task").map { TypeSearchEntry(TypeId(it), it, null, "Type · 0 properties · 0 pages") }
        val index = SearchTreeIndex(emptyList())
        val all = buildSearchList("Boo", SearchScope.All, emptyList(), emptyList(), index, emptyList(), types = types)
        assertEquals(SearchListItem.Header("Types", 3), all.first())
        assertEquals(listOf("Book", "Booking", "Bookmark"), all.filterIsInstance<SearchListItem.Type>().map { it.entry.name })
        // The Types scope: every name containing the query, no header; nothing: its own line.
        val scoped = buildSearchList("as", SearchScope.Types, emptyList(), emptyList(), index, emptyList(), types = types)
        assertEquals(listOf("Task"), scoped.filterIsInstance<SearchListItem.Type>().map { it.entry.name })
        assertEquals(listOf(SearchListItem.Message("No types match “zz”.")), buildSearchList("zz", SearchScope.Types, emptyList(), emptyList(), index, emptyList(), types = types))
        // Title and Content: pages only.
        assertTrue(buildSearchList("Book", SearchScope.Title, emptyList(), emptyList(), index, emptyList(), types = types).none { it is SearchListItem.Type })
    }

    @Test
    fun retypeSummaryWording() {
        val none = retypeSummary(ConversionPreview(emptyList(), emptyList()))
        assertEquals(null, none.failingText)
        val summary = RetypeSummary(pageCount = 4, converting = 2, failing = 2)
        assertEquals("4 pages have a value. 2 convert", summary.lead)
        assertEquals("2 don’t", summary.failingText)
        assertTrue(summary.tail.startsWith(": those pages become incomplete"))
        assertEquals("1 doesn’t", RetypeSummary(1, 0, 1).failingText)
    }
}
