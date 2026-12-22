package io.hiki.core.find

import io.hiki.core.embeds.EMBED_INFO_STRING
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.TextRange
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The matching model and replacement writing of docs/ui-find-replace.md §3, §5, §6. */
class FindEngineTest {
    private val pageId = PageId("00000000-0000-7000-8000-0000000000a1")
    private val linkedPage = PageId("00000000-0000-7000-8000-0000000000b2")
    private val context = FindContext(pageTitle = { id -> if (id == linkedPage) "Release plan" else null })

    private fun blocks(vararg texts: String): List<Block> = texts.mapIndexed { index, text ->
        Block(BlockId("00000000-0000-7000-8000-0000000001" + index.toString().padStart(2, '0')), pageId, FractionalIndex("a$index"), text)
    }

    private fun request(texts: List<String>, query: FindQuery, title: String? = null, scope: FindScope = FindScope.Default, readOnly: Boolean = false, findContext: FindContext = context) =
        FindRequest(FindPage(title, blocks(*texts.toTypedArray()), readOnly), query, scope, findContext)

    private fun find(texts: List<String>, query: FindQuery, title: String? = null, scope: FindScope = FindScope.Default, findContext: FindContext = context): List<FindMatch> {
        val units = FindUnits.of(FindPage(title, blocks(*texts.toTypedArray())), scope, findContext)
        return assertIs<FindResult.Found>(FindMatcher.find(units, query)).matches
    }

    private fun replaceAll(texts: List<String>, query: FindQuery, replacement: String, title: String? = null, scope: FindScope = FindScope.Default): FindReplacePlan =
        assertNotNull(FindReplacePlanner.replaceAll(request(texts, query, title, scope), replacement))

    /** The single changed block's new text. */
    private fun replacedText(text: String, query: FindQuery, replacement: String): String =
        replaceAll(listOf(text), query, replacement).blockTexts.values.single()

    // region Matching

    @Test
    fun matchesTheDisplayTextNotTheMarkdown() {
        assertEquals(1, find(listOf("**release** notes"), FindQuery("release notes")).size)
        assertEquals(0, find(listOf("# Heading"), FindQuery("#")).size)
        assertEquals(0, find(listOf("**bold**"), FindQuery("*")).size)
        assertEquals(1, find(listOf("- [ ] task"), FindQuery("task")).size)
    }

    @Test
    fun matchCaseAndWholeWord() {
        val texts = listOf("Release release RELEASE released")
        assertEquals(4, find(texts, FindQuery("release")).size)
        assertEquals(2, find(texts, FindQuery("release", matchCase = true)).size)
        assertEquals(3, find(texts, FindQuery("release", wholeWord = true)).size)
        // `_` and `'` join letters into one word (the editor's word rule).
        assertEquals(0, find(listOf("snake_case don't"), FindQuery("case", wholeWord = true)).size)
        assertEquals(0, find(listOf("snake_case don't"), FindQuery("don", wholeWord = true)).size)
        // Checked on the match in regex mode too.
        assertEquals(2, find(listOf("cat catalog"), FindQuery("cat\\w*", regex = true, wholeWord = true)).size)
        assertEquals(0, find(listOf("cat catalog"), FindQuery("ca", regex = true, wholeWord = true)).size)
    }

    @Test
    fun matchesNeverCrossBlocks() {
        assertEquals(0, find(listOf("one", "two"), FindQuery("one\ntwo")).size)
        assertEquals(0, find(listOf("end of one", "two"), FindQuery("one two")).size)
    }

    @Test
    fun invalidRegexIsAResultNotAnError() {
        val units = FindUnits.of(FindPage(null, blocks("text")), FindScope.Default, context)
        val result = assertIs<FindResult.InvalidPattern>(FindMatcher.find(units, FindQuery("(abc", regex = true)))
        assertTrue(result.message.isNotBlank())
        assertTrue("(abc" !in result.message)
        assertIs<FindResult.Empty>(FindMatcher.find(units, FindQuery("")))
    }

    @Test
    fun orderIsTitleThenBlocksThenOffset() {
        val matches = find(listOf("a x", "x b x"), FindQuery("x"), title = "x title")
        assertEquals(listOf(FindUnitKey.Title, FindUnitKey.Block(blocks("", "")[0].id), FindUnitKey.Block(blocks("", "")[1].id), FindUnitKey.Block(blocks("", "")[1].id)), matches.map { it.key })
        assertEquals(listOf(0, 2, 0, 4), matches.map { it.range.start })
    }

