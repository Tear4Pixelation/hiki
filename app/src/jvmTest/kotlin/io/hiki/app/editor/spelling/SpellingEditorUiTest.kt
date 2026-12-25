package io.hiki.app.editor.spelling

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.spelling.FakeSpellEngine
import io.hiki.app.ui.menu.CONTEXT_MENU_TAG
import io.hiki.core.find.FindUnitKey
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Fixes chip and the corrections menu in the page (docs/ui-spelling.md), with a fake engine. */
@OptIn(ExperimentalTestApi::class)
class SpellingEditorUiTest {
    private val engine = FakeSpellEngine()
    private val page = SpellingPageFixture(engine)

    @AfterTest
    fun cleanUp() = page.close()

    private fun ComposeUiTest.focused(): SemanticsNodeInteraction = onNode(isFocused())

    private fun ComposeUiTest.press(key: Key, control: Boolean = false, shift: Boolean = false) {
        focused().performKeyInput {
            when {
                control -> withKeyDown(Key.CtrlLeft) { pressKey(key) }
                shift -> withKeyDown(Key.ShiftLeft) { pressKey(key) }
                else -> pressKey(key)
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.putCaret(index: Int, offset: Int) {
        runOnIdle {
            page.editor.activate(page.editor.blocks[index].id, CaretPlacement.AtOffset(offset))
            page.editor.requestFieldFocus()
        }
        page.settle(this)
    }

    private fun ComposeUiTest.chipCount() = onAllNodesWithTag(SpellingTestTags.CHIP).fetchSemanticsNodes().size

    private fun ComposeUiTest.menuCount() = onAllNodesWithTag(CONTEXT_MENU_TAG).fetchSemanticsNodes().size

    private fun words() = page.spelling.session.pageIssues.value.map { it.issue.word }

    /** The laid-out text that shows [word], and the word's middle in it. */
    private fun ComposeUiTest.placeOf(word: String): Pair<SemanticsNodeInteraction, Offset> {
        val node = onNode(hasText(word, substring = true) and SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult))
        val layouts = ArrayList<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.first()
        val start = layout.layoutInput.text.text.indexOf(word)
        return node to layout.getBoundingBox(start).expandTo(layout.getBoundingBox(start + word.length - 1))
    }

    private fun Rect.expandTo(other: Rect): Offset = Offset((left + other.right) / 2f, (top + bottom) / 2f)

    private fun ComposeUiTest.clickWord(word: String) {
        val (node, place) = placeOf(word)
        node.performMouseInput { click(place) }
        page.settle(this)
    }

    private fun ComposeUiTest.undo() {
        runOnIdle { runBlocking { page.editor.undo() } }
        page.settle(this)
    }

    @Test
    fun aTypedWordGetsNoChipAndTabIndents() = runComposeUiTest {
        page.open("- eins", "- so")
        page.show(this)
        putCaret(1, 4)
        focused().performTextInput(" wrng")
        page.settle(this)
        assertEquals(0, chipCount())
        press(Key.Tab)
        assertEquals("  - so wrng", runOnIdle { page.editor.blockField.text.toString() })
        // The caret in a marked word: the chip shows, and Tab still indents.
        putCaret(1, 9)
        assertEquals(1, chipCount())
        press(Key.Tab, shift = true)
        assertEquals("- so wrng", runOnIdle { page.editor.blockField.text.toString() })
        assertEquals(0, menuCount())
    }

    @Test
    fun theChipOpensTheCorrectionsAndEnterTakesTheFirst() = runComposeUiTest {
        page.open("so **wrng** hier")
        page.show(this)
        putCaret(0, 7)
        onNodeWithTag(SpellingTestTags.CHIP).performClick()
        waitForIdle()
        assertEquals(1, menuCount())
        assertEquals(0, chipCount())
        assertTrue(runOnIdle { page.editor.hasFocus }, "the caret stays in the text")
        press(Key.Enter)
        page.settle(this)
        assertEquals(0, menuCount())
        assertEquals("so **wrong** hier", runOnIdle { page.editor.blockField.text.toString() })
        assertEquals(TextRange(10), runOnIdle { page.editor.blockField.selection })
        // One undo step.
        undo()
        assertEquals("so **wrng** hier", runOnIdle { page.textOf(0) })
    }

    @Test
    fun aCorrectionAfterTypingIsItsOwnUndoStep() = runComposeUiTest {
        page.open("so")
        page.show(this)
        putCaret(0, 2)
        focused().performTextInput(" wrng")
        page.settle(this)
        press(Key.Period, control = true)
        page.settle(this)
        assertEquals(1, menuCount(), "Ctrl+. works in a word that was just typed")
        press(Key.Enter)
        page.settle(this)
        assertEquals("so wrong", runOnIdle { page.textOf(0) })
        undo()
        assertEquals("so wrng", runOnIdle { page.textOf(0) })
    }

    @Test
    fun controlPeriodWaitsForTheCheckOfTheTypedWord() = runComposeUiTest {
        page.open("wcihtig", "so")
        page.show(this)
        putCaret(1, 2)
        focused().performTextInput(" wrng")
        // At once: the pause after typing isn't over, the word not checked.
        press(Key.Period, control = true)
        page.settle(this)
        assertEquals(1, menuCount())
        assertEquals(FindUnitKey.Block(page.editor.blocks[1].id), runOnIdle { page.spelling.opened?.key })
    }

    @Test
    fun controlPeriodGoesToTheNextMistakeAndWraps() = runComposeUiTest {
        page.open("wrng hier", "nichts", "hier wcihtig")
        page.show(this)
        putCaret(1, 3)
        press(Key.Period, control = true)
        page.settle(this)
        assertEquals(page.editor.blocks[2].id, runOnIdle { page.editor.activeBlockId })
        assertEquals(TextRange(12), runOnIdle { page.editor.blockField.selection })
        assertEquals(1, menuCount())
        // Again: on to the next one, from the start of the page.
        press(Key.Period, control = true)
        page.settle(this)
        assertEquals(page.editor.blocks[0].id, runOnIdle { page.editor.activeBlockId })
        assertEquals(1, menuCount())
        press(Key.Escape)
        assertEquals(0, menuCount())
        assertNull(runOnIdle { page.editor.multiSelection }, "Esc closes the menu only")
    }

    @Test
    fun typingClosesTheMenuAndGoesIntoTheText() = runComposeUiTest {
        page.open("so wrng")
        page.show(this)
        putCaret(0, 7)
        press(Key.Period, control = true)
        page.settle(this)
        assertEquals(1, menuCount())
        focused().performTextInput(".")
        page.settle(this)
        assertEquals(0, menuCount())
        assertEquals("so wrng.", runOnIdle { page.editor.blockField.text.toString() })
        // ← belongs to the text too.
        putCaret(0, 5)
        press(Key.Period, control = true)
        page.settle(this)
        press(Key.DirectionLeft)
        assertEquals(0, menuCount())
        assertEquals(TextRange(4), runOnIdle { page.editor.blockField.selection })
    }

    @Test
    fun arrowsAndTabMoveInTheMenu() = runComposeUiTest {
        page.open("so wrng")
        page.show(this)
        putCaret(0, 5)
        press(Key.Period, control = true)
        page.settle(this)
        // Correction, Add to dictionary, Ignore on this page.
        press(Key.Tab)
        press(Key.DirectionDown)
        press(Key.Tab, shift = true)
        press(Key.Enter)
        page.settle(this)
        assertEquals("so wrng", runOnIdle { page.textOf(0) })
        assertEquals(listOf("wrng"), runOnIdle { page.checking.dictionary.entries.value.words })
        assertTrue(words().isEmpty())
    }

    @Test
    fun aClickOnAMarkedWordPutsTheCaretThereAndOpensItsCorrections() = runComposeUiTest {
        page.open("erster Absatz", "hier steht wrng und mehr")
        page.show(this)
        clickWord("wrng")
        assertEquals(page.editor.blocks[1].id, runOnIdle { page.editor.activeBlockId })
        assertTrue(runOnIdle { page.editor.blockField.selection.start } in 11..15)
        assertEquals(1, menuCount())
        // In the block being edited too; the click that closes the menu is the one that opens it again.
        press(Key.Escape)
        clickWord("wrng")
        assertEquals(1, menuCount())
        // Elsewhere: only the caret moves.
        onNodeWithText("erster Absatz").performClick()
        page.settle(this)
        assertEquals(0, menuCount())
    }

    @Test
    fun aDoubleClickSelectsTheWordAndADragSelects() = runComposeUiTest {
        page.open("hier steht wrng und mehr")
        page.show(this)
        putCaret(0, 0)
        val (node, place) = placeOf("wrng")
        node.performMouseInput {
            click(place)
            advanceEventTime(60)
            click(place)
        }
        page.settle(this)
        assertEquals(TextRange(11, 15), runOnIdle { page.editor.blockField.selection.let { TextRange(it.min, it.max) } })
        assertEquals(0, menuCount())
        putCaret(0, 0)
        mainClock.advanceTimeBy(1000)
        node.performMouseInput {
            moveTo(place)
            press()
            moveBy(Offset(60f, 0f))
            moveBy(Offset(20f, 0f))
            release()
        }
        page.settle(this)
        assertFalse(runOnIdle { page.editor.blockField.selection.collapsed })
        assertEquals(0, menuCount())
    }

    @Test
    fun aTapOpensTheCorrections() = runComposeUiTest {
        page.open("hier steht wrng und mehr")
        page.show(this)
        val (node, place) = placeOf("wrng")
        node.performTouchInput { click(place) }
        page.settle(this)
        assertEquals(1, menuCount())
        assertNotNull(runOnIdle { page.editor.activeBlockId })
    }

    @Test
    fun theContextMenuStartsWithTheCorrections() = runComposeUiTest {
        page.open("hier steht wrng")
        page.show(this)
        val (node, place) = placeOf("wrng")
        node.performMouseInput { rightClick(place) }
        waitForIdle()
        onNodeWithText("Ignore on this page").assertExists()
        onNodeWithText("Paste").assertExists()
        onNodeWithText("wrong").performClick()
        page.settle(this)
        assertEquals("hier steht wrong", runOnIdle { page.textOf(0) })
    }

    @Test
    fun aTableCellIsCheckedAndCorrected() = runComposeUiTest {
        page.open("Intro", "| Kopf |\n| --- |\n| so wrng |")
        page.show(this)
        assertEquals(listOf("wrng"), words())
        clickWord("wrng")
        assertEquals(1, menuCount())
        val caret = runOnIdle { page.editor.editingCell!!.field.selection }
        assertTrue(caret.collapsed && caret.start in 3..7, "the caret is in the word: $caret")
        press(Key.Enter)
        page.settle(this)
        assertTrue(runOnIdle { page.textOf(1) }.contains("| so wrong |"), page.textOf(1))
        undo()
        assertTrue(runOnIdle { page.textOf(1) }.contains("| so wrng"), page.textOf(1))
        // Ctrl+. from a text goes into the cell.
        putCaret(0, 2)
        press(Key.Period, control = true)
        page.settle(this)
        assertNotNull(runOnIdle { page.editor.editingCell })
        assertEquals(1, menuCount())
    }

    @Test
    fun aGrammarMistakeSaysWhyAndItsRuleCanBeTurnedOff() = runComposeUiTest {
        page.open("hier the the")
        page.show(this)
        putCaret(0, 6)
        press(Key.Period, control = true)
        page.settle(this)
        onNodeWithText("Repeated word").assertExists()
        onNodeWithText("Turn off this rule").performClick()
        page.settle(this)
        assertTrue(words().isEmpty())
    }

    @Test
    fun nothingShowsWhileReadOnlyOrSwitchedOff() = runComposeUiTest {
        page.open("so wrng")
        page.show(this)
        putCaret(0, 5)
        assertEquals(1, chipCount())
        runOnIdle { page.editor.readOnly = true }
        page.settle(this)
        assertEquals(0, chipCount())
        assertTrue(words().isEmpty())
        runOnIdle { page.editor.readOnly = false }
        page.settle(this)
        assertEquals(listOf("wrng"), words())
        runOnIdle {
            page.preferences.setSpellCheck(false)
            page.preferences.setGrammarCheck(false)
        }
        page.settle(this)
        assertTrue(words().isEmpty())
        assertEquals(0, chipCount())
    }

    @Test
    fun aDeletedBlockClosesTheMenu() = runComposeUiTest {
        page.open("eins", "so wrng")
        page.show(this)
        putCaret(1, 5)
        press(Key.Period, control = true)
        page.settle(this)
        assertEquals(1, menuCount())
        runOnIdle { page.editor.deleteBlocks(setOf(page.editor.blocks[1].id)) }
        page.settle(this)
        assertEquals(0, menuCount())
        assertTrue(words().isEmpty())
    }
}
