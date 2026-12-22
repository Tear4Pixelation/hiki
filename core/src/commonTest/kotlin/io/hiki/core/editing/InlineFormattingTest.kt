package io.hiki.core.editing

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InlineFormattingTest {
    /** Parses `[` and `]` (or a single `|`) as selection markers. */
    private fun state(marked: String): TextWithSelection {
        val cursor = marked.indexOf('|')
        if (cursor >= 0) return TextWithSelection(marked.removeRange(cursor, cursor + 1), cursor, cursor)
        val start = marked.indexOf('[')
        val end = marked.indexOf(']') - 1
        return TextWithSelection(marked.replace("[", "").replace("]", ""), start, end)
    }

    private fun render(state: TextWithSelection): String =
        if (state.selectionStart == state.selectionEnd) {
            state.text.substring(0, state.selectionStart) + "|" + state.text.substring(state.selectionStart)
        } else {
            state.text.substring(0, state.selectionStart) + "[" +
                state.text.substring(state.selectionStart, state.selectionEnd) + "]" +
                state.text.substring(state.selectionEnd)
        }

    private fun toggle(marked: String, format: InlineFormat): String = render(InlineFormatting.toggle(state(marked), format))

    @Test
    fun wrapSelection() {
        assertEquals("a **[word]** b", toggle("a [word] b", InlineFormat.Bold))
        assertEquals("a *[word]* b", toggle("a [word] b", InlineFormat.Italic))
        assertEquals("a `[word]` b", toggle("a [word] b", InlineFormat.Code))
    }

    @Test
    fun unwrapExactlyWrappedSelection() {
        assertEquals("a [word] b", toggle("a **[word]** b", InlineFormat.Bold))
        assertEquals("a [word] b", toggle("a *[word]* b", InlineFormat.Italic))
        assertEquals("a [word] b", toggle("a `[word]` b", InlineFormat.Code))
    }

    @Test
    fun unwrapWhenSelectionIncludesMarkers() {
        assertEquals("a [word] b", toggle("a [**word**] b", InlineFormat.Bold))
    }

    @Test
    fun italicOnBoldNestsAndUnwrapsCleanly() {
        val nested = toggle("**[word]**", InlineFormat.Italic)
        assertEquals("***[word]***", nested)
        assertEquals("**[word]**", toggle(nested, InlineFormat.Italic))
        assertEquals("*[word]*", toggle(nested, InlineFormat.Bold))
    }

    @Test
    fun partialSelectionInsideBoldSplitsTheSpan() {
        // Inserting the markers closes the bold before the selection and reopens it after.
        assertEquals("**ab**[c]**d**", toggle("**ab[c]d**", InlineFormat.Bold))
    }

    @Test
    fun wrapTrimsWhitespace() {
        assertEquals("a **[word]**  b", toggle("a [word ] b", InlineFormat.Bold))
        assertEquals("a [ ] b", toggle("a [ ] b", InlineFormat.Bold))
    }

    @Test
    fun noSelectionInsertsPair() {
        assertEquals("a **|** b", toggle("a | b", InlineFormat.Bold))
        assertEquals("*|*", toggle("|", InlineFormat.Italic))
        assertEquals("`|`", toggle("|", InlineFormat.Code))
    }

    @Test
    fun noSelectionInsideEmptyPairRemovesIt() {
        assertEquals("a | b", toggle("a **|** b", InlineFormat.Bold))
        assertEquals("|", toggle("`|`", InlineFormat.Code))
        assertEquals("|", toggle("*|*", InlineFormat.Italic))
    }

    /** The user (2026-11-17): the shortcut at the end of a run leaves it, so what is typed next isn't formatted. */
    @Test
    fun noSelectionAtTheEndOfASpanMovesPastItsClosingMarker() {
        assertEquals("a **bold**| b", toggle("a **bold|** b", InlineFormat.Bold))
        assertEquals("a *it*| b", toggle("a *it|* b", InlineFormat.Italic))
        assertEquals("a ~~gone~~| b", toggle("a ~~gone|~~ b", InlineFormat.Strikethrough))
        assertEquals("a `code`| b", toggle("a `code|` b", InlineFormat.Code))
        assertEquals("**bold**|", toggle("**bold|**", InlineFormat.Bold))
    }

    @Test
    fun noSelectionAtTheStartOfASpanMovesBeforeItsOpeningMarker() {
        assertEquals("a |**bold** b", toggle("a **|bold** b", InlineFormat.Bold))
        assertEquals("a |*it* b", toggle("a *|it* b", InlineFormat.Italic))
        assertEquals("a |~~gone~~ b", toggle("a ~~|gone~~ b", InlineFormat.Strikethrough))
        assertEquals("a |`code` b", toggle("a `|code` b", InlineFormat.Code))
    }

    @Test
    fun leavingASpanOnlyAppliesToItsOwnFormat() {
        // Ctrl+I at the end of bold text: italic starts inside the bold (an empty pair), as before.
        assertEquals("**bold*|***", toggle("**bold|**", InlineFormat.Italic))
        // Inside a span (not at an edge) the pair is inserted as before.
        assertEquals("*i*|*t*", toggle("*i|t*", InlineFormat.Italic))
    }

    @Test
    fun nestedSpansAreLeftOneLevelPerPress() {
        // Bold and italic: Ctrl+I leaves the italic only, Ctrl+B the bold.
        val italicLeft = toggle("***both|***", InlineFormat.Italic)
        val boldLeft = toggle("***both|***", InlineFormat.Bold)
        assertTrue(italicLeft.indexOf('|') > "***both".length, "the cursor moved past a closing marker: $italicLeft")
        assertTrue(boldLeft.indexOf('|') > "***both".length, "the cursor moved past a closing marker: $boldLeft")
        assertEquals("***both***", italicLeft.replace("|", ""), "no text changes")
    }

    @Test
    fun noSelectionInsideEmptyPairOfOtherFormatNests() {
        // Ctrl+B then Ctrl+I must give bold + italic, not delete the bold pair.
        assertEquals("***|***", toggle("**|**", InlineFormat.Italic))
        assertEquals("***|***", toggle("*|*", InlineFormat.Bold))
    }

    @Test
    fun noSelectionInsideEmptyBoldItalicRemovesOnlyThatFormat() {
        assertEquals("**|**", toggle("***|***", InlineFormat.Italic))
        assertEquals("*|*", toggle("***|***", InlineFormat.Bold))
    }

    // Ported from Protiki (formatting bar, commit a32bce9).
    @Test
    fun strikethroughWrapsAndUnwraps() {
        assertEquals("a ~~[word]~~ b", toggle("a [word] b", InlineFormat.Strikethrough))
        assertEquals("a [word] b", toggle("a ~~[word]~~ b", InlineFormat.Strikethrough))
    }

    @Test
    fun isAppliedMatchesToggle() {
        assertTrue(InlineFormatting.isApplied(state("a **[word]** b"), InlineFormat.Bold))
        assertTrue(InlineFormatting.isApplied(state("a [**word**] b"), InlineFormat.Bold))
        assertFalse(InlineFormatting.isApplied(state("a **[word]** b"), InlineFormat.Italic))
        assertFalse(InlineFormatting.isApplied(state("a **[wo]rd** b"), InlineFormat.Bold))
        assertTrue(InlineFormatting.isApplied(state("a **wo|rd** b"), InlineFormat.Bold))
    }

    private val page = PageId("0b8f4f3c-6c1e-4c61-9d7a-3f2b1c0d9e8a")
    private val otherPage = PageId("5a1c2e3d-4b5f-4a6b-8c7d-9e0f1a2b3c4d")

    @Test
    fun linkKeepsSurroundingWhitespaceOutside() {
        val linked = InlineFormatting.link(TextWithSelection("see Irrigation  now", 4, 15), page, "Fallback")
        assertEquals("see [Irrigation](hiki:page/${page.value})  now", linked.text)
        assertEquals(4, linked.selectionStart)
        assertEquals(linked.text.indexOf(')') + 1, linked.selectionEnd)
    }

    @Test
    fun linkWithoutSelectedTextUsesFallbackLabel() {
        val linked = InlineFormatting.link(TextWithSelection("a  b", 1, 3), page, "Fallback")
        assertEquals("a[Fallback](hiki:page/${page.value})b", linked.text)
    }

    @Test
    fun italicUsesSingleAsterisk() {
        assertEquals("a *[word]* b", toggle("a [word] b", InlineFormat.Italic))
        assertEquals("a [word] b", toggle("a _[word]_ b", InlineFormat.Italic))
    }

    @Test
    fun linkInsideExistingLinkRetargetsIt() {
        val text = "see [Irrigation](hiki:page/${page.value}) now"
        val linked = InlineFormatting.link(TextWithSelection(text, 6, 8), otherPage, "Fallback")
        assertEquals("see [Irrigation](hiki:page/${otherPage.value}) now", linked.text)
    }

    @Test
    fun unlinkKeepsUnescapedLabel() {
        val text = "see [a \\] b](hiki:page/${page.value}) now"
        val unlinked = InlineFormatting.unlink(TextWithSelection(text, 5, 6))
        assertEquals(TextWithSelection("see a ] b now", 4, 9), unlinked)
    }

    @Test
    fun clearRemovesOverlappingSpans() {
        assertEquals("a [bold and] *italic*", render(InlineFormatting.clear(state("a [**bold** and] *italic*"))))
        assertEquals("a b[ol]d `c`", render(InlineFormatting.clear(state("a **b[ol]d** `c`"))))
        val link = "[x](hiki:page/${page.value})"
        assertEquals(link, InlineFormatting.clear(TextWithSelection(link, 0, link.length)).text)
    }
}
