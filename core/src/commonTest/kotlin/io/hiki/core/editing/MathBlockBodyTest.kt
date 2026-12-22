package io.hiki.core.editing

import io.hiki.core.markdown.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A math block's body edited without its `$$` fences (docs/ui-math.md). In these strings `\$` is a Kotlin dollar. */
class MathBlockBodyTest {
    @Test
    fun theBodyIsBetweenTheFences() {
        assertEquals(TextRange(3, 12), MathBlockBody.rangeOf("\$\$\nx^2\n+ y^2\n\$\$"))
        assertEquals(TextRange(2, 5), MathBlockBody.rangeOf("\$\$x^2\$\$"), "one line")
        assertEquals(TextRange(3, 3), MathBlockBody.rangeOf("\$\$\n\n\$\$"), "empty")
        assertEquals(TextRange(3, 3), MathBlockBody.rangeOf("\$\$\n\$\$"), "empty, one shared line break")
        assertEquals(TextRange(5, 6), MathBlockBody.rangeOf("> \$\$\nx\n\$\$"), "in a quote")
        assertEquals(TextRange(3, 4), MathBlockBody.rangeOf("\$\$\nx"), "not closed yet")
    }

    @Test
    fun nothingIsHiddenElsewhere() {
        assertNull(MathBlockBody.rangeOf("\$\$"), "the opening fence being typed")
        assertNull(MathBlockBody.rangeOf("\$\$5 off"))
        assertNull(MathBlockBody.rangeOf("a \$x\$ b"))
        assertNull(MathBlockBody.rangeOf("```\ncode\n```"))
    }

    @Test
    fun ordinaryTypingIsLeftAlone() {
        assertNull(MathBlockBody.normalize("\$\$\nx\n\$\$", "\$\$\nxy\n\$\$", 5, 5))
        assertNull(MathBlockBody.normalize("\$\$\nx\n\$\$", "\$\$\nx\ny\n\$\$", 6, 6), "multi-line")
        assertNull(MathBlockBody.normalize("\$\$\nx\n\$\$", "\$\$\n\n\$\$", 3, 3), "emptied: stays fenced")
        assertNull(MathBlockBody.normalize("\$\$\nx\n\$\$", "\$\$\nx\$\n\$\$", 5, 5), "one dollar")
        assertNull(MathBlockBody.normalize("\$\$x\$\$", "\$\$xy\$\$", 4, 4), "one line")
        assertNull(MathBlockBody.normalize("paragraph", "paragraph \$\$", 12, 12), "not a math block")
    }

    @Test
    fun aTypedFenceIsNotDoubled() {
        // The second `$` typed at the end of the body: both go.
        val atEnd = MathBlockBody.normalize("\$\$\nx\$\n\$\$", "\$\$\nx\$\$\n\$\$", 6, 6)
        assertEquals(MathBlockBody.Normalized("\$\$\nx\n\$\$", 4, 4), atEnd)
        // In the middle of a one-line block (`$$a$$b$$` would be a paragraph).
        val oneLine = MathBlockBody.normalize("\$\$a\$b\$\$", "\$\$a\$\$b\$\$", 5, 5)
        assertEquals(MathBlockBody.Normalized("\$\$ab\$\$", 3, 3), oneLine)
        // On a line of its own: the line goes too.
        val ownLine = MathBlockBody.normalize("\$\$\nx\n\$\n\$\$", "\$\$\nx\n\$\$\n\$\$", 7, 7)
        assertEquals(MathBlockBody.Normalized("\$\$\nx\n\$\$", 4, 4), ownLine)
    }

    @Test
    fun aPastedFormulaLosesItsFences() {
        val fenced = MathBlockBody.normalize("\$\$\n\n\$\$", "\$\$\n\$\$\n\\frac12\n\$\$\n\$\$", 16, 16)
        assertEquals(MathBlockBody.Normalized("\$\$\n\\frac12\n\$\$", 10, 10), fenced)
        val oneLine = MathBlockBody.normalize("\$\$\nx + \n\$\$", "\$\$\nx + \$\$y^2\$\$\n\$\$", 14, 14)
        assertEquals(MathBlockBody.Normalized("\$\$\nx + y^2\n\$\$", 10, 10), oneLine)
    }

    @Test
    fun aOneLineBlockTakesTheFencedFormWhenItNeedsTo() {
        // A pasted line break.
        val broken = MathBlockBody.normalize("\$\$ab\$\$", "\$\$a\nb\$\$", 4, 4)
        assertEquals(MathBlockBody.Normalized("\$\$\na\nb\n\$\$", 5, 5), broken)
        // The LaTeX deleted: `$$$$` would be a paragraph.
        val emptied = MathBlockBody.normalize("\$\$x\$\$", "\$\$\$\$", 2, 2)
        assertEquals(MathBlockBody.Normalized("\$\$\n\n\$\$", 3, 3), emptied)
        val inQuote = MathBlockBody.normalize("> \$\$x\$\$", "> \$\$\$\$", 4, 4)
        assertEquals(MathBlockBody.Normalized("> \$\$\n\n\$\$", 5, 5), inQuote)
    }

    @Test
    fun aSelectionIsMapped() {
        // `$$` pasted over nothing in front of a selected `b`, the selection kept on `b`.
        val mapped = MathBlockBody.normalize("\$\$\nab\n\$\$", "\$\$\na\$\$b\n\$\$", 6, 7)
        assertEquals(MathBlockBody.Normalized("\$\$\nab\n\$\$", 4, 5), mapped)
    }

    @Test
    fun typingAfterAnOpeningFenceStartsTheBlock() {
        assertEquals(MathBlockBody.Normalized("\$\$\nx\n\$\$", 4, 4), MathBlockBody.openByTyping("\$\$", "\$\$x"))
        assertEquals(MathBlockBody.Normalized("> \$\$\n\\\n\$\$", 6, 6), MathBlockBody.openByTyping("> \$\$", "> \$\$\\"), "in a quote")
        assertNull(MathBlockBody.openByTyping("\$\$", "\$\$ "), "a blank keeps the paragraph")
        assertNull(MathBlockBody.openByTyping("\$\$", "\$\$\$"), "a third dollar")
        assertNull(MathBlockBody.openByTyping("\$\$", "\$\$\n"), "Enter opens the fences itself")
        assertNull(MathBlockBody.openByTyping("\$", "\$\$"), "the second dollar")
        assertNull(MathBlockBody.openByTyping("\$\$ a", "\$\$ ab"), "a paragraph starting with \$\$")
        assertNull(MathBlockBody.openByTyping("\$\$\nx\n\$\$", "\$\$\nxy\n\$\$"), "already open")
    }
}
