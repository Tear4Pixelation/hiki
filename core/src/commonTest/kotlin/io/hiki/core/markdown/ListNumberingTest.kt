package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals

class ListNumberingTest {
    private fun numbers(vararg texts: String): List<Int> = ListNumbering.displayNumbers(texts.map(BlockSyntax::of))

    @Test
    fun countsUpWithinARunWhateverIsWritten() {
        assertEquals(listOf(1, 2, 3), numbers("1. a", "1. b", "7. c"))
    }

    @Test
    fun runStartsAtTheFirstWrittenNumber() {
        assertEquals(listOf(5, 6), numbers("5. a", "1. b"))
    }

    @Test
    fun nestedItemsNumberPerLevelWithoutBreakingTheOuterRun() {
        assertEquals(
            listOf(1, 1, 2, 0, 2, 3),
            numbers("1. a", "  1. a.1", "  1. a.2", "    - deep bullet", "1. b", "1. c"),
        )
    }

    @Test
    fun aNewNestedRunRestartsAfterItsParentChanges() {
        assertEquals(listOf(1, 1, 2, 1), numbers("1. a", "  1. x", "1. b", "  1. y"))
    }

    @Test
    fun nonListBlocksAndOtherListKindsEndRuns() {
        assertEquals(listOf(1, 0, 1), numbers("1. a", "paragraph", "1. b"))
        assertEquals(listOf(1, 0, 1), numbers("1. a", "- bullet", "1. b"))
        assertEquals(listOf(1, 0, 1), numbers("1. a", "- [ ] box", "1. b"))
        assertEquals(listOf(0, 0), numbers("# heading", "- x"))
    }
}
