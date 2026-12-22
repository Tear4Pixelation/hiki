package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlockSyntaxTest {
    private fun kindOf(text: String): BlockKind = BlockSyntax.of(text).kind

    @Test
    fun detectsEveryKind() {
        assertEquals(BlockKind.Paragraph, kindOf("plain"))
        assertEquals(BlockKind.Heading1, kindOf("# a"))
        assertEquals(BlockKind.Heading2, kindOf("## a"))
        assertEquals(BlockKind.Heading3, kindOf("### a"))
        assertEquals(BlockKind.BulletItem, kindOf("- a"))
        assertEquals(BlockKind.BulletItem, kindOf("* a"))
        assertEquals(BlockKind.BulletItem, kindOf("+ a"))
        assertEquals(BlockKind.NumberedItem, kindOf("1. a"))
        assertEquals(BlockKind.NumberedItem, kindOf("42. a"))
        assertEquals(BlockKind.Checkbox, kindOf("- [ ] a"))
        assertEquals(BlockKind.Checkbox, kindOf("- [x] a"))
        assertEquals(BlockKind.Checkbox, kindOf("* [X] a"))
        assertEquals(BlockKind.Quote, kindOf("> a"))
        assertEquals(BlockKind.CodeBlock, kindOf("```kotlin\nval x = 1\n```"))
        assertEquals(BlockKind.Divider, kindOf("---"))
    }

    @Test
    fun nearMissesStayParagraphs() {
        listOf("#a", "-a", "1.a", "1)", "x. a", ">a", "----", "--- ", "1234567890. too long", "`` not a fence")
            .forEach { text -> assertEquals(BlockKind.Paragraph, kindOf(text), text) }
        // "- [ ]" without the trailing space is a bullet whose content is "[ ]", once the space is typed it is a box.
        assertEquals(BlockKind.BulletItem, kindOf("- [ ]x"))
    }

    @Test
    fun emptyListItemsAreRecognised() {
        assertTrue(BlockSyntax.of("- ").isEmpty)
        assertTrue(BlockSyntax.of("1. ").isEmpty)
        assertTrue(BlockSyntax.of("    - [ ] ").isEmpty)
        assertFalse(BlockSyntax.of("- a").isEmpty)
    }

    @Test
    fun listIndentationIsTwoSpacesPerLevel() {
        val nested = BlockSyntax.of("    - deep")
        assertEquals(BlockKind.BulletItem, nested.kind)
        assertEquals(2, nested.indentLevel)
        assertEquals(6, nested.prefixEnd)
        assertEquals(4, nested.indentationLength)
        assertEquals("- ", nested.marker)
        assertEquals(1, BlockSyntax.of("   1. odd").indentLevel)
        assertEquals(0, BlockSyntax.of(" - one space").indentLevel)
        // Only list items can be indented.
        assertEquals(BlockKind.Paragraph, kindOf("  > quote"))
        assertEquals(BlockKind.Paragraph, kindOf("  plain"))
    }

    @Test
    fun checkboxAndNumberDetails() {
        val checked = BlockSyntax.of("  - [x] done")
        assertTrue(checked.checked)
        assertEquals(8, checked.prefixEnd)
        assertFalse(BlockSyntax.of("- [ ] open").checked)
        val numbered = BlockSyntax.of("12. twelve")
        assertEquals(12, numbered.writtenNumber)
        assertEquals("12. ", numbered.marker)
        assertEquals(4, numbered.prefixEnd)
    }

    @Test
    fun closedCodeBlockHasPrefixContentAndSuffix() {
        val text = "```kotlin\nval x = 1\n\nprintln(x)\n```"
        val syntax = BlockSyntax.of(text)
        assertEquals("kotlin", syntax.codeLanguage)
        assertEquals("val x = 1\n\nprintln(x)", text.substring(syntax.content.start, syntax.content.end))
        assertEquals("\n```", text.substring(syntax.suffix.start, syntax.suffix.end))
        assertTrue(syntax.isClosedCodeBlock)
    }

    @Test
    fun unclosedAndEmptyCodeBlocks() {
        val openingOnly = BlockSyntax.of("```js")
        assertEquals(5, openingOnly.prefixEnd)
        assertTrue(openingOnly.isEmpty)
        assertFalse(openingOnly.isClosedCodeBlock)
        val unclosed = BlockSyntax.of("```\ncode")
        assertEquals(TextRange(4, 8), unclosed.content)
        assertFalse(unclosed.isClosedCodeBlock)
        val empty = BlockSyntax.of("```\n```")
        assertTrue(empty.isEmpty)
        assertTrue(empty.isClosedCodeBlock)
        assertEquals(TextRange(4, 7), empty.suffix)
    }

    @Test
    fun codeAndDividerHaveNoInlineFormatting() {
        val code = InlineParser.parse("```\n**not bold** `x`\n```")
        assertTrue(code.spans.isEmpty())
        assertEquals(BlockKind.CodeBlock, code.kind)
        assertEquals(TextRange(4, 4 + "**not bold** `x`".length), code.syntax.content)
        assertTrue(InlineParser.parse("---").spans.isEmpty())
    }

    @Test
    fun inlineFormattingAfterListPrefixes() {
        val parsed = InlineParser.parse("  - [ ] *a*")
        assertEquals(BlockKind.Checkbox, parsed.kind)
        assertEquals(TextRange(0, 8), parsed.prefix)
        assertEquals(TextRange(8, 11), parsed.spans.single().raw)
    }

    @Test
    fun displayHidesFencesAndDividers() {
        val code = DisplayProjection.project(InlineParser.parse("```kotlin\nval x = 1\n```")) { null }
        assertEquals("val x = 1", code.text)
        assertEquals(10, code.displayToRaw(0))
        assertEquals(19, code.displayToRaw(code.text.length))
        val emptyCode = DisplayProjection.project(InlineParser.parse("```\n```")) { null }
        assertEquals("", emptyCode.text)
        assertEquals(4, emptyCode.displayToRaw(0))
        val divider = DisplayProjection.project(InlineParser.parse("---")) { null }
        assertEquals("", divider.text)
        assertEquals("done", DisplayProjection.project(InlineParser.parse("- [x] done")) { null }.text)
        assertEquals("quoted", DisplayProjection.project(InlineParser.parse("> quoted")) { null }.text)
    }
}
