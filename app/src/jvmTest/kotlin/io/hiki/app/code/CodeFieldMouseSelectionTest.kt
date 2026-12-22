package io.hiki.app.code

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.tripleClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The code field behaves like a normal text field with the mouse (roadmap "Code editor text field behavior"): press and
 * drag selects, double-click selects an identifier, triple-click a line, shift-click extends. Each gesture starts on an
 * unfocused, unhovered field, as a user's does.
 */
@OptIn(ExperimentalTestApi::class)
class CodeFieldMouseSelectionTest {
    private val language = AppLanguage
    private val context = CodeTestSchema.context()

    private fun ComposeUiTest.showField(text: String, multiline: Boolean = true): HikiCodeFieldState {
        val state = HikiCodeFieldState(text)
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.padding(16.dp)) {
                    HikiCodeField(state, language, context, Modifier.width(500.dp), multiline = multiline, label = "Query")
                }
            }
        }
        waitForIdle()
        return state
    }

    private fun ComposeUiTest.layout(): TextLayoutResult {
        val results = ArrayList<TextLayoutResult>()
        onNodeWithTag(CODE_FIELD_TAG).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.first()
    }

    /** A point just inside the start of the character at [offset] (its caret position is [offset]). */
    private fun ComposeUiTest.before(offset: Int): Offset {
        val box = layout().getBoundingBox(offset)
        return Offset(box.left + 1f, box.center.y)
    }

    /** The middle of the character at [offset]. */
    private fun ComposeUiTest.inside(offset: Int): Offset = layout().getBoundingBox(offset).center

    @Test
    fun pressAndDragSelectsARange() = runComposeUiTest {
        val state = showField("pages(Assessment).count()")
        val start = before(0)
        val end = before(5)
        onNodeWithTag(CODE_FIELD_TAG).performMouseInput {
            moveTo(start)
            press()
            for (step in 1..10) moveTo(start + (end - start) * (step / 10f))
            release()
        }
        waitForIdle()
        assertEquals(TextRange(0, 5), state.textFieldState.selection)
    }

    @Test
    fun doubleClickSelectsAnIdentifier() = runComposeUiTest {
        val state = showField("pages(Assessment).count()")
        onNodeWithTag(CODE_FIELD_TAG).performMouseInput { doubleClick(inside(9)) }
        waitForIdle()
        assertEquals(TextRange(6, 16), state.textFieldState.selection)
    }

    @Test
    fun tripleClickSelectsTheLine() = runComposeUiTest {
        val text = "pages(Assessment)\n.count()"
        val state = showField(text)
        onNodeWithTag(CODE_FIELD_TAG).performMouseInput { tripleClick(inside(3)) }
        waitForIdle()
        val selection = state.textFieldState.selection
        assertEquals(0, selection.min)
        assertEquals("pages(Assessment)", text.substring(selection.min, selection.max).trimEnd())
    }

    @Test
    fun shiftClickExtendsTheSelection() = runComposeUiTest {
        val state = showField("pages(Assessment).count()")
        onNodeWithTag(CODE_FIELD_TAG).performMouseInput { click(before(6)) }
        waitForIdle()
        assertEquals(TextRange(6), state.textFieldState.selection)
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { keyDown(Key.ShiftLeft) }
        onNodeWithTag(CODE_FIELD_TAG).performMouseInput { click(before(16)) }
        onNodeWithTag(CODE_FIELD_TAG).performKeyInput { keyUp(Key.ShiftLeft) }
        waitForIdle()
        assertEquals(TextRange(6, 16), state.textFieldState.selection)
    }
}
