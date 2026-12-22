package io.hiki.core.editing

import kotlin.test.Test
import kotlin.test.assertEquals

class InlineMarksTest {
    @Test
    fun removesBoldItalicStrikethroughAndCode() {
        assertEquals("one two three four", InlineMarks.clear("**one** *two* ~~three~~ `four`"))
    }

    @Test
    fun keepsTheBlockSyntax() {
        assertEquals("## Title here", InlineMarks.clear("## **Title** here"))
        assertEquals("- [ ] task", InlineMarks.clear("- [ ] *task*"))
        assertEquals("> quoted", InlineMarks.clear("> **quoted**"))
    }

    @Test
    fun keepsPageLinksMathAndFormulas() {
        val link = "[Release notes](hiki:page/01934d6e-1111-7000-8000-000000000001)"
        assertEquals("see $link and \$x^2\$", InlineMarks.clear("**see** $link and \$x^2\$"))
        assertEquals("total {= 1 + 2 }", InlineMarks.clear("*total* {= 1 + 2 }"))
    }

    @Test
    fun leavesBlocksWithoutInlineFormattingAlone() {
        val code = "```kotlin\nval bold = \"**not bold**\"\n```"
        assertEquals(code, InlineMarks.clear(code))
        val math = "$$\n\\mathbf{x}\n$$"
        assertEquals(math, InlineMarks.clear(math))
        assertEquals("---", InlineMarks.clear("---"))
        val table = "| **a** | b |\n| --- | --- |\n| 1 | 2 |"
        assertEquals(table, InlineMarks.clear(table))
        val embed = "```hiki-embed\n{\"v\":1}\n```"
        assertEquals(embed, InlineMarks.clear(embed))
    }

    @Test
    fun plainTextIsUnchanged() {
        assertEquals("nothing to clear", InlineMarks.clear("nothing to clear"))
    }
}
