package io.hiki.app.outline

import io.hiki.core.markdown.Container
import io.hiki.core.markdown.Containers
import io.hiki.core.model.BlockId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which headings the outline lists (docs/ui-outline.md §2). */
class PageOutlineTest {
    private fun entriesOf(vararg texts: String, isCollapsed: (Container) -> Boolean = Containers::defaultCollapsed): List<OutlineEntry> {
        val ids = texts.indices.map { index -> BlockId("block-$index") }
        return PageOutline.entries(ids, texts.toList(), Containers.structure(texts.toList()), isCollapsed, pageTitle = { null })
    }

    @Test
    fun headingsAreListedWithTheirLevelAndShownText() {
        val entries = entriesOf("# Overview", "Some text", "## **Goals** and `code`", "### Inventory", "#### Not a heading")
        assertEquals(listOf("Overview" to 1, "Goals and code" to 2, "Inventory" to 3), entries.map { it.text to it.level })
        assertEquals(listOf(0, 2, 3), entries.map { it.blockIndex })
    }

    @Test
    fun calloutTitlesDatabasesAndEmptyHeadingsAreNotListed() {
        val entries = entriesOf("> [!NOTE]+ Before you migrate", "> ## Inside", "```hiki-database\n{}\n```", "## ", "# Kept")
        assertEquals(listOf("Inside", "Kept"), entries.map { it.text })
    }

    @Test
    fun headingsInAFoldedCalloutNameItsHeader() {
        val entries = entriesOf("# Top", "> [!NOTE]- Folded", "> ### Rollback plan", "> [!TIP]+ Open", "> ## Shortcuts")
        val rollback = entries.single { it.text == "Rollback plan" }
        assertTrue(rollback.isFolded)
        assertEquals(listOf(BlockId("block-1")), rollback.foldedCallouts)
        assertFalse(entries.single { it.text == "Shortcuts" }.isFolded)
        // The viewer opened the folded one: nothing is folded any more.
        assertTrue(entriesOf("> [!NOTE]- Folded", "> ### Rollback plan", isCollapsed = { false }).none { it.isFolded })
    }

    @Test
    fun theOutlineShowsFromTwoHeadings() {
        assertEquals(2, PageOutline.MIN_HEADINGS)
        assertFalse(PageOutline.isShown(entriesOf("# Only one", "text")))
        assertTrue(PageOutline.isShown(entriesOf("# One", "## Two")))
    }

    @Test
    fun searchMatchesEveryWordIgnoringCase() {
        val entries = entriesOf("# Phase 1: Preparation", "## Phase 2: Cut-over", "# Risks")
        assertEquals(listOf("Phase 2: Cut-over"), PageOutline.matching(entries, "phase CUT").map { it.text })
        assertEquals(entries, PageOutline.matching(entries, "  "))
    }
}
