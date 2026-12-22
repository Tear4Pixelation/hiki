package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Block syntax of containers and callout headers, and the container structure (docs/callouts.md §1, §2.2). */
class CalloutsTest {
    @Test
    fun plainQuoteIsAParagraphAtDepthOne() {
        val syntax = BlockSyntax.of("> text")
        assertEquals(BlockKind.Quote, syntax.kind)
        assertEquals(BlockKind.Paragraph, syntax.innerKind)
        assertEquals(1, syntax.containerDepth)
        assertEquals(2, syntax.prefixEnd)
        assertEquals("> ", syntax.marker)
        assertNull(syntax.callout)
    }

    @Test
    fun existingMultiLineQuoteKeepsItsReading() {
        val syntax = BlockSyntax.of("> first\nsecond")
        assertEquals(BlockKind.Quote, syntax.kind)
        assertEquals(1, syntax.containerDepth)
        assertEquals(TextRange(2, 14), syntax.content)
    }

    @Test
    fun blocksInsideContainers() {
        val bullet = BlockSyntax.of("> - item")
        assertEquals(BlockKind.BulletItem, bullet.kind)
        assertEquals(1, bullet.containerDepth)
        assertEquals(4, bullet.prefixEnd)
        assertEquals("- ", bullet.marker)
        assertEquals(2, bullet.indentationLength)
        assertEquals(0, bullet.indentationSpaces)

        val nestedItem = BlockSyntax.of("> > " + "  1. two")
        assertEquals(BlockKind.NumberedItem, nestedItem.kind)
        assertEquals(2, nestedItem.containerDepth)
        assertEquals(1, nestedItem.indentLevel)
        assertEquals(6, nestedItem.indentationLength)
        assertEquals(2, nestedItem.indentationSpaces)

        val heading = BlockSyntax.of("> ## Title")
        assertEquals(BlockKind.Heading2, heading.kind)
        assertEquals(5, heading.prefixEnd)

        val code = BlockSyntax.of("> ```kotlin\nval x = 1\n```")
        assertEquals(BlockKind.CodeBlock, code.kind)
        assertEquals("kotlin", code.codeLanguage)
        assertTrue(code.isClosedCodeBlock)
        assertEquals("val x = 1", "> ```kotlin\nval x = 1\n```".substring(code.prefixEnd, code.suffixStart))

        val math = BlockSyntax.of("> $\$x^2$$")
        assertEquals(BlockKind.MathBlock, math.kind)
        assertTrue(math.isSingleLineMathBlock)

        val nestedQuote = BlockSyntax.of("> > deep")
        assertEquals(BlockKind.Quote, nestedQuote.kind)
        assertEquals(2, nestedQuote.containerDepth)
        assertEquals(4, nestedQuote.prefixEnd)
    }

    @Test
    fun tablesAndDatabasesExistOnlyAtTopLevel() {
        assertEquals(BlockKind.Table, BlockSyntax.of("| a |\n| --- |").kind)
        assertEquals(BlockKind.Quote, BlockSyntax.of("> | a |\n| --- |").kind)
        assertTrue(BlockSyntax.of("```hiki-database\n{}\n```").isDatabase)
        assertFalse(BlockSyntax.of("> ```hiki-database\n{}\n```").isDatabase)
    }

    @Test
    fun containerDepthIsCapped() {
        val text = "> ".repeat(BlockSyntax.MAX_CONTAINER_DEPTH + 1) + "x"
        val syntax = BlockSyntax.of(text)
        assertEquals(BlockSyntax.MAX_CONTAINER_DEPTH, syntax.containerDepth)
        assertEquals("> x", text.substring(syntax.prefixEnd))
    }

    @Test
    fun aQuoteNeedsItsSpace() {
        assertEquals(BlockKind.Paragraph, BlockSyntax.of(">").kind)
        assertEquals(BlockKind.Paragraph, BlockSyntax.of(">text").kind)
        val empty = BlockSyntax.of("> ")
        assertEquals(BlockKind.Quote, empty.kind)
        assertTrue(empty.isEmpty)
    }

