package io.hiki.app.editor

import io.hiki.app.editor.AutoPairs.Typing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Close brackets and quotes" ([AutoPairs]): when a typed character pairs, types over, or stays plain. */
class AutoPairsTest {
    private val prose = AutoPairs.Context(smartQuotes = false, pageLinkMenu = true, formulaField = true)
    private val smartProse = prose.copy(smartQuotes = true)
    private val codeBlock = AutoPairs.Context(inCodeBlock = true, smartQuotes = true, pageLinkMenu = true, formulaField = true)

    /** [text] with `|` for the caret. */
    private fun typing(text: String, typed: Char, context: AutoPairs.Context = prose, insideInlineCode: Boolean = false): Typing =
        AutoPairs.typing(text.replace("|", ""), text.indexOf('|'), typed, context, insideInlineCode)

    @Test
    fun bracketsPairAtTheEndBeforeWhitespaceAndClosingPunctuation() {
        assertEquals(Typing.Pair(')'), typing("call|", '('))
        assertEquals(Typing.Pair(']'), typing("a | b", '['))
        assertEquals(Typing.Pair('}'), typing("x|.", '{'))
        assertEquals(Typing.Pair(')'), typing("(a|)", '('))
        assertEquals(Typing.Pair(')'), typing("|", '('))
    }

    @Test
    fun bracketsStayPlainBeforeAWordAndAfterABackslash() {
        assertEquals(Typing.Plain, typing("|word", '('))
        assertEquals(Typing.Plain, typing("\\|", '('))
        assertEquals(Typing.Plain, typing("|", 'a'))
    }

    @Test
    fun aClosingBracketTypesOverItsTwinWhenBalanced() {
        assertEquals(Typing.TypeOver, typing("f(a|)", ')'))
        assertEquals(Typing.TypeOver, typing("[x|]", ']'))
        // Unbalanced: one more `)` than `(` already, so this one is new.
        assertEquals(Typing.Plain, typing("a|)", ')'))
    }

    @Test
    fun straightQuotesPairOnlyWhereSmartQuotesLeaveThemStraight() {
        assertEquals(Typing.Pair('"'), typing("say |", '"'))
        // Smart quotes on: the quote turns curly instead (outside code).
        assertEquals(Typing.Plain, typing("say |", '"', smartProse))
        // ... but inside inline code and code blocks it stays straight, so it pairs.
        assertEquals(Typing.Pair('"'), typing("`say |`", '"', smartProse, insideInlineCode = true))
        assertEquals(Typing.Pair('"'), typing("```\nprint(|)\n```", '"', codeBlock))
    }

    @Test
    fun aQuotePairsOnlyWhenItOpens() {
        assertEquals(Typing.Plain, typing("don|", '"'), "after a letter")
        assertEquals(Typing.Plain, typing("say \"hi|", '"'), "an odd number before it: it closes")
        assertEquals(Typing.TypeOver, typing("say \"hi|\"", '"'))
        assertEquals(Typing.Plain, typing("say |\"", '"'), "a lone quote after the caret: odd, so a new one")
    }

    @Test
    fun backticksPairInProseButNotInCodeBlocksAndFencesTypeAsBefore() {
        assertEquals(Typing.Pair('`'), typing("run |", '`'))
        assertEquals(Typing.TypeOver, typing("run `ls|`", '`'))
        assertEquals(Typing.Plain, typing("```\nx|\n```", '`', codeBlock))
        // ``` at the start of a line: ` pairs, the second types over, the third follows a backtick.
        assertEquals(Typing.Pair('`'), typing("|", '`'))
        assertEquals(Typing.TypeOver, typing("`|`", '`'))
        assertEquals(Typing.Plain, typing("``|", '`'))
        // The third never opens a pair, also after other text or with text below (three taps: exactly ```).
        assertEquals(Typing.Plain, typing("say ``|", '`'))
        assertEquals(Typing.Plain, typing("``|\nmore", '`'))
    }

    /** Applies [AutoPairs.typing] for each of [typed] to [text] with `|` for the caret, as the editor does; returns the result with `|`. */
    private fun typeSequence(text: String, typed: String, context: AutoPairs.Context = prose): String {
        var current = text.replace("|", "")
        var caret = text.indexOf('|')
        for (character in typed) {
            when (val action = AutoPairs.typing(current, caret, character, context)) {
                Typing.Plain, Typing.DropCloser -> { current = current.substring(0, caret) + character + current.substring(caret); caret++ }
                is Typing.Pair -> { current = current.substring(0, caret) + character + action.closer + current.substring(caret); caret++ }
                Typing.TypeOver -> caret++
            }
        }
        return current.substring(0, caret) + "|" + current.substring(caret)
    }

    @Test
    fun threeBacktickTapsLeaveExactlyAFenceWithNoStrayBacktick() {
        assertEquals("`|`", typeSequence("|", "`"))
        assertEquals("``|", typeSequence("|", "``"))
        assertEquals("```|", typeSequence("|", "```"))
        assertEquals("say ```|", typeSequence("say |", "```"))
        assertEquals("```|\nmore", typeSequence("|\nmore", "```"))
    }

