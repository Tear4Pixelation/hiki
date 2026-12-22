package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.asAwtTransferable
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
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
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A clipboard of the test's own (the system clipboard is shared and may be missing on a headless machine). */
@OptIn(ExperimentalComposeUiApi::class)
private class MathRecordingClipboard : Clipboard {
    var entry: ClipEntry? = null

    val text: String? get() = entry?.asAwtTransferable?.getTransferData(DataFlavor.stringFlavor) as? String

    override suspend fun getClipEntry(): ClipEntry? = entry

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        entry = clipEntry
    }

    override val nativeClipboard: NativeClipboard get() = this
}

/**
 * Starting a math block by typing after `$$` (with the Enter hint before), and copying a selection with inline math: the
 * raw `$…$` goes to the clipboard, not the field's one-space placeholders (docs/ui-math.md).
 */
@OptIn(ExperimentalTestApi::class)
class MathTypingAndCopyUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-math-typing-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null
    private val clipboard = MathRecordingClipboard()

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun ComposeUiTest.editBlock(text: String, caret: Int): PageEditorState {
        val editor = runBlocking {
            val openedStore = openDesktopStore(dataDirectory).also { store = it }
            val pageId = PageId.generate()
            openedStore.writer.submit(
                listOf(
                    Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"),
                    Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), text),
                ),
            )
            PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" }).open(pageId)
        }
        setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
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
        }
        waitForIdle()
        onNodeWithText("Header").performClick()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(caret)) }
        waitForIdle()
        return editor
    }

    @Test
    fun typingAfterDollarsStartsTheMathBlockAndHidesThem() = runComposeUiTest {
        val editor = editBlock("", caret = 0)
        val field = onNode(isFocused() and hasSetTextAction())
        field.performTextInput("$")
        field.performTextInput("$")
        waitForIdle()
        onNodeWithContentDescription("Press Enter to start a math block").assertExists()
        field.performTextInput("x")
        waitForIdle()
        assertEquals("$$\nx\n$$", editor.blocks.single().text)
        assertEquals(4, editor.blockField.selection.start, "the caret after the typed x")
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("x")
        onNodeWithContentDescription("Press Enter to start a math block").assertDoesNotExist()
    }

    @Test
    fun copyTakesInlineMathAsItsSource() = runComposeUiTest {
        val text = "a \$x^2\$ b \$y\$ c"
        val editor = editBlock(text, caret = 0)
        runOnIdle { editor.blockField.edit { selection = TextRange(0, text.length) } }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
        waitForIdle()
        runOnIdle { assertEquals(text, clipboard.text) }
        assertEquals(text, editor.blocks.single().text, "copy changes nothing")
    }
}
