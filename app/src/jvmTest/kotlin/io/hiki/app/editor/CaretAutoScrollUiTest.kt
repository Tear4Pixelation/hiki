package io.hiki.app.editor

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.markdown.BlockKind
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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keys that move the caret down near the bottom scroll the page so [CARET_MARGIN_LINES] body lines stay below the
 * caret (CaretAutoScroll): Enter after Enter, ↓ through a block taller than the page, and nothing when the user had
 * scrolled the caret out of view.
 */
@OptIn(ExperimentalTestApi::class)
class CaretAutoScrollUiTest {
    private val dataDirectory: File = File("build/test-tmp").apply { mkdirs() }.let { kotlin.io.path.createTempDirectory(it.toPath(), "hiki-autoscroll-test").toFile() }
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(texts: List<String>): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates)
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" })
        editing.open(pageId)
    }

    /** The editor at 600 × 400 dp; returns the margin kept below the caret, in pixels. */
    private fun ComposeUiTest.showEditor(editor: PageEditorState, listState: LazyListState): () -> Float {
        var margin = 0f
        setContent {
            HikiTheme(darkTheme = false) {
                val lineHeight = rememberMarkdownStyles().textStyleFor(BlockKind.Paragraph).lineHeight
                margin = with(LocalDensity.current) { CARET_MARGIN_LINES * lineHeight.toPx() }
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Page",
                    modifier = Modifier.size(600.dp, 400.dp).testTag(TAG),
                    header = { Text("Header") },
                    listState = listState,
                )
            }
        }
        return { margin }
    }

    /** The caret's top and bottom in the root, from the focused field's text layout. */
    private fun ComposeUiTest.caretInRoot(): Pair<Float, Float> {
        val node = onNode(isFocused() and hasSetTextAction()).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val layout = layouts.first()
        val selection = node.config[SemanticsProperties.TextSelectionRange]
        val caret = layout.getCursorRect(selection.end.coerceIn(0, layout.layoutInput.text.length))
        return node.positionInRoot.y + caret.top to node.positionInRoot.y + caret.bottom
    }

    private fun ComposeUiTest.editorBottom(): Float = onNodeWithTag(TAG).fetchSemanticsNode().boundsInRoot.bottom

    private fun ComposeUiTest.assertMarginKept(margin: Float, step: String) {
        val (top, bottom) = caretInRoot()
        val limit = editorBottom() - margin
        assertTrue(bottom <= limit + TOLERANCE, "$step: caret bottom $bottom below ${editorBottom()} − margin $margin")
        assertTrue(top >= 0f, "$step: caret top $top above the editor")
    }

    @Test
    fun enterNearTheBottomKeepsTheMarginBelowTheCaret() = runComposeUiTest {
        val editor = openEditor((1..6).map { "line $it" })
        val listState = LazyListState()
        val margin = showEditor(editor, listState)
        onNodeWithText("line 6").performClick()
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.MoveEnd) }
        repeat(16) { step ->
            onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertMarginKept(margin(), "Enter ${step + 1}")
        }
        assertTrue(listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0, "the page never scrolled")
    }

    @Test
    fun arrowDownThroughABlockTallerThanThePageKeepsTheMargin() = runComposeUiTest {
        val tall = (1..90).joinToString(" ") { "word$it lorem ipsum" }
        val editor = openEditor(listOf("intro", tall))
        val listState = LazyListState()
        val margin = showEditor(editor, listState)
        onNodeWithText("intro").performClick()
        waitForIdle()
        var deepest = 0f
        repeat(30) { step ->
            onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
            assertMarginKept(margin(), "↓ ${step + 1}")
            val node = onNode(isFocused() and hasSetTextAction()).fetchSemanticsNode()
            deepest = maxOf(deepest, caretInRoot().second - node.positionInRoot.y)
        }
        assertEquals(tall, runOnIdle { editor.blockField.text.toString() })
        assertTrue(deepest > editorBottom(), "the caret never went further down its block than the page is tall ($deepest)")
    }

    @Test
    fun noMarginScrollWhenTheUserScrolledTheCaretOutOfView() = runComposeUiTest {
        val wrapped = (1..30).joinToString(" ") { "word$it lorem" }
        val editor = openEditor((1..16).map { "line $it" } + wrapped + (17..30).map { "line $it" })
        val listState = LazyListState()
        val margin = showEditor(editor, listState)
        onNodeWithText("line 1").performClick()
        waitForIdle()
        // Into the wrapped block's first line (the page scrolls along).
        repeat(16) {
            onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
        }
        assertEquals(wrapped, runOnIdle { editor.blockField.text.toString() })
        // The user scrolls back up to the top: the caret's block is below the page now.
        runOnIdle { listState.dispatchRawDelta(-5000f) }
        waitForIdle()
        val scrolledTo = runOnIdle { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
        assertEquals(0 to 0, scrolledTo, "not back at the top")
        assertTrue(caretInRoot().first > editorBottom(), "the caret should be out of view")
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        // The text field itself may reveal the caret at the very bottom (Compose's own bring-into-view); the margin is
        // not added: the caret was out of view when the key went down.
        val caretBottom = caretInRoot().second
        assertTrue(caretBottom > editorBottom() - margin() + TOLERANCE, "the margin was added although the user had scrolled away (caret bottom $caretBottom)")
    }

    private companion object {
        const val TAG = "caret-autoscroll-editor"
        const val TOLERANCE = 2f
    }
}