    @Test
    fun pageLinksAreFoundByTheirTitleButNotReplaceable() {
        val link = InlineParser.pageLink("Old title", linkedPage)
        val matches = find(listOf("See $link now"), FindQuery("Release plan"))
        assertEquals(NotReplaceableReason.PageLink, matches.single().notReplaceable)
        assertEquals(0, find(listOf("See $link now"), FindQuery("hiki:page")).size)
        assertEquals(0, find(listOf("See $link now"), FindQuery("Release"), scope = FindScope(linkText = false)).size)
        val plan = replaceAll(listOf("Release notes, $link"), FindQuery("Release"), "Launch")
        assertEquals(1, plan.replaced)
        assertEquals(1, plan.skipped)
        assertEquals("Launch notes, $link", plan.blockTexts.values.single())
    }

    @Test
    fun webLinksReadAsTheirText() {
        val withLinks = FindContext(pageTitle = { null }, webLinks = { display, _ ->
            val start = display.indexOf("[docs]")
            if (start < 0) emptyList() else listOf(FindWebLink(TextRange(start, display.indexOf(')', start) + 1), TextRange(start + 1, start + 5), "docs"))
        })
        val text = "Read the [docs](https://example.com) first"
        assertEquals(0, find(listOf(text), FindQuery("example"), findContext = withLinks).size)
        val inside = find(listOf(text), FindQuery("docs"), findContext = withLinks).single()
        assertTrue(inside.replaceable)
        assertEquals(NotReplaceableReason.LinkEdge, find(listOf(text), FindQuery("the docs"), findContext = withLinks).single().notReplaceable)
        val plan = FindReplacePlanner.replaceAll(FindRequest(FindPage(null, blocks(text)), FindQuery("docs"), context = withLinks), "guide")
        assertEquals("Read the [guide](https://example.com) first", plan?.blockTexts?.values?.single())
    }

    @Test
    fun chipsAreFoundByTheirLabelAndNotReplaceable() {
        val withValues = FindContext(pageTitle = { null }, formulaLabel = { code -> if (code.trim() == "1 + 1") "2" else null })
        val matches = find(listOf("Total {= 1 + 1 } items"), FindQuery("2"), findContext = withValues)
        assertEquals(NotReplaceableReason.Chip, matches.single().notReplaceable)
        // The formula's code is never searched.
        assertEquals(0, find(listOf("Total {= 1 + 1 } items"), FindQuery("1 + 1"), findContext = withValues).size)
    }

    @Test
    fun mathIsSearchedInItsLatexOnly() {
        val text = "Let \$\\alpha + 1\$ cost"
        assertEquals(1, find(listOf(text), FindQuery("alpha")).size)
        // A delimiter is never part of a match, and a match never runs from LaTeX into the text around it (§3.1).
        assertEquals(0, find(listOf(text), FindQuery("$")).size)
        assertEquals(0, find(listOf(text), FindQuery("1 cost")).size)
        assertEquals(0, find(listOf(text), FindQuery("Let \\alpha")).size)
        assertEquals(1, find(listOf("$$\n\\alpha^2\n$$"), FindQuery("alpha")).size)
        assertEquals(0, find(listOf(text, "$$\n\\alpha\n$$"), FindQuery("alpha"), scope = FindScope(math = false)).size)
        // Regex runs see a formula as its own text: `^` and `$` at its edges.
        assertEquals(listOf("\\alpha + 1"), find(listOf(text), FindQuery("^.*$", regex = true)).map { it.value }.filter { it.startsWith("\\") })
    }

    @Test
    fun scopeFlagsLimitWhatIsSearched() {
        val texts = listOf(
            "plain x",
            "```kotlin\nval x = 1\n```",
            "| a | b |\n| --- | --- |\n| x | y |",
            "> [!NOTE] x title",
            "> x in callout",
            "![x caption](https://example.com/x.png)",
        )
        assertEquals(6, find(texts, FindQuery("x", wholeWord = true)).size)
        assertEquals(5, find(texts, FindQuery("x", wholeWord = true), scope = FindScope(codeBlocks = false)).size)
        assertEquals(5, find(texts, FindQuery("x", wholeWord = true), scope = FindScope(tableCells = false)).size)
        assertEquals(4, find(texts, FindQuery("x", wholeWord = true), scope = FindScope(callouts = false)).size)
        assertEquals(5, find(texts, FindQuery("x", wholeWord = true), scope = FindScope(imageCaptions = false)).size)
        // The fences and the language are never searched.
        assertEquals(0, find(texts, FindQuery("kotlin")).size)
        assertEquals(0, find(texts, FindQuery("NOTE")).size)
    }

