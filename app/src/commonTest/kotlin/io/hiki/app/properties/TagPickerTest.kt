package io.hiki.app.properties

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The tag picker's entries (G30): the `#tag` menu's ranking, normalized like the tags line, Create for a new tag. */
class TagPickerTest {
    private val tags = listOf(
        WorkspaceTag("physics", 3),
        WorkspaceTag("Philosophy", 5),
        WorkspaceTag("school", 9),
        WorkspaceTag("photos", 3),
    )

    @Test
    fun matchesStartWithTheQueryMostUsedFirst() {
        // Ignoring case and a typed `#`; most pages first, then by name.
        assertEquals(listOf("Philosophy", "photos", "physics"), TagPicker.entries(tags, "#PH").tags.map { it.name })
        // An empty query lists every tag (up to the limit).
        assertEquals(listOf("school", "Philosophy", "photos", "physics"), TagPicker.entries(tags, "").tags.map { it.name })
        val many = (1..20).map { WorkspaceTag("tag$it", it) }
        assertEquals(TagPicker.MAX_TAGS, TagPicker.entries(many, "tag").tags.size)
    }

    @Test
    fun createIsOfferedForANewValidTagOnly() {
        // Normalized like the tags line: no `#`, trimmed.
        assertEquals("Chemistry", TagPicker.entries(tags, "  #Chemistry ").create)
        // An existing tag in any case: no Create (picking the existing one keeps one spelling).
        assertNull(TagPicker.entries(tags, "PHYSICS").create)
        // Nothing left after normalizing.
        assertNull(TagPicker.entries(tags, "#").create)
        assertNull(TagPicker.entries(tags, "   ").create)
        // Too long for a Tag value.
        assertNull(TagPicker.entries(tags, "x".repeat(201)).create)
    }

    @Test
    fun aListLeavesOutItsOwnTags() {
        val entries = TagPicker.entries(tags, "ph", exclude = listOf("PHYSICS"))
        assertEquals(listOf("Philosophy", "photos"), entries.tags.map { it.name })
        // Nor offers to create one it has.
        assertNull(TagPicker.entries(emptyList(), "maths", exclude = listOf("Maths")).create)
    }

    @Test
    fun tagValuesAreNormalizedOrRefused() {
        assertEquals("Physics", TagPicker.tag("#Physics "))
        assertNull(TagPicker.tag("##"))
        assertNull(TagPicker.tag("a\u0007b"))
        assertEquals("#physics", TagPicker.label("physics"))
    }
}
