package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.model.BlockId
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The editor in a real (headless desktop) composition: clicking a block, or Enter, focuses the new field, and the field
 * draws a caret in the theme's primary colour, in light and dark. The caret used to be missing because the field was
 * focused before BasicTextField collected its interactions (FocusReplayingInteractionSource).
 */
@OptIn(ExperimentalTestApi::class)
class PageEditorCaretTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-caret-test").toFile()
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
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates)
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" })
        editing.open(pageId)
    }

    @Test
    fun theFocusedFieldDrawsTheCaretLight() = caretIsShown(darkTheme = false)

    @Test
    fun theFocusedFieldDrawsTheCaretDark() = caretIsShown(darkTheme = true)

    private fun caretIsShown(darkTheme: Boolean) = runComposeUiTest {
        val editor = openEditor("first block", "second block")
        var primary = Color.Unspecified
        setContent {
            HikiTheme(darkTheme = darkTheme) {
                primary = MaterialTheme.colorScheme.primary
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Page",
                    modifier = Modifier.size(600.dp, 400.dp).testTag(EDITOR_TAG),
                    header = { Text("Header") },
                )
            }
        }
        onNodeWithText("second block").performClick()
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("second block")
        assertTrue(caretPixels(primary) > 0, "no caret after clicking a block (dark theme: $darkTheme)")

        // Enter moves editing to a new block: a new field, focused while it is first composed.
        mainClock.autoAdvance = true
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("")
        assertTrue(caretPixels(primary) > 0, "no caret in the block Enter created (dark theme: $darkTheme)")
    }

    /** The inline title shows its caret when clicked, and when ↑ on the first block's first line moves into it. */
    @Test
    fun theTitleDrawsTheCaret() = runComposeUiTest {
        val editor = openEditor("first block", "second block")
        var primary = Color.Unspecified
        setContent {
            HikiTheme(darkTheme = false) {
                primary = MaterialTheme.colorScheme.primary
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Page",
                    modifier = Modifier.size(600.dp, 400.dp).testTag(EDITOR_TAG),
                    header = { Text("Header") },
                )
            }
        }
        onNodeWithText("Page").performClick()
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("Page")
        assertTrue(caretPixels(primary) > 0, "no caret after clicking the title")

        mainClock.autoAdvance = true
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("first block")
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionUp) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("Page")
        assertTrue(caretPixels(primary) > 0, "no caret after ↑ into the title")

        // Emptying the title shows the placeholder and keeps the field (focus and caret).
        mainClock.autoAdvance = true
        onNode(isFocused()).performKeyInput {
            pressKey(Key.MoveEnd)
            repeat(4) { pressKey(Key.Backspace) }
        }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("")
        assertTrue(caretPixels(primary) > 0, "no caret in the emptied title")
    }

    /** The most caret-coloured pixels in one frame over a whole blink period (500 ms on, 500 ms off). */
    private fun ComposeUiTest.caretPixels(caretColor: Color): Int {
        mainClock.autoAdvance = false
        return (0 until 12).maxOf {
            mainClock.advanceTimeBy(100)
            val pixels = onNodeWithTag(EDITOR_TAG).captureToImage().toPixelMap()
            var count = 0
            for (x in 0 until pixels.width) {
                for (y in 0 until pixels.height) {
                    if (pixels[x, y].isCloseTo(caretColor)) count++
                }
            }
            count
        }
    }

    private fun Color.isCloseTo(other: Color): Boolean =
        abs(red - other.red) < 0.04f && abs(green - other.green) < 0.04f && abs(blue - other.blue) < 0.04f

    private companion object {
        const val EDITOR_TAG = "editor"
    }
}