    @Test
    fun calloutHeaders() {
        val text = "> [!NOTE] My title"
        val syntax = BlockSyntax.of(text)
        val header = assertNotNull(syntax.callout)
        assertEquals(BlockKind.Quote, syntax.kind)
        assertEquals(CalloutType.Note, header.type)
        assertEquals(CalloutFold.None, header.fold)
        assertEquals(10, syntax.prefixEnd)
        assertEquals("My title", header.displayTitle(text))
        assertEquals(2, header.markerStart)
        assertEquals(9, header.markerEnd)

        val untitled = "> [!tip]"
        val tip = assertNotNull(BlockSyntax.of(untitled).callout)
        assertEquals(CalloutType.Tip, tip.type)
        assertEquals("Tip", tip.displayTitle(untitled))
        assertEquals(untitled.length, BlockSyntax.of(untitled).prefixEnd)

        for (type in CalloutType.entries) assertEquals(type, BlockSyntax.of("> [!${type.markerName.lowercase()}]").callout?.type)
    }

    @Test
    fun foldMarkers() {
        assertEquals(CalloutFold.Collapsed, Callouts.header("> [!NOTE]- Closed")?.fold)
        assertEquals(CalloutFold.Expanded, Callouts.header("> [!IMPORTANT]+ Open")?.fold)
        assertEquals(CalloutFold.Collapsed, Callouts.header("> [!TIP]-")?.fold)
        assertEquals("Closed", Callouts.header("> [!NOTE]- Closed")?.displayTitle("> [!NOTE]- Closed"))
        // Warnings and cautions never fold: the marker is read but ignored.
        val warning = assertNotNull(Callouts.header("> [!WARNING]- Careful"))
        assertEquals(CalloutType.Warning, warning.type)
        assertEquals(CalloutFold.None, warning.fold)
        assertEquals("Careful", warning.displayTitle("> [!WARNING]- Careful"))
        assertEquals(CalloutFold.None, Callouts.header("> [!CAUTION]+")?.fold)
    }

    @Test
    fun invalidMarkersAreAPlainQuote() {
        for (text in listOf("> [!SOMETHING] x", "> [!quote] x", "> [!cite] x", "> [!] x", "> [!NOTE x", "> [!NOTE]Title", "> [!NOTE]-x", "> [NOTE] x", "> text [!NOTE]")) {
            val syntax = BlockSyntax.of(text)
            assertNull(syntax.callout, text)
            assertEquals(BlockKind.Quote, syntax.kind, text)
            assertEquals(2, syntax.prefixEnd, text)
        }
        // Outside a quote the marker is text.
        assertNull(BlockSyntax.of("[!NOTE] x").callout)
        assertEquals(BlockKind.Paragraph, BlockSyntax.of("[!NOTE] x").kind)
    }

    @Test
    fun obsidianAliasesMapToTheNearestType() {
        val expected = mapOf(
            CalloutType.Note to listOf("info", "todo", "abstract", "summary", "tldr"),
            CalloutType.Tip to listOf("success", "check", "done", "example", "hint"),
            CalloutType.Important to listOf("question", "help", "faq"),
            CalloutType.Warning to listOf("attention"),
            CalloutType.Caution to listOf("danger", "error", "failure", "fail", "missing", "bug"),
        )
        for ((type, words) in expected) {
            for (word in words) {
                val text = "> [!$word]- Title"
                val header = assertNotNull(BlockSyntax.of(text).callout, word)
                assertEquals(type, header.type, word)
                assertEquals(word, header.word)
                assertTrue(header.isAlias)
                // Fold rules follow the mapped type.
                assertEquals(if (type.foldable) CalloutFold.Collapsed else CalloutFold.None, header.fold, word)
                assertEquals("Title", header.displayTitle(text))
            }
        }
        val untitled = assertNotNull(Callouts.header("> [!bug]"))
        assertEquals("Bug", untitled.label)
        assertEquals("Bug", untitled.displayTitle("> [!bug]"))
        assertEquals("Note", assertNotNull(Callouts.header("> [!note]")).label)
    }

