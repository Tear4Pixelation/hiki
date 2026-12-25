package io.hiki.app.editor.spelling

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import io.hiki.app.editor.PAGE_TITLE_TAG
import io.hiki.app.images.IMAGE_ALT_FIELD_TAG
import io.hiki.app.images.IMAGE_CAPTION_TAG
import io.hiki.app.spelling.FakeSpellEngine
import io.hiki.app.ui.menu.CONTEXT_MENU_TAG
import io.hiki.core.find.FindUnitKey
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Spelling in the page's title and in image captions (docs/ui-spelling.md), with a fake engine. */
@OptIn(ExperimentalTestApi::class)
class SpellingPlainTextUiTest {
    private val page = SpellingPageFixture(FakeSpellEngine())

    @AfterTest
    fun cleanUp() = page.close()

    private fun ComposeUiTest.press(key: Key, control: Boolean = false) {
        onNode(isFocused()).performKeyInput { if (control) withKeyDown(Key.CtrlLeft) { pressKey(key) } else pressKey(key) }
        page.settle(this)
    }

    private fun ComposeUiTest.count(tag: String) = onAllNodesWithTag(tag).fetchSemanticsNodes().size

    private fun keys() = page.spelling.session.pageIssues.value.map { it.key }

    private fun title() = page.editor.titleField.text.toString()

    /** Clicks the middle of [word] in the text with [tag]. */
    private fun ComposeUiTest.clickWord(tag: String, word: String) {
        val layouts = ArrayList<TextLayoutResult>()
        val node = onNodeWithTag(tag)
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val start = layouts.first().layoutInput.text.text.indexOf(word)
        val first = layouts.first().getBoundingBox(start)
        val last = layouts.first().getBoundingBox(start + word.length - 1)
        node.performMouseInput { click(Offset((first.left + last.right) / 2f, (first.top + first.bottom) / 2f)) }
        page.settle(this)
    }

    @Test
    fun aClickInTheTitleOpensTheCorrectionsAndOneUndoTakesThemBack() = runComposeUiTest {
        page.title = "Ein wrng Titel"
        page.open("gut")
        page.show(this)
        assertEquals(listOf<FindUnitKey>(FindUnitKey.Title), runOnIdle { keys() })
        clickWord(PAGE_TITLE_TAG, "wrng")
        assertEquals(1, count(CONTEXT_MENU_TAG))
        press(Key.Enter)
        val corrected = runOnIdle { title() }
        assertTrue("wrng" !in corrected && corrected.startsWith("Ein ") && corrected.endsWith(" Titel"), corrected)
        assertTrue(runOnIdle { page.editor.titleFocused }, "the caret stays in the title")
        assertEquals(TextRange(corrected.length - " Titel".length), runOnIdle { page.editor.titleField.selection })
        assertEquals(0, count(CONTEXT_MENU_TAG))
        runOnIdle { runBlocking { page.editor.undo() } }
        page.settle(this)
        assertEquals("Ein wrng Titel", runOnIdle { title() })
    }

    @Test
    fun theChipIsUnderTheWordOfTheTitle() = runComposeUiTest {
        page.title = "Ein wrng Titel"
        page.open("gut")
        page.show(this)
        runOnIdle { page.editor.focusTitleAt(6) }
        page.settle(this)
        assertEquals(1, count(SpellingTestTags.CHIP))
        val layouts = ArrayList<TextLayoutResult>()
        val titleNode = onNodeWithTag(PAGE_TITLE_TAG)
        titleNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val bounds = titleNode.fetchSemanticsNode().boundsInRoot
        val word = layouts.first().getBoundingBox(4).left + layouts.first().getBoundingBox(7).right
        val chip = onNodeWithTag(SpellingTestTags.CHIP).fetchSemanticsNode().boundsInRoot
        assertTrue(abs(bounds.left + word / 2f - chip.center.x) < 2f, "$chip is centred to the word")
        assertTrue(chip.top > bounds.top + layouts.first().getLineBaseline(0), "$chip is below the word")
    }

    @Test
    fun aWordJustTypedInTheTitleIsLeftAlone() = runComposeUiTest {
        page.title = "Ein"
        page.open("gut")
        page.show(this)
        runOnIdle { page.editor.focusTitleAt(3) }
        page.settle(this)
        onNode(isFocused()).performTextInput(" wrng")
        page.settle(this)
        assertEquals(emptyList(), runOnIdle { keys() })
        onNode(isFocused()).performTextInput(" x")
        page.settle(this)
        assertEquals(listOf<FindUnitKey>(FindUnitKey.Title), runOnIdle { keys() })
    }

    @Test
    fun theShortcutGoesFromTheTitleToTheCaptionAndRound() = runComposeUiTest {
        page.title = "Ein wrng Titel"
        page.open("gut", IMAGE)
        page.show(this)
        runOnIdle { page.editor.focusTitleAt(0) }
        page.settle(this)
        press(Key.Period, control = true)
        assertEquals(FindUnitKey.Title, runOnIdle { page.spelling.opened?.key })
        press(Key.Period, control = true)
        assertEquals(FindUnitKey.ImageCaption(page.editor.blocks[1].id), runOnIdle { page.spelling.opened?.key })
        assertEquals(1, count(IMAGE_ALT_FIELD_TAG))
        press(Key.Period, control = true)
        assertEquals(FindUnitKey.Title, runOnIdle { page.spelling.opened?.key })
    }

    @Test
    fun aClickOnACaptionsWordEditsItAndOffersItsCorrections() = runComposeUiTest {
        page.open("gut", IMAGE)
        page.show(this)
        clickWord(IMAGE_CAPTION_TAG, "wrng")
        assertEquals(1, count(IMAGE_ALT_FIELD_TAG))
        assertEquals(1, count(CONTEXT_MENU_TAG))
        press(Key.Enter)
        assertEquals(1, count(IMAGE_ALT_FIELD_TAG), "Enter took the correction and didn't end the editing")
        assertEquals(IMAGE, runOnIdle { page.textOf(1) }, "written when the editing ends")
        press(Key.Enter)
        val text = runOnIdle { page.textOf(1) }
        assertTrue("wrng" !in text && text.startsWith("![Ein ") && text.endsWith(" \\[Bild\\]](https://example.com/bild.png){height=200}"), text)
    }

    @Test
    fun theSidebarCorrectsACaptionThatIsNotEdited() = runComposeUiTest {
        page.open("gut", IMAGE)
        page.show(this)
        runOnIdle {
            val entry = page.spelling.session.pageIssues.value.single()
            assertTrue(page.spelling.correct(entry.key, entry.issue, "richtig"))
        }
        page.settle(this)
        assertEquals(IMAGE.replace("wrng", "richtig"), runOnIdle { page.textOf(1) })
        assertEquals(0, count(IMAGE_ALT_FIELD_TAG))
        runOnIdle { runBlocking { page.editor.undo() } }
        page.settle(this)
        assertEquals(IMAGE, runOnIdle { page.textOf(1) })
    }

    private companion object {
        const val IMAGE = "![Ein wrng \\[Bild\\]](https://example.com/bild.png){height=200}"
    }
}