    @Test
    fun theMenuTriggersDropTheFirstCharactersCloser() {
        assertEquals(Typing.DropCloser, typing("see [|]", '['))
        assertEquals(Typing.DropCloser, typing("sum {|}", '='))
        // Without the menus the second bracket pairs as any other.
        assertEquals(Typing.Pair(']'), typing("see [|]", '[', prose.copy(pageLinkMenu = false)))
        assertEquals(Typing.Plain, typing("sum {|}", '=', prose.copy(formulaField = false)))
    }

    @Test
    fun aRunsClosingMarkerIsTypedOverOneCharacterAtATime() {
        assertEquals(Typing.TypeOver, typing("a *it|*", '*'), "italic")
        assertEquals(Typing.TypeOver, typing("a _it|_", '_'), "italic with underscores")
        assertEquals(Typing.TypeOver, typing("a **bold|**", '*'), "bold, first character")
        assertEquals(Typing.TypeOver, typing("a **bold*|*", '*'), "bold, second character")
        assertEquals(Typing.Plain, typing("a **bold**|", '*'), "past the marker: a new one")
        assertEquals(Typing.TypeOver, typing("a __bold|__", '_'))
        assertEquals(Typing.TypeOver, typing("a __bold_|_", '_'))
        assertEquals(Typing.TypeOver, typing("a ~~gone|~~", '~'), "strikethrough")
        assertEquals(Typing.TypeOver, typing("a ~~gone~|~", '~'))
        assertEquals(Typing.TypeOver, typing("a `code|`", '`'), "inline code")
        // Headings and list items: the block prefix doesn't confuse the parser.
        assertEquals(Typing.TypeOver, typing("# a *it|*", '*'))
        assertEquals(Typing.TypeOver, typing("- **b|**", '*'))
    }

    @Test
    fun nestedBoldAndItalicMarkersAreTypedOverInTurn() {
        assertEquals(Typing.TypeOver, typing("***x|***", '*'))
        assertEquals(Typing.TypeOver, typing("***x*|**", '*'))
        assertEquals(Typing.TypeOver, typing("***x**|*", '*'))
        assertEquals(Typing.Plain, typing("***x***|", '*'))
        assertEquals(Typing.TypeOver, typing("**a *b|* c**", '*'), "italic inside bold")
        assertEquals(Typing.TypeOver, typing("**a *b* c|**", '*'), "the bold around it")
    }

    @Test
    fun aMarkerThatClosesNothingIsTypedAsUsual() {
        assertEquals(Typing.Plain, typing("snake_case|_name", '_'), "intraword underscores never format")
        assertEquals(Typing.Plain, typing("2 |* 3", '*'), "a lone star")
        assertEquals(Typing.Plain, typing("a |*it*", '*'), "an opening marker")
        assertEquals(Typing.Plain, typing("a *|*", '*'), "an empty pair is no run")
        assertEquals(Typing.Plain, typing("a ~~x|~", '~'), "a single tilde isn't a marker")
        assertEquals(Typing.Plain, typing("a *it|*", '_'), "another character")
        assertEquals(Typing.Plain, typing("wo|rd*", '*'))
    }

    @Test
    fun noMarkerTypeOverInCodeLinksFormulasOrAfterABackslash() {
        assertEquals(Typing.Plain, typing("```\n*x|*\n```", '*', codeBlock), "code block")
        assertEquals(Typing.Plain, typing("`*x|*`", '*'), "inside inline code")
        assertEquals(Typing.Plain, typing("{= \"*x|*\" }", '*'), "inside a formula")
        assertEquals(Typing.Plain, typing("[*x|*](hiki:page/00000000-0000-4000-8000-000000000000)", '*'), "inside a page link")
        assertEquals(Typing.Plain, typing("*x\\|*", '*'), "after a backslash")
    }

    @Test
    fun backspaceDeletesAnEmptyPair() {
        assertTrue(AutoPairs.deletesPair("a()", 2))
        assertTrue(AutoPairs.deletesPair("\"\"", 1))
        assertTrue(AutoPairs.deletesPair("``", 1))
        assertFalse(AutoPairs.deletesPair("(a)", 1), "not empty")
        assertFalse(AutoPairs.deletesPair("a(", 2), "no closer after the caret")
        assertFalse(AutoPairs.deletesPair("\\()", 2), "an escaped opener")
    }

    @Test
    fun aStarStepsOutOfAnItalicRunEvenAfterATypedSpace() {
        // `*foo |*` still shows italic while the caret is there (InlineParser's caret), so `*` types over its closer.
        assertEquals(Typing.TypeOver, typing("*foo |*", '*'))
        assertEquals(Typing.TypeOver, typing("*foo|*", '*'))
    }
}