    @Test
    fun aliasWordSurvivesRewritesButNotATypeChange() {
        assertEquals("> [!INFO]- Title", Callouts.canonical("> [!info]- Title"))
        assertEquals("> [!BUG] Title", Callouts.canonical("> [!bug]- Title"))
        assertEquals("> [!INFO]- Title", Callouts.withFold("> [!info]+ Title", CalloutFold.Collapsed))
        assertEquals("> [!danger] x", Callouts.withFold("> [!danger] x", CalloutFold.Collapsed), "a type that never folds is left as it is")
        assertEquals("> [!TIP]- Title", Callouts.withType("> [!info]- Title", CalloutType.Tip))
        assertEquals("> [!NOTE]- Title", Callouts.withType("> [!info]- Title", CalloutType.Note))
        // A word that is not an alias of the type is never written.
        assertEquals("> [!TIP]", Callouts.headerText(1, CalloutType.Tip, word = "info"))
    }

    @Test
    fun nestedCalloutHeader() {
        val syntax = BlockSyntax.of("> > [!CAUTION] Inner")
        assertEquals(2, syntax.containerDepth)
        assertEquals(CalloutType.Caution, syntax.callout?.type)
    }

    @Test
    fun canonicalHeaders() {
        assertEquals("> [!NOTE]- Title", Callouts.canonical("> [!note]- Title"))
        assertEquals("> [!WARNING] Careful", Callouts.canonical("> [!Warning]- Careful"))
        assertEquals("> > [!TIP]", Callouts.canonical("> > [!tip]"))
        assertEquals("> plain", Callouts.canonical("> plain"))
        assertEquals("> [!TIP]+ x", Callouts.headerText(1, CalloutType.Tip, CalloutFold.Expanded, "x"))
        assertEquals("> > [!CAUTION]", Callouts.headerText(2, CalloutType.Caution, CalloutFold.Collapsed))
    }

    @Test
    fun changingTypeAndFold() {
        assertEquals("> [!TIP]- Title", Callouts.withType("> [!NOTE]- Title", CalloutType.Tip))
        assertEquals("> [!WARNING] Title", Callouts.withType("> [!NOTE]- Title", CalloutType.Warning))
        assertEquals("> [!NOTE]- Title", Callouts.withFold("> [!NOTE] Title", CalloutFold.Collapsed))
        assertEquals("> [!NOTE] Title", Callouts.withFold("> [!NOTE]+ Title", CalloutFold.None))
        assertEquals("> [!CAUTION] x", Callouts.withFold("> [!CAUTION] x", CalloutFold.Collapsed))
        assertNull(Callouts.withType("> plain", CalloutType.Tip))
        assertNull(Callouts.withFold("text", CalloutFold.Expanded))
    }

    @Test
    fun structureOfQuotesAndCallouts() {
        val texts = listOf(
            "intro", // 0
            "> [!NOTE]- Title", // 1: callout level 1
            "> body", // 2
            "> - item", // 3
            "> > [!TIP] Inner", // 4: callout level 2
            "> > inner body", // 5
            "> back in the note", // 6
            "> [!WARNING]", // 7: a new callout at level 1
            "> > quoted", // 8: plain quote level 2 inside the warning
            "outro", // 9
            "> plain", // 10: plain quote level 1
            "> > deeper", // 11
        )
        val structure = Containers.structure(texts)
        assertTrue(structure[0].isEmpty())
        val note = structure[1].single()
        assertEquals(Container(1, 1, 7, note.callout), note)
        assertEquals(CalloutType.Note, note.callout?.type)
        assertEquals(listOf(note), structure[3])
        val tip = structure[4][1]
        assertEquals(4, tip.start)
        assertEquals(6, tip.end)
        assertEquals(listOf(note, tip), structure[5])
        assertEquals(listOf(note), structure[6])
        val warning = structure[7].single()
        assertEquals(7 until 9, warning.start until warning.end)
        assertEquals(CalloutType.Warning, warning.callout?.type)
        val quoted = structure[8][1]
        assertNull(quoted.callout)
        assertEquals(listOf(warning, quoted), structure[8])
        assertTrue(structure[9].isEmpty())
        val plain = structure[10].single()
        assertNull(plain.callout)
        assertEquals(10 until 12, plain.start until plain.end)
        assertEquals(2, structure[11].size)
        assertEquals(6, Containers.all(structure).size)
    }

    @Test
    fun deepBlockOpensMissingLevelsAsQuotes() {
        val structure = Containers.structure(listOf("> > x"))
        assertEquals(2, structure[0].size)
        assertTrue(structure[0].none { it.isCallout })
    }

