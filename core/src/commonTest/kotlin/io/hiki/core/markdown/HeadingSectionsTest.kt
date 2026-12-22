package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HeadingSectionsTest {
    private fun sectionOf(texts: List<String>, index: Int): IntRange? {
        val syntaxes = texts.map { BlockSyntax.of(it) }
        return HeadingSections.sectionOf(syntaxes, Containers.structureOf(syntaxes), index)
    }

    private fun hidden(texts: List<String>, collapsed: Set<Int>): List<Int> {
        val syntaxes = texts.map { BlockSyntax.of(it) }
        return HeadingSections.hidden(syntaxes, Containers.structureOf(syntaxes)) { it in collapsed }
            .withIndex().filter { it.value }.map { it.index }
    }

    @Test
    fun aSectionRunsToTheNextHeadingOfTheSameOrAHigherLevel() {
        val page = listOf("# A", "text", "## B", "more", "### C", "deep", "## D", "after", "# E", "end")
        assertEquals(1..7, sectionOf(page, 0))
        assertEquals(3..5, sectionOf(page, 2))
        assertEquals(5..5, sectionOf(page, 4))
        assertEquals(9..9, sectionOf(page, 8))
    }

    @Test
    fun aHeadingWithNothingAfterItHasNoSection() {
        assertNull(sectionOf(listOf("## A", "## B"), 0))
        assertNull(sectionOf(listOf("text", "# A"), 1))
        assertNull(sectionOf(listOf("text", "more"), 0))
    }

    @Test
    fun aSectionStaysInItsContainerAndNestedHeadingsDoNotEndIt() {
        val page = listOf("> [!NOTE] Title", "> ## Inside", "> body", "after the callout")
        assertEquals(2..2, sectionOf(page, 1))
        val outside = listOf("## Top", "> # Quoted big heading", "> text", "below")
        assertEquals(1..3, sectionOf(outside, 0))
    }

    @Test
    fun calloutHeadersAreNotHeadings() {
        assertNull(sectionOf(listOf("> [!NOTE] # Not a heading", "> body"), 0))
    }

    @Test
    fun collapsedHeadingsHideTheirSectionsIncludingNestedOnes() {
        val page = listOf("# A", "text", "## B", "more", "# C", "end")
        assertEquals(listOf(1, 2, 3), hidden(page, setOf(0)))
        assertEquals(listOf(3), hidden(page, setOf(2)))
        assertEquals(listOf(1, 2, 3), hidden(page, setOf(0, 2)))
        assertEquals(listOf(5), hidden(page, setOf(4)))
    }
}