    @Test
    fun scopeRoundTripsThroughItsSettingValue() {
        val changed = FindScope(codeBlocks = false, embeddedBlocks = true)
        assertEquals(changed, FindScope.decode(changed.encode()))
        assertEquals(FindScope.Default, FindScope.decode(null))
        assertTrue(FindScope.Default.isDefault)
    }

    @Test
    fun embeddedBlocksAreFoundOnlyWhenOnAndReplacedAtTheirSource() {
        val sourcePage = PageId("00000000-0000-7000-8000-0000000000c3")
        val source = Block(BlockId("00000000-0000-7000-8000-0000000009a1"), sourcePage, FractionalIndex("a0"), "embedded x", textVersion = 4)
        val embedText = "```$EMBED_INFO_STRING\nsource\n```"
        val withEmbeds = FindContext(pageTitle = { null }, embedded = { FindEmbeddedBlocks(sourcePage, listOf(source), editable = true) })
        assertEquals(0, find(listOf(embedText), FindQuery("embedded"), findContext = withEmbeds).size)
        val found = find(listOf(embedText), FindQuery("embedded"), scope = FindScope(embeddedBlocks = true), findContext = withEmbeds).single()
        assertTrue(found.replaceable)
        val viewOnly = FindContext(pageTitle = { null }, embedded = { FindEmbeddedBlocks(sourcePage, listOf(source), editable = false) })
        assertEquals(NotReplaceableReason.ReadOnly, find(listOf(embedText), FindQuery("embedded"), scope = FindScope(embeddedBlocks = true), findContext = viewOnly).single().notReplaceable)
        // Q19 (approved): the source page's block is edited, counted per page.
        val plan = FindReplacePlanner.replaceAll(
            FindRequest(FindPage(null, blocks(embedText)), FindQuery("embedded"), FindScope(embeddedBlocks = true), withEmbeds),
            "shown",
        )
        assertEquals(listOf(EmbeddedBlockEdit(sourcePage, source.id, "shown x", 4)), plan?.embeddedEdits)
        assertEquals(mapOf(sourcePage to 1), plan?.replacedInOtherPages)
        assertTrue(plan?.blockTexts?.isEmpty() == true)
    }

    @Test
    fun readOnlyPagesFindButNeverReplace() {
        val plan = assertNotNull(FindReplacePlanner.replaceAll(request(listOf("x"), FindQuery("x"), readOnly = true), "y"))
        assertTrue(plan.isEmpty)
        assertEquals(1, plan.skipped)
    }

    // endregion

    // region Replacing (§6.1)

    @Test
    fun formattingAroundAMatchSurvives() {
        assertEquals("**launch** notes", replacedText("**release** notes", FindQuery("release"), "launch"))
        assertEquals("the **big** cat", replacedText("the **big** dog", FindQuery("dog"), "cat"))
    }

    @Test
    fun acrossRunsTheReplacementTakesTheFirstCharactersFormatting() {
        assertEquals("**baz**", replacedText("**foo** bar", FindQuery("foo bar"), "baz"))
        assertEquals("baz", replacedText("foo **bar**", FindQuery("foo bar"), "baz"))
        assertEquals("a **fobaz** end", replacedText("a **foo** bar end", FindQuery("o bar"), "baz"))
        assertEquals("baz*qux*", replacedText("foo *bar qux*", FindQuery("foo bar "), "baz"))
        // Deleting a whole run removes its markers.
        assertEquals(" tail", replacedText("**gone** tail", FindQuery("gone"), ""))
    }

    @Test
    fun replacementsAreEscapedToReadAsTyped() {
        assertEquals("a \\*\\*b\\*\\* c", replacedText("a x c", FindQuery("x"), "**b**"))
        assertEquals("\\# not a heading", replacedText("title not a heading", FindQuery("title"), "#"))
        assertEquals("cost \\$5", replacedText("cost x", FindQuery("x"), "$5"))
        // Inside inline code nothing is escaped.
        assertEquals("run `a*b` now", replacedText("run `x` now", FindQuery("x"), "a*b"))
        // An escaped first character takes its backslash with it.
        assertEquals("plain", replacedText("\\*star", FindQuery("*star"), "plain"))
    }