    @Test
    fun foldHidesTheBodyButNotTheHeader() {
        val texts = listOf("> [!NOTE]- Closed", "> body", "> > [!TIP] inner", "> > inner body", "after")
        val structure = Containers.structure(texts)
        val hidden = Containers.hidden(structure, Containers::defaultCollapsed)
        assertEquals(listOf(false, true, true, true, false), hidden.toList())
        // Expanding the outer one shows everything (the inner one is not collapsed).
        assertEquals(listOf(false, false, false, false, false), Containers.hidden(structure) { false }.toList())
        // Collapsing only the inner one hides its body.
        val onlyInner = Containers.hidden(structure) { it.level == 2 }
        assertEquals(listOf(false, false, false, true, false), onlyInner.toList())
    }

    @Test
    fun listNumberingRunsPerContainer() {
        val numbers = ListNumbering.displayNumbers(listOf("1. a", "> 1. b", "> 2. c", "2. d").map { BlockSyntax.of(it) })
        assertEquals(listOf(1, 1, 2, 2), numbers)
    }

    /** Types [typed] at [offset] of [before], then applies [Callouts.titleFix] as the editor does. */
    private fun typeIntoTitle(before: String, offset: Int, typed: String): String {
        val after = before.substring(0, offset) + typed + before.substring(offset)
        return Callouts.titleFix(before, after)?.applyTo(after) ?: after
    }

    @Test
    fun typingIntoAnEmptyTitleKeepsTheSeparator() {
        assertEquals("> [!NOTE] a", typeIntoTitle("> [!NOTE]", 9, "a"))
        assertEquals("> [!NOTE] abc", typeIntoTitle("> [!NOTE] a", 11, "bc"))
        assertEquals("> [!TIP]- Folded", typeIntoTitle("> [!TIP]-", 9, "Folded"), "the fold marker stays")
        assertEquals("> [!IMPORTANT]+ x", typeIntoTitle("> [!IMPORTANT]+", 15, "x"))
        assertEquals("> > [!WARNING] Nested", typeIntoTitle("> > [!WARNING]", 14, "Nested"))
        for (text in listOf("> [!NOTE] a", "> [!TIP]- Folded", "> > [!WARNING] Nested")) {
            val header = assertNotNull(Callouts.header(text), text)
            assertEquals(text, Callouts.headerText(BlockSyntax.of(text).containerDepth, header.type, header.fold, header.title(text)), "round trip")
        }
    }

    @Test
    fun anEmptiedTitleLeavesNoTrailingSpace() {
        val emptied = "> [!NOTE]- "
        val fix = assertNotNull(Callouts.titleFix("> [!NOTE]- x", emptied))
        assertEquals("> [!NOTE]-", fix.applyTo(emptied))
        assertEquals("> [!NOTE]-".length, fix.moved(emptied.length))
        // A space typed first is dropped; the next character brings it back.
        assertEquals("> [!NOTE]", typeIntoTitle("> [!NOTE]", 9, " "))
        assertEquals("> [!NOTE]  x", typeIntoTitle("> [!NOTE] x", 10, " "), "spaces inside a title stay")
    }

    @Test
    fun titleFixLeavesOtherEditsAlone() {
        assertNull(Callouts.titleFix("> [!NOTE]", "> [!NOTE]-"), "a typed fold marker is the Markdown shortcut")
        assertNull(Callouts.titleFix("> [!NOTE] a", "> [!NOTE] ab"))
        assertNull(Callouts.titleFix("> text", "> textx"), "not a header")
        assertNull(Callouts.titleFix("> [!NOTE]", "> [!NOTE]"), "nothing changed")
        assertNull(Callouts.titleFix("> [!NOTE]", "x"), "the marker itself was replaced")
        assertNull(Callouts.titleFix("> [!NOTE] ", "> [!NOTE] "), "a stored trailing space is left until edited")
        val moved = assertNotNull(Callouts.titleFix("> [!NOTE]", "> [!NOTE]ab"))
        assertEquals(12, moved.moved(11), "the caret after the typed text moves past the space")
        assertEquals(9, moved.moved(9))
    }
}
