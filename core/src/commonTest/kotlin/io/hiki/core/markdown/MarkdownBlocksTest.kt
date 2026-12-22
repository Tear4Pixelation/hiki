package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals

/** Markdown ⇄ block texts for quotes and callouts (docs/callouts.md §4). */
class MarkdownBlocksTest {
    /** [markdown] splits into [blocks], and the blocks join back to exactly [markdown]. */
    private fun assertRoundTrip(markdown: String, blocks: List<String>) {
        assertEquals(blocks, MarkdownBlocks.split(markdown), "split")
        assertEquals(markdown, MarkdownBlocks.join(blocks), "join")
        assertEquals(blocks, MarkdownBlocks.split(MarkdownBlocks.join(blocks)), "split(join)")
    }

    @Test
    fun githubAlerts() {
        // GitHub's documentation example: five alerts, a blank line apart.
        val markdown = """
            > [!NOTE]
            > Useful information that users should know, even when skimming content.

            > [!TIP]
            > Helpful advice for doing things better or more easily.

            > [!IMPORTANT]
            > Key information users need to know to achieve their goal.

            > [!WARNING]
            > Urgent info that needs immediate user attention to avoid problems.

            > [!CAUTION]
            > Advises about risks or negative outcomes of certain actions.
        """.trimIndent()
        assertRoundTrip(
            markdown,
            listOf(
                "> [!NOTE]", "> Useful information that users should know, even when skimming content.",
                "> [!TIP]", "> Helpful advice for doing things better or more easily.",
                "> [!IMPORTANT]", "> Key information users need to know to achieve their goal.",
                "> [!WARNING]", "> Urgent info that needs immediate user attention to avoid problems.",
                "> [!CAUTION]", "> Advises about risks or negative outcomes of certain actions.",
            ),
        )
    }

    @Test
    fun adjacentCalloutsWithoutBlankLineStillSplitOnJoin() {
        // Joined, a header always starts a new blockquote.
        val blocks = listOf("> [!NOTE]", "> a", "> [!TIP]", "> b")
        assertEquals("> [!NOTE]\n> a\n\n> [!TIP]\n> b", MarkdownBlocks.join(blocks))
    }

    @Test
    fun obsidianTitlesAndFolding() {
        val markdown = """
            > [!tip]- Collapsed by default
            > Hidden until opened.

            > [!note]+ Open but foldable
            > Shown.
        """.trimIndent()
        val blocks = listOf("> [!TIP]- Collapsed by default", "> Hidden until opened.", "> [!NOTE]+ Open but foldable", "> Shown.")
        assertEquals(blocks, MarkdownBlocks.split(markdown))
        // Written back uppercase.
        assertEquals(markdown.replace("[!tip]", "[!TIP]").replace("[!note]", "[!NOTE]"), MarkdownBlocks.join(blocks))
    }

    @Test
    fun warningFoldMarkerIsDropped() {
        assertEquals(listOf("> [!WARNING] Careful", "> Body"), MarkdownBlocks.split("> [!warning]- Careful\n> Body"))
        assertEquals("> [!CAUTION] x\n> y", MarkdownBlocks.join(listOf("> [!CAUTION]+ x", "> y")))
    }

    @Test
    fun nestedListsAndCodeInsideACallout() {
        val markdown = """
            > [!IMPORTANT] Steps
            > Do this:
            >
            > - first
            >   - nested
            > - [x] done
            > 1. one
            > 2. two
            >
            > ```kotlin
            > fun main() {
            >
            >     println("hi")
            > }
            > ```
            >
            > $$
            > x^2
            > $$
        """.trimIndent()
        assertRoundTrip(
            markdown,
            listOf(
                "> [!IMPORTANT] Steps",
                "> Do this:",
                "> - first",
                ">   - nested",
                "> - [x] done",
                "> 1. one",
                "> 2. two",
                "> ```kotlin\nfun main() {\n\n    println(\"hi\")\n}\n```",
                "> $$\nx^2\n$$",
            ),
        )
    }

    @Test
    fun nestedCallouts() {
        val markdown = """
            > [!NOTE] Outer
            > Outer text.
            >
            > > [!WARNING] Inner
            > > Inner text.
            > >
            > > > A quote in the warning.
            >
            > Outer again.
        """.trimIndent()
        assertRoundTrip(
            markdown,
            listOf("> [!NOTE] Outer", "> Outer text.", "> > [!WARNING] Inner", "> > Inner text.", "> > > A quote in the warning.", "> Outer again."),
        )
    }

    @Test
    fun siblingNestedCalloutsGetTheirOwnBlockquotes() {
        val markdown = "> [!NOTE]\n> > [!TIP]\n> > a\n>\n> > [!CAUTION]\n> > b"
        assertRoundTrip(markdown, listOf("> [!NOTE]", "> > [!TIP]", "> > a", "> > [!CAUTION]", "> > b"))
    }

    @Test
    fun plainQuotesWithSeveralParagraphs() {
        assertRoundTrip("> one\n> line two\n>\n> second paragraph", listOf("> one\nline two", "> second paragraph"))
        assertRoundTrip("> # Heading\n>\n> ---\n>\n> text", listOf("> # Heading", "> ---", "> text"))
    }

