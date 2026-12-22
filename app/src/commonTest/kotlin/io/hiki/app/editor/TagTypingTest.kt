package io.hiki.app.editor

import io.hiki.app.properties.WorkspaceTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TagTypingTest {
    /** Types [typed] at the end of [before] and returns where a tag word started, if one did. */
    private fun typedAtEnd(before: String, typed: String): Int? = TagTyping.openedBy(before, before + typed, (before + typed).length)

    @Test
    fun aHashFollowedByAWordCharacterStartsATag() {
        assertEquals(0, typedAtEnd("#", "c"))
        assertEquals(7, typedAtEnd("I like #", "c"))
        assertEquals(7, typedAtEnd("I like ", "#c"))
        assertEquals(1, typedAtEnd("(", "#x"))
        assertEquals(2, typedAtEnd("- ", "#todo"), "after a list marker")
    }

    @Test
    fun theHeadingShortcutAndOtherCasesDoNotStartATag() {
        assertNull(typedAtEnd("#", " "), "`# ` is the heading shortcut")
        assertNull(typedAtEnd("C", "#"))
        assertNull(typedAtEnd("C#", "x"), "after a word character")
        assertNull(typedAtEnd("issue#", "4"))
        assertNull(typedAtEnd("see https://a.b/", "#x"), "in a URL")
        assertNull(typedAtEnd("a `code ", "#x"), "in inline code")
        assertNull(typedAtEnd("[label]( ", "#x"), "in a link target")
        assertNull(typedAtEnd("[label ", "#x"), "in a link label")
        assertNull(typedAtEnd("[[Page ", "#x"), "in a page link")
        assertNull(TagTyping.openedBy("```\ncode \n```", "```\ncode #x\n```", 11), "in a code block")
        assertEquals(8, typedAtEnd("`a` and ", "#x"), "after closed inline code")
        assertNull(typedAtEnd("##", "x"))
        assertNull(typedAtEnd("I like #", "-"), "a word cannot start with a dash")
    }

    @Test
    fun aHashInsideAnInlineFormulaDoesNotStartATag() {
        // G41: a formula's code is opaque; `#a` typed inside `{= "x " }` (pasted or edited raw) stays code.
        assertNull(TagTyping.openedBy("{= \"x \" }", "{= \"x #a\" }", 8))
        assertNull(TagTyping.openedBy("see {= \"x \" } now", "see {= \"x #a\" } now", 12))
        assertEquals(11, typedAtEnd("{= 1 + 2 } ", "#a"), "after a closed formula")
    }

    @Test
    fun theWordStateFollowsTyping() {
        assertEquals(TagWordState.Typing("cats"), TagTyping.state(2, "a #cats", 7))
        assertEquals(TagWordState.Ended("cats"), TagTyping.state(2, "a #cats ", 8))
        assertEquals(TagWordState.Gone, TagTyping.state(2, "a #cats.", 8))
        assertEquals(TagWordState.Gone, TagTyping.state(2, "a #", 3), "only the hash left")
        assertEquals(TagWordState.Gone, TagTyping.state(2, "a cats", 6), "the hash deleted")
        assertEquals(TagWordState.Typing("to-do_2"), TagTyping.state(0, "#to-do_2", 8))
    }

    @Test
    fun onlyWordsWithANonDigitAreTags() {
        assertEquals(true, TagTyping.isTag("2024goals"))
        assertEquals(false, TagTyping.isTag("1"))
        assertEquals(false, TagTyping.isTag("2024"))
    }

    @Test
    fun removingTheWordLeavesNoDoubleSpace() {
        assertEquals(TagRemoval("I like dogs", 7), TagTyping.remove("I like #cats dogs", 7, 13), "with the typed space")
        assertEquals(TagRemoval("I like dogs", 7), TagTyping.remove("I like #cats dogs", 7, 12), "picked: the next space goes")
        assertEquals(TagRemoval("I like ", 7), TagTyping.remove("I like #cats ", 7, 13))
        assertEquals(TagRemoval("Buy milk", 0), TagTyping.remove("#todo Buy milk", 0, 5))
        assertEquals(TagRemoval("- Buy milk", 2), TagTyping.remove("- #todo Buy milk", 2, 7))
        assertEquals(TagRemoval("", 0), TagTyping.remove("#cats ", 0, 6))
        assertEquals(TagRemoval("() x", 1), TagTyping.remove("(#cats) x", 1, 6), "no space on the left: nothing else goes")
    }

    @Test
    fun theWordEndsAtTheFirstNonWordCharacter() {
        assertEquals(6, TagTyping.wordEnd("#ca-ts more", 3))
        assertEquals(3, TagTyping.wordEnd("#ca", 3))
    }

    @Test
    fun suggestionsMatchThePrefixMostUsedFirstThenCreate() {
        val tags = listOf(WorkspaceTag("travel", 1), WorkspaceTag("fantasy", 2), WorkspaceTag("Fable", 5))
        assertEquals(
            listOf(InlineMenuEntry.Tag("Fable"), InlineMenuEntry.Tag("fantasy"), InlineMenuEntry.CreateTag("fa")),
            TagSuggestions.entries(tags, "fa"),
        )
        assertEquals(listOf(InlineMenuEntry.Tag("fantasy")), TagSuggestions.entries(tags, "FANTASY"), "an exact match: no Create")
        assertEquals(listOf(InlineMenuEntry.CreateTag("new")), TagSuggestions.entries(tags, "new"))
        assertEquals(emptyList(), TagSuggestions.entries(tags, "4"), "digits only: nothing to create")
        assertEquals("Fable", TagSuggestions.spelling(tags, "fable"))
        assertEquals("Other", TagSuggestions.spelling(tags, "Other"))
    }
}
