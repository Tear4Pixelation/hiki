package io.hiki.app.spelling

import io.hiki.core.markdown.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CheckableTextTest {
    private val pageId = "0190d3a0-0000-7000-8000-000000000001"

    private fun plain(raw: String, kind: SpellTextKind = SpellTextKind.Block) = CheckableText.of(raw, kind).text

    /** The raw text under the first [word] of the plain text. */
    private fun rawOf(raw: String, word: String): String? {
        val checkable = CheckableText.of(raw)
        val start = checkable.text.indexOf(word)
        check(start >= 0) { "\"$word\" is not in \"${checkable.text}\"" }
        return checkable.rawRangeOf(start, start + word.length)?.let { raw.substring(it.start, it.end) }
    }

    @Test
    fun formattingMarkersVanishInsideAWord() {
        assertEquals("wichtig", plain("**wich**tig"))
        assertEquals("wich**tig", rawOf("**wich**tig", "wichtig"))
        assertEquals("a bold and more b", plain("a ***bold** and ~~more~~* b"))
        assertEquals("more", rawOf("a ***bold** and ~~more~~* b", "more"))
    }

    @Test
    fun blockSyntaxIsNotPartOfTheText() {
        assertEquals("Title", plain("## Title"))
        assertEquals("done", plain("  - [x] done"))
        assertEquals("Quote more", plain("> Quote\nmore"))
        assertEquals("Heads up", plain("> [!NOTE] Heads up"))
    }

    @Test
    fun blocksWithoutProseAreEmpty() {
        for (raw in listOf("```kotlin\nval wrng = 1\n```", "$$\nx^2\n$$", "---", "| a |\n| --- |\n| wrng |", "![wrng](hiki:file/abc)", "")) {
            assertEquals("", plain(raw), raw)
        }
    }

    @Test
    fun whatIsNotProseBecomesANoun() {
        val replaced = listOf(
            "`code`", "\$x^2\$", "{= 1 + 2 }", "https://example.com/a_b_c", "www.example.com", "ftp://host/file", "example.com/path",
            "jan.doe+x@mail.example.org", "#tag/sub", "@name", "[[Some page]]", "![alt](https://example.com/a.png)",
            "[Title](hiki:page/$pageId)", "[@Jan](hiki:user/$pageId)", "[tomorrow](hiki:date/2026-12-25)",
        )
        for (part in replaced) assertEquals("See Dummy0 now.", plain("See $part now."), part)
        assertEquals("Dummy0 and Dummy1", plain("`one` and `two`"))
        assertEquals("See  now.", CheckableText.of("See `x` now.").proseText.replace("      ", ""))
    }

    @Test
    fun ordinaryDotsAndSignsStay() {
        for (raw in listOf("z.B. so", "Ende.Neuer Satz", "a # b", "5 @ 3", "and/or", "C# is")) assertEquals(raw, plain(raw))
    }

    @Test
    fun aLinksLabelIsCheckedButNotItsTarget() {
        val raw = "a [wrng label](https://example.com/wrng) b"
        assertEquals("a wrng label b", plain(raw))
        assertEquals("wrng", rawOf(raw, "wrng"))
        assertNull(rawOf(raw, "label b"), "over the link's edge")
        assertNull(rawOf(raw, "a wrng"))
        assertEquals("a my words b", plain("a [my words](hiki:page/$pageId \"custom\") b"))
        assertEquals("write me", plain("[write me](mailto:a@b.example)"))
    }

    @Test
    fun matchesOnReplacedPartsAreDropped() {
        val checkable = CheckableText.of("the `code`-word here")
        assertEquals("the Dummy0-word here", checkable.text)
        assertNull(checkable.rawRangeOf(4, 10))
        assertNull(checkable.rawRangeOf(0, 5))
        assertNull(checkable.rawRangeOf(10, 15), "directly attached")
        assertEquals(TextRange(16, 20), checkable.rawRangeOf(16, 20))
    }

    @Test
    fun invalidRangesHaveNoRawRange() {
        val checkable = CheckableText.of("word")
        assertNull(checkable.rawRangeOf(2, 2))
        assertNull(checkable.rawRangeOf(-1, 2))
        assertNull(checkable.rawRangeOf(0, 5))
    }

    @Test
    fun emojiKeepTheOffsets() {
        val raw = "👩‍💻 *wrng* 🎉 wrng"
        val checkable = CheckableText.of(raw)
        assertEquals("👩‍💻 wrng 🎉 wrng", checkable.text)
        val last = checkable.text.lastIndexOf("wrng")
        assertEquals(TextRange(raw.lastIndexOf("wrng"), raw.length), checkable.rawRangeOf(last, last + 4))
        assertNull(checkable.rawRangeOf(1, 5), "cuts a surrogate pair")
        assertNull(checkable.rawRangeOf(0, 2), "cuts a joined emoji")
    }

    @Test
    fun decomposedLettersAreComposedAndMappedWhole() {
        val raw = "**scho\u0308n** e\u0323x"
        val checkable = CheckableText.of(raw)
        assertEquals("schön e\u0323x", checkable.text)
        assertEquals("scho\u0308n", rawOf(raw, "schön"))
        assertNull(checkable.rawRangeOf(6, 7), "cuts a letter from its mark")
    }

    @Test
    fun escapesAndInvisibleCharactersVanish() {
        assertEquals("a*b [x] c", plain("a\\*b \\[x\\] c"))
        assertEquals("Wörterbuch", plain("Wörter\u00ADbuch"))
        assertEquals("Wörter\u00ADbuch", rawOf("Wörter\u00ADbuch", "Wörterbuch"))
    }

    @Test
    fun titlesAreLiteralAndCellsHaveLines() {
        assertEquals("# **a**", plain("# **a**", SpellTextKind.Plain))
        val cell = CheckableText.of("**one**\ntwo", SpellTextKind.Cell)
        assertEquals("one two", cell.text)
        assertEquals(TextRange(8, 11), cell.rawRangeOf(4, 7))
    }

    // region Issues

    private fun issues(raw: String, word: String, kind: SpellIssueKind = SpellIssueKind.Spelling): List<PageSpellIssue> {
        val checkable = CheckableText.of(raw)
        val start = checkable.text.indexOf(word)
        return checkable.toPageIssues(listOf(SpellIssue(start, start + word.length, kind, "RULE", "", listOf("x"))), "de")
    }

    @Test
    fun wordsWithDigitsAndAllCapsAreNotMisspelled() {
        for (word in listOf("ab1", "HTTPX", "ÄÖ")) assertEquals(emptyList(), issues("some $word here", word), word)
        assertEquals(emptyList(), issues("some ab1 here", "ab"), "only a part was reported")
        assertEquals(1, issues("some HTMLs here", "HTMLs").size)
        assertEquals(1, issues("some ab1 here", "ab1", SpellIssueKind.Grammar).size, "only spelling")
    }

    @Test
    fun grammarNextToAReplacedPartIsDropped() {
        assertEquals(emptyList(), issues("It is a `foo` now", "a", SpellIssueKind.Grammar))
        assertEquals(1, issues("wrng `foo` now", "wrng").size)
    }

    @Test
    fun anIssueKnowsWhetherItStartsASentence() {
        assertEquals(listOf(true, false, true), listOf("Hiki is", "a Hiki", "End. \"Hiki").map { issues(it, "Hiki").single().startsSentence })
    }

    // endregion

    // region Corrections

    private fun corrected(raw: String, word: String, replacement: String, kind: SpellTextKind = SpellTextKind.Block): String {
        val checkable = CheckableText.of(raw, kind)
        val start = checkable.text.indexOf(word)
        val range = assertNotNull(checkable.rawRangeOf(start, start + word.length))
        val edit = assertNotNull(SpellCorrection.edit(raw, range.start, range.end, replacement, kind))
        val result = edit.applyTo(raw)
        assertEquals(checkable.text.replaceRange(start, start + word.length, replacement), CheckableText.of(result, kind).text)
        return result
    }

    @Test
    fun correctionsKeepTheFormatting() {
        assertEquals("**wich**tig", corrected("**wcih**tig", "wcihtig", "wichtig"))
        assertEquals("so *wrong* it", corrected("so *wrng* it", "wrng", "wrong"))
        assertEquals("a [wrong](https://example.com) b", corrected("a [wrng](https://example.com) b", "wrng", "wrong"))
        assertEquals("abc**d**", corrected("abx**d**", "abxd", "abcd"))
        assertEquals("ab", corrected("a**x**b", "axb", "ab"), "no empty run is left")
        assertEquals("schön", corrected("scho\u0308nn", "schönn", "schön").let(::composedText))
        assertEquals("one\n**wrong**", corrected("one\n**wrng**", "wrng", "wrong", SpellTextKind.Cell))
    }

    @Test
    fun correctionsReadAsTyped() {
        assertEquals("a snake\\_case b", corrected("a snakecase b", "snakecase", "snake_case"))
        assertEquals("\\- so", corrected("x so", "x", "-"))
        assertEquals("\\*wrong", corrected("\\*wrng", "wrng", "wrong"))
        assertEquals("a_b", corrected("ab", "ab", "a_b", SpellTextKind.Plain))
        assertEquals("the end", corrected("the the end", "the the", "the"))
    }

    @Test
    fun theCaretGoesAfterTheCorrectedWord() {
        val edit = assertNotNull(SpellCorrection.edit("so wrng it", 3, 7, "wrong"))
        assertEquals(8, edit.caret)
        assertNull(SpellCorrection.edit("so wrng it", 3, 7, "wrng"))
    }

    // endregion

    @Test
    fun issuesMoveWithAnEdit() {
        val issue = issues("so wrng it", "wrng")
        fun moved(after: String) = issue.movedBy("so wrng it", after).map { after.substring(it.start, it.end) to it.start }
        assertEquals(listOf("wrng" to 7), moved("And so wrng it"))
        assertEquals(listOf("wrng" to 3), moved("so wrng it goes"))
        assertEquals(listOf("wrng" to 5), moved("so **wrng** it"), "two changes around it")
        assertEquals(emptyList(), moved("so wrong it"))
        assertEquals(emptyList(), moved("so wrngs it"), "another letter at its end")
        assertEquals(listOf("wrng" to 3), moved("so wrng, it"))
    }
}