    @Test
    fun quotesAroundTopLevelBlocks() {
        assertRoundTrip(
            "Intro\n\n> quoted\n\n- item\n- item two\n\n> again",
            listOf("Intro", "> quoted", "- item", "- item two", "> again"),
        )
    }

    @Test
    fun separateQuotesMergeWhenJoined() {
        // Two quotes a blank line apart are two blocks at depth 1, which join as one quote (docs/callouts.md §2.2).
        assertEquals(listOf("> a", "> b"), MarkdownBlocks.split("> a\n\n> b"))
        assertEquals("> a\n>\n> b", MarkdownBlocks.join(listOf("> a", "> b")))
        // An empty paragraph between them keeps them apart.
        assertEquals("> a\n\n> b", MarkdownBlocks.join(listOf("> a", "", "> b")))
    }

    @Test
    fun lazyContinuation() {
        assertEquals(listOf("> first\nlazy line"), MarkdownBlocks.split("> first\nlazy line"))
        assertEquals(listOf("> > deep\nlazy"), MarkdownBlocks.split(">> deep\nlazy"))
        // Not after a heading or inside a fence, and not for a line that starts a block of its own.
        assertEquals(listOf("> # Title", "text"), MarkdownBlocks.split("> # Title\ntext"))
        assertEquals(listOf("> a", "- item"), MarkdownBlocks.split("> a\n- item"))
        assertEquals(listOf("> ```\ncode", "after"), MarkdownBlocks.split("> ```\n> code\nafter"))
    }

    @Test
    fun relaxedQuoteSyntax() {
        assertEquals(listOf("> a", "> > b"), MarkdownBlocks.split(">a\n>\n>> b"))
        assertEquals(listOf("> a"), MarkdownBlocks.split("   > a"))
        assertEquals(listOf("    > code-like"), MarkdownBlocks.split("    > code-like"))
    }

    @Test
    fun invalidMarkersFallBackToAPlainQuote() {
        assertRoundTrip("> [!SOMETHING] Not a type\n> text", listOf("> [!SOMETHING] Not a type\ntext"))
        assertRoundTrip("> [!NOTE]Glued\n> text", listOf("> [!NOTE]Glued\ntext"))
        // A marker that is not on the quote's first line is text.
        assertEquals(listOf("> intro\n[!NOTE] later"), MarkdownBlocks.split("> intro\n> [!NOTE] later"))
    }

    @Test
    fun headerWithoutBodyAndBodyOnlyCallouts() {
        assertRoundTrip("> [!NOTE] Just a title", listOf("> [!NOTE] Just a title"))
        assertRoundTrip("Text\n\n> [!TIP]\n\nMore", listOf("Text", "> [!TIP]", "More"))
    }

    @Test
    fun fencesAtTopLevelKeepQuoteLines() {
        assertEquals(listOf("```\n> not a quote\n```"), MarkdownBlocks.split("```\n> not a quote\n```"))
    }

    @Test
    fun joinOptions() {
        val blocks = listOf("- a", "- b", "> - c", "> - d")
        assertEquals("- a\n- b\n\n> - c\n> - d", MarkdownBlocks.join(blocks))
        assertEquals("- a\n\n- b\n\n> - c\n>\n> - d", MarkdownBlocks.join(blocks, tightLists = false))
        val withMarkers = MarkdownBlocks.join(listOf("a", "> b"), tightLists = false, lineBefore = { index -> "<!-- $index -->" })
        assertEquals("<!-- 0 -->\na\n\n> <!-- 1 -->\n> b", withMarkers)
        assertEquals("a\n\n\n\n> b", MarkdownBlocks.join(listOf("a", "", "> b"), skipBlank = false))
        assertEquals("a\n\nb", MarkdownBlocks.join(listOf("a", "> ", "b")))
    }

    @Test
    fun topLevelSplittingIsUnchanged() {
        assertEquals(
            listOf("# Title", "para\nline", "- a", "- b", "```\nx\n\ny\n```", "| a |\n| --- |", "after"),
            MarkdownBlocks.split("# Title\npara\nline\n- a\n- b\n```\nx\n\ny\n```\n| a |\n| --- |\nafter"),
        )
    }

    /** Security review F2: `>` nesting stops at [BlockSyntax.MAX_CONTAINER_DEPTH]; deeper `>` stays text, no stack overflow. */
    @Test
    fun deepQuoteNestingIsCapped() {
        val blocks = MarkdownBlocks.split(">".repeat(100_000) + "x")
        assertEquals(1, blocks.size)
        val prefix = BlockSyntax.CONTAINER_MARKER.repeat(BlockSyntax.MAX_CONTAINER_DEPTH)
        assertEquals(prefix + ">".repeat(100_000 - BlockSyntax.MAX_CONTAINER_DEPTH) + "x", blocks.single())
        assertEquals(listOf("> > x"), MarkdownBlocks.split("> > x"))
    }
}
