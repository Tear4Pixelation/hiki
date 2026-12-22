package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * LaTeX math in a real (headless desktop) editor (docs/ui-math.md): math blocks render when inactive, open on a click
 * with the caret at the end of their LaTeX, and come from the slash menu; invalid LaTeX is recognised.
 */
@OptIn(ExperimentalTestApi::class)
class MathUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-math-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(vararg texts: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        var previous: FractionalIndex? = null
        val blocks = texts.map { text ->
            val position = FractionalIndex.between(previous, null).also { previous = it }
            Change.BlockCreate(BlockId.generate(), pageId, position, text)
        }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + blocks)
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" })
        editing.open(pageId)
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Page",
                    modifier = Modifier.size(700.dp, 600.dp),
                    header = { Text("Header") },
                )
            }
        }
        waitForIdle()
    }

    @Test
    fun invalidLatexIsRecognised() {
        assertNull(MathCheck.errorOf("\\frac{a}{b} + x^2"))
        assertNull(MathCheck.errorOf("  "))
        assertNotNull(MathCheck.errorOf("\\frac{a"))
    }

    @Test
    fun clickingAnInactiveMathBlockPutsTheCaretAtTheEndOfItsLatex() = runComposeUiTest {
        val text = "$$\nx^2 + y^2\n$$"
        val editor = openEditor("Intro", text)
        showEditor(editor)
        // The fences are hidden and the LaTeX is not shown as text: the formula is drawn.
        onNodeWithText(text).assertDoesNotExist()
        onNodeWithTag(MATH_BLOCK_TAG).performMouseInput { click(center) }
        waitForIdle()
        val mathBlock = editor.blocks[1]
        assertEquals(mathBlock.id, editor.activeBlockId)
        assertEquals("$$\nx^2 + y^2".length, editor.blockField.selection.start)
        // The field shows only the LaTeX: no `$$` lines.
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("x^2 + y^2")
    }

    private fun ComposeUiTest.editMathBlock(text: String, caret: Int): PageEditorState {
        val editor = openEditor(text)
        showEditor(editor)
        onNodeWithText("Header").performClick()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(caret)) }
        waitForIdle()
        return editor
    }

    @Test
    fun typedFencesAreNotDoubledAndUndoRestoresTheBody() = runComposeUiTest {
        val editor = editMathBlock("$$\nx\n$$", caret = 4)
        val field = onNode(isFocused() and hasSetTextAction())
        field.assertTextEquals("x")
        field.performTextInput("$")
        field.performTextInput("$")
        waitForIdle()
        assertEquals("$$\nx\n$$", editor.blockField.text.toString(), "the typed \$\$ is dropped")
        assertEquals(4, editor.blockField.selection.start)
        field.performTextInput("+y")
        waitForIdle()
        assertEquals("$$\nx+y\n$$", editor.blocks.single().text)
        field.assertTextEquals("x+y")
        runBlocking { editor.undo() }
        waitForIdle()
        assertEquals("$$\nx\n$$", editor.blocks.single().text)
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("x")
    }

    @Test
    fun aPastedFencedFormulaLosesItsFences() = runComposeUiTest {
        val editor = editMathBlock("$$\n\n$$", caret = 3)
        runOnIdle { editor.pasteText("$$\n\\beta\n$$") }
        waitForIdle()
        assertEquals("$$\n\\beta\n$$", editor.blocks.single().text)
        assertEquals(3 + "\\beta".length, editor.blockField.selection.start)
    }

    @Test
    fun backspaceInAnEmptyMathBlockMakesAParagraph() = runComposeUiTest {
        val editor = editMathBlock("$$\n\n$$", caret = 3)
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("")
        onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals(listOf(""), editor.blocks.map { it.text })
    }

    @Test
    fun aMathBlockInACalloutShowsOnlyItsLatex() = runComposeUiTest {
        val text = "> $$\nx\n$$"
        val editor = openEditor("> [!NOTE] Title", text)
        showEditor(editor)
        onNodeWithText("Header").performClick()
        runOnIdle { editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(text.length)) }
        waitForIdle()
        assertEquals("> $$\nx".length, editor.blockField.selection.start, "the caret at the end of the LaTeX")
        val field = onNode(isFocused() and hasSetTextAction())
        field.assertTextEquals("x")
        field.performTextInput("^2")
        waitForIdle()
        field.assertTextEquals("x^2")
        assertEquals(listOf("> [!NOTE] Title", "> $$\nx^2\n$$"), editor.blocks.map { it.text })
    }

    @Test
    fun aOneLineMathBlockShowsItsLatexAndStaysOneWhenItsLatexGoes() = runComposeUiTest {
        val editor = editMathBlock("\$\$ab\$\$", caret = 6)
        assertEquals(4, editor.blockField.selection.start, "the caret at the end of the LaTeX")
        val field = onNode(isFocused() and hasSetTextAction())
        field.assertTextEquals("ab")
        field.performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals("\$\$a\$\$", editor.blockField.text.toString(), "the one-line form is kept")
        field.performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals("$$\n\n$$", editor.blockField.text.toString(), "an empty math block, not the paragraph $$$$")
        assertEquals(3, editor.blockField.selection.start)
    }

    @Test
    fun theSlashMenuMakesAnEmptyFencedMathBlock() = runComposeUiTest {
        val editor = openEditor("")
        showEditor(editor)
        onNodeWithText("Header").performClick()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).performTextInput("/math")
        waitForIdle()
        onNodeWithText("Math block").assertExists()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(listOf("$$\n\n$$"), editor.blocks.map { it.text })
        assertEquals(3, editor.blockField.selection.start, "the caret on the empty line between the fences")
        onNode(isFocused() and hasSetTextAction()).performTextInput("\\alpha")
        waitForIdle()
        assertEquals("$$\n\\alpha\n$$", editor.blockField.text.toString())
    }

    @Test
    fun theCaretOpensASpanOnlyFromInside() {
        val span = io.hiki.core.markdown.TextRange(2, 7) // "a $x^2$ b": `$x^2$` is [2, 7)
        assertEquals(false, InlineMath.isOpen(span, 2, 2), "before the opening $")
        assertEquals(true, InlineMath.isOpen(span, 3, 3))
        assertEquals(true, InlineMath.isOpen(span, 6, 6), "before the closing $")
        assertEquals(false, InlineMath.isOpen(span, 7, 7), "after the closing $")
        assertEquals(true, InlineMath.isOpen(span, 3, 5), "a selection within the source")
        assertEquals(false, InlineMath.isOpen(span, 0, 4), "a selection from outside")
    }

    @Test
    fun aSpaceTypedBeforeTheClosingDollarKeepsTheSourceOpen() {
        // Roadmap "Math Trailing Space Handling while Typing": the preview bubble's span, read with the caret.
        val text = "a \$x \$ b"
        assertEquals(io.hiki.core.markdown.TextRange(2, 6), InlineMath.openSpan(text, 5, 5))
        assertNull(InlineMath.openSpan(text, 6, 6), "the caret after the closer: plain text")
        assertEquals(emptyList(), InlineMath.spansOf(text), "without the caret: plain text")
    }

    @Test
    fun aSelectionAcrossRenderedMathTakesItWhole() {
        val text = "a \$x^2\$ b"
        assertEquals(0 to 7, InlineMath.snapSelection(text, 0, 4))
        assertEquals(8 to 2, InlineMath.snapSelection(text, 8, 5))
        assertEquals(3 to 5, InlineMath.snapSelection(text, 3, 5), "within the source: unchanged")
    }

    @Test
    fun arrowsStepIntoTheSource() {
        val text = "a \$x^2\$ b"
        assertEquals(6, InlineMath.stepInto(text, 7, left = true))
        assertEquals(3, InlineMath.stepInto(text, 2, left = false))
        assertNull(InlineMath.stepInto(text, 4, left = true))
    }

    @Test
    fun aTallFormulaGetsATallerPlaceholderShiftedToItsBaseline() {
        // Measured shape of a body run (16 px text): ascent 1.06 f, descent 5 px, advance 0.26 f.
        val run = PlaceholderRun(ascentSlope = 1.06f, ascentBase = 0f, descentSlope = 0f, descentBase = 5f, advanceSlope = 0.26f)
        val small = run.placeholderFor(MathSize(width = 20f, height = 18f, baseline = 14f), textFontSizePx = 16f)
        assertEquals(16f, small.fontSizePx, "a formula no taller than the text keeps the text's size")
        assertEquals(20f - 0.26f * 16f, small.letterSpacingPx, 0.01f)
        val tall = run.placeholderFor(MathSize(width = 30f, height = 50f, baseline = 30f), textFontSizePx = 16f)
        assertEquals(50f, run.heightAt(tall.fontSizePx), 0.01f)
        // Raised (or lowered) so that the run's ascent is the formula's.
        assertEquals(30f, run.ascentAt(tall.fontSizePx) + tall.baselineShift * tall.fontSizePx, 0.01f)
    }

    @Test
    fun aRunThatBarelyGrowsKeepsAFiniteFontSize() {
        // A fixed line height: the run's height hardly follows its font size (float noise). Dividing by that slope
        // gave font sizes of millions of px and crashed the window ("Can't represent … in Constraints").
        val flat = PlaceholderRun(ascentSlope = 0.00001f, ascentBase = 20f, descentSlope = 0f, descentBase = 6f, advanceSlope = 0.26f)
        assertEquals(24f, flat.placeholderFor(MathSize(width = 30f, height = 50f, baseline = 30f), textFontSizePx = 24f).fontSizePx)
        // A growing run is capped well below anything a layout cannot hold.
        val run = PlaceholderRun(ascentSlope = 1.06f, ascentBase = 0f, descentSlope = 0f, descentBase = 5f, advanceSlope = 0.26f)
        val huge = run.placeholderFor(MathSize(width = 30f, height = 1_000_000f, baseline = 500_000f), textFontSizePx = 16f)
        assertEquals(16f * 12f, huge.fontSizePx)
    }

    @Test
    fun inlineMathRendersAndAClickOpensItsSource() = runComposeUiTest {
        val text = "See \$\\frac{a}{b}\$ here"
        val editor = openEditor(text)
        showEditor(editor)
        onNodeWithText("frac", substring = true).assertDoesNotExist()
        onNodeWithTag(INLINE_MATH_TAG).assertExists()
        onNodeWithTag(INLINE_MATH_TAG).performMouseInput { click(center) }
        waitForIdle()
        assertEquals(editor.blocks.single().id, editor.activeBlockId)
        val closing = text.lastIndexOf('$')
        assertEquals(closing, editor.blockField.selection.start, "the caret at the end of the LaTeX")
        // The caret is inside: the source is shown, no rendered formula in the block.
        onNodeWithTag(INLINE_MATH_TAG).assertDoesNotExist()
        // → leaves it after the closing $: rendered again; ← steps back in before the closing $.
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionRight) }
        waitForIdle()
        assertEquals(closing + 1, editor.blockField.selection.start)
        onNodeWithTag(INLINE_MATH_TAG).assertExists()
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionLeft) }
        waitForIdle()
        assertEquals(closing, editor.blockField.selection.start)
        onNode(isFocused() and hasSetTextAction()).assertTextEquals(text)
    }

    @Test
    fun renderedInlineMathStaysShownWhileTyping() = runComposeUiTest {
        val text = "a \$\\frac{x}{y}\$ b"
        val editor = openEditor(text)
        showEditor(editor)
        onNodeWithText("Header").performClick()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(text.length)) }
        waitForIdle()
        onNodeWithTag(INLINE_MATH_TAG).assertExists()
        // Frame by frame: the field shows each new text a frame before its layout reaches the composition, and the
        // formula used to be dropped (and re-parsed) for that frame: the math typing flicker.
        mainClock.autoAdvance = false
        for (typed in "cde") {
            onNode(isFocused() and hasSetTextAction()).performTextInput(typed.toString())
            repeat(3) {
                mainClock.advanceTimeByFrame()
                onNodeWithTag(INLINE_MATH_TAG).assertExists()
            }
        }
        mainClock.autoAdvance = true
        waitForIdle()
        assertEquals(text + "cde", editor.blockField.text.toString())
    }

    /** Dark pixels in the rendered formula (its ink), white background otherwise. */
    private fun ComposeUiTest.formulaInk(): Int {
        val image = onNodeWithTag(INLINE_MATH_TAG).captureToImage().toPixelMap()
        var ink = 0
        for (x in 0 until image.width) for (y in 0 until image.height) if (image[x, y].luminance() < 0.5f) ink++
        return ink
    }

    @Test
    fun inlineMathIsDrawnInTheFirstFrameWhenTheBlockIsEnteredAndLeft() = runComposeUiTest {
        // The read view and the active block are different composables: the formula used to be parsed again on the
        // switch and was blank for a frame or more (the flicker on entering and leaving the block).
        val text = "a \$\\frac{x}{y}\$ b"
        val editor = openEditor(text, "other")
        showEditor(editor)
        waitForIdle()
        assertTrue(formulaInk() > 0, "rendered while inactive")
        mainClock.autoAdvance = false
        val frames = mutableListOf<String>()
        fun record(label: String) {
            val bounds = onNodeWithTag(INLINE_MATH_TAG).fetchSemanticsNode().boundsInRoot
            frames += "$label ink=${formulaInk()} at=(${bounds.left.toInt()},${bounds.top.toInt()}) ${bounds.width.toInt()}x${bounds.height.toInt()}"
        }
        record("before")
        runOnUiThread { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(text.length)) }
        record("enter+0")
        repeat(4) { mainClock.advanceTimeByFrame(); record("enter+${it + 1}") }
        runOnUiThread { editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(0)) }
        record("leave+0")
        repeat(4) { mainClock.advanceTimeByFrame(); record("leave+${it + 1}") }
        val settled = frames.first()
        assertTrue(frames.all { it.substringAfter(' ') == settled.substringAfter(' ') }, frames.joinToString("\n"))
        mainClock.autoAdvance = true
    }
}