    @Test
    fun mathReplacementsStayInTheLatex() {
        assertEquals("Let \$\\beta + 1\$ cost", replacedText("Let \$\\alpha + 1\$ cost", FindQuery("alpha"), "beta"))
        // A `$` can't end the formula.
        assertEquals("\$a\\\$b\$", replacedText("\$x\$", FindQuery("x"), "a\$b"))
        assertEquals("$$\n\\beta\n\\gamma\n$$", replacedText("$$\n\\alpha\n$$", FindQuery("\\\\alpha", regex = true), "\\\\beta\\n\\\\gamma"))
        assertEquals("\$a/b\$", replacedText("\$\\frac{a}{b}\$", FindQuery("\\\\frac\\{(\\w+)\\}\\{(\\w+)\\}", regex = true), "$1/$2"))
    }

    @Test
    fun lineBreaksOnlyWhereTheBlockHasLines() {
        assertEquals("a b", replacedText("a-b", FindQuery("-", regex = true), "\\n"))
        assertEquals("```\nx\ny\n```", replacedText("```\nx-y\n```", FindQuery("-", regex = true), "\\n"))
        assertEquals("> a\nb", replacedText("> a-b", FindQuery("-", regex = true), "\\n"))
    }

    @Test
    fun tableCellsAreWrittenThroughTheTable() {
        val table = "| a | b |\n| --- | --- |\n| old | **old** |"
        val written = replacedText(table, FindQuery("old"), "new|x")
        assertEquals(listOf(listOf("a", "b"), listOf("new|x", "**new|x**")), io.hiki.core.markdown.TableMarkdown.parse(written)?.rows)
    }

    @Test
    fun titleAndCaptionAreReplacedAsPlainText() {
        val plan = replaceAll(listOf("![old picture](https://example.com/p.png)"), FindQuery("old"), "new*", title = "old title")
        assertEquals("new* title", plan.title)
        assertEquals("![new* picture](https://example.com/p.png)", plan.blockTexts.values.single())
    }

    @Test
    fun replaceAllCoversEveryMatchInOnePlan() {
        val plan = replaceAll(listOf("x x", "no", "x"), FindQuery("x"), "y")
        assertEquals(3, plan.replaced)
        assertEquals(listOf("y y", "y"), plan.blockTexts.values.toList())
    }

    @Test
    fun replaceOneTargetsTheMatchAsItIsNow() {
        val texts = listOf("x and x")
        val second = find(texts, FindQuery("x"))[1]
        val plan = assertNotNull(FindReplacePlanner.replaceOne(request(texts, FindQuery("x")), second.key, second.range, "y"))
        assertEquals("x and y", plan.blockTexts.values.single())
        assertEquals(1, plan.replaced)
        // The text changed under the user: that match is gone, nothing is replaced blindly.
        assertNull(FindReplacePlanner.replaceOne(request(listOf("x and"), FindQuery("x")), second.key, second.range, "y"))
    }

    // endregion

    // region Replacement syntax (§5.4)

    private fun expand(template: String, groups: List<String?>, named: Map<String, String?> = emptyMap()) =
        ReplacementExpander.expand(template, FindMatch(0, FindUnitKey.Title, TextRange(0, 1), groups, named, null), regex = true)

    @Test
    fun replacementSyntax() {
        val groups = listOf("ab", "a", "b")
        assertEquals("b-a", expand("$2-$1", groups))
        assertEquals("[ab][ab]", expand("[$0][$&]", groups))
        assertEquals("$1", expand("$$1", groups))
        assertEquals("a2", expand("$12", groups))
        assertEquals("$7", expand("$7", groups))
        assertEquals("X", expand("\${word}", groups, mapOf("word" to "X")))
        assertEquals("a\nb\tc\\d\\q", expand("a\\nb\\tc\\\\d\\q", groups))
        assertEquals("", expand("$1", listOf("x", null)))
        assertEquals("$1", ReplacementExpander.expand("$1", FindMatch(0, FindUnitKey.Title, TextRange(0, 1), listOf("x", "y"), emptyMap(), null), regex = false))
    }

    @Test
    fun namedGroupsComeFromThePattern() {
        assertEquals(listOf("user", "host"), FindPattern.namedGroupsOf("(?<user>\\w+)@(?<host>\\w+)(?<=x)(?<!y)[(?<no>)]"))
        val match = find(listOf("mail jan@hiki"), FindQuery("(?<user>\\w+)@(?<host>\\w+)", regex = true)).single()
        assertEquals("hiki at jan", ReplacementExpander.expand("\${host} at \${user}", match, regex = true))
    }

    // endregion
}
