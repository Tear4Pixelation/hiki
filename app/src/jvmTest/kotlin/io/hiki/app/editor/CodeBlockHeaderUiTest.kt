package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.platform.asAwtTransferable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import io.hiki.app.settings.EditorSettings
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
import kotlin.test.assertFalse

/** A clipboard of the test's own (the system clipboard is shared and may be missing on a headless machine). */
@OptIn(ExperimentalComposeUiApi::class)
private class RecordingClipboard : Clipboard {
    var entry: ClipEntry? = null

    val text: String? get() = entry?.asAwtTransferable?.getTransferData(DataFlavor.stringFlavor) as? String

    override suspend fun getClipEntry(): ClipEntry? = entry

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        entry = clipEntry
    }

    override val nativeClipboard: NativeClipboard get() = this
}

/**
 * A code block's header (docs/editor.md §1, "Code block header"): the language and a copy button above the code, in
 * both states; while editing, the fences are hidden, the caret stays in the code and the language is a field.
 */
@OptIn(ExperimentalTestApi::class)
class CodeBlockHeaderUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-code-header-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null
    private val clipboard = RecordingClipboard()

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(text: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        val block = Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), text)
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"), block))
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" })
        editing.open(pageId)
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState) {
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
    }

    private fun ComposeUiTest.activate(editor: PageEditorState, offset: Int) {
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(offset)) }
        waitForIdle()
    }

    private fun ComposeUiTest.codeField() = onNode(isFocused() and hasSetTextAction())

    @Test
    fun theCopyButtonCopiesTheCodeWithoutFencesInBothStates() = runComposeUiTest {
        val editor = openEditor("```kotlin\nval answer = 42\n```")
        showEditor(editor)
        // The language starts where the code starts (both 16 dp into their segments).
        val languageStart = onNodeWithText("kotlin").getBoundsInRoot().left
        val codeStart = onNodeWithText("val answer = 42").getBoundsInRoot().left
        println("language start $languageStart, code start $codeStart")
        assertEquals(codeStart.value, languageStart.value, 0.01f)
        onNodeWithContentDescription("Copy code").performClick()
        waitForIdle()
        assertEquals("val answer = 42", clipboard.text)
        // The press on the button does not start editing the block.
        assertEquals(null, editor.activeBlockId)
        onNodeWithContentDescription("Copied").assertExists()

        clipboard.entry = null
        activate(editor, 12)
        onNodeWithTag("copy-code").performClick()
        waitForIdle()
        assertEquals("val answer = 42", clipboard.text)
    }

    @Test
    fun whileEditingTheCaretStaysInTheCodeAndTheFencesCannotBeBroken() = runComposeUiTest {
        val editor = openEditor("```kotlin\nval answer = 42\n```")
        showEditor(editor)
        // Offset 0 is on the hidden opening fence: the caret goes to the code's start.
        activate(editor, 0)
        assertEquals(TextRange(10), editor.blockField.selection)
        codeField().performTextInput("x")
        waitForIdle()
        assertEquals("```kotlin\nxval answer = 42\n```", editor.blockField.text.toString())
        // Backspace at the code's start keeps the fence (no merge with a block above either).
        runOnIdle { editor.blockField.edit { selection = TextRange(10) } }
        codeField().performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals("```kotlin\nxval answer = 42\n```", editor.blockField.text.toString())
        // The end of the block is the code's end.
        runOnIdle { editor.blockField.edit { selection = TextRange(editor.blockField.text.length) } }
        waitForIdle()
        runOnIdle { editor.syncFromField() }
        assertEquals(TextRange(26), editor.blockField.selection)
    }

    @Test
    fun theLanguageFieldWritesTheFenceAndShiftTabReachesIt() = runComposeUiTest {
        val editor = openEditor("```kotlin\nval answer = 42\n```")
        showEditor(editor)
        activate(editor, 12)
        codeField().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        waitForIdle()
        val language = onNodeWithTag("code-language")
        language.assertIsFocused()
        language.performTextReplacement("python")
        waitForIdle()
        assertEquals("```python\nval answer = 42\n```", editor.blockField.text.toString())
        // Esc goes back to the code, the block still being edited.
        language.performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(editor.blocks.single().id, editor.activeBlockId)
        assertFalse(editor.blockField.text.contains("kotlin"))
        codeField().assertExists()
    }

    @Test
    fun typingWorksInAnEmptyCodeBlock() = runComposeUiTest {
        val editor = openEditor("```\n```")
        showEditor(editor)
        activate(editor, 0)
        // The caret set inside the hidden opening fence, next to both fences (the code is empty).
        codeField().performTextInputSelection(TextRange(0))
        codeField().performTextInput("x")
        waitForIdle()
        // Typed, on a line of its own between the fences.
        assertEquals("```\nx\n```", editor.blockField.text.toString())
        codeField().performTextInput("y")
        waitForIdle()
        assertEquals("```\nxy\n```", editor.blockField.text.toString())
        assertEquals(TextRange(6), editor.blockField.selection)
        // An input method rewriting the whole visible text: the code changes, the fences stay.
        codeField().performTextReplacement("z")
        waitForIdle()
        assertEquals("```\nz\n```", editor.blockField.text.toString())
    }

    /** The real input path with "Close brackets and quotes" on (the default; the tests' Plain settings turn it off). */
    @Test
    fun threeBacktickTapsWithAutoPairLeaveNoStrayBacktick() = runComposeUiTest {
        val editor = openEditor("")
        editor.settings = EditorSettings()
        showEditor(editor)
        activate(editor, 0)
        val expectedTexts = listOf("``", "``", "```")
        for (tap in 0 until 3) {
            codeField().performTextInput("`")
            waitForIdle()
            println("tap ${tap + 1}: '${editor.blockField.text}' caret ${editor.blockField.selection}")
            assertEquals(expectedTexts[tap], editor.blockField.text.toString(), "after tap ${tap + 1}")
            assertEquals(TextRange(tap + 1), editor.blockField.selection, "caret after tap ${tap + 1}")
        }
        assertEquals(listOf("```"), editor.blocks.map { it.text })
    }

    /** Three backtick taps with "Close brackets and quotes" on, after [start]: exactly ``` more, caret behind it. */
    private fun threeTapsLeaveExactlyAFence(start: String, smartQuotes: Boolean, inlineMenus: Boolean) = runComposeUiTest {
        val editor = openEditor(start)
        editor.settings = EditorSettings(smartQuotes = smartQuotes, inlineMenus = inlineMenus, autoPair = true)
        showEditor(editor)
        activate(editor, start.length)
        repeat(3) {
            codeField().performTextInput("`")
            waitForIdle()
        }
        assertEquals(start + "```", editor.blockField.text.toString(), "smartQuotes=$smartQuotes inlineMenus=$inlineMenus start='$start'")
        assertEquals(TextRange(start.length + 3), editor.blockField.selection)
    }

    @Test
    fun threeBacktickTapsInAnEmptyParagraphInEverySettingCombination() {
        // One test body per combination would reopen the store; the settings only matter to the typing rules.
        threeTapsLeaveExactlyAFence("", smartQuotes = true, inlineMenus = true)
    }

    @Test
    fun threeBacktickTapsWithSmartQuotesAndMenusOff() = threeTapsLeaveExactlyAFence("", smartQuotes = false, inlineMenus = false)

    @Test
    fun threeBacktickTapsAfterText() = threeTapsLeaveExactlyAFence("say ", smartQuotes = true, inlineMenus = true)

    @Test
    fun threeBacktickTapsOnALineOfItsOwn() = threeTapsLeaveExactlyAFence("a\n", smartQuotes = true, inlineMenus = false)

    @Test
    fun threeBackticksAndEnterMakeACodeBlockToTypeIn() = runComposeUiTest {
        val editor = openEditor("")
        showEditor(editor)
        activate(editor, 0)
        repeat(3) {
            codeField().performTextInput("`")
            waitForIdle()
        }
        assertEquals("```", editor.blockField.text.toString())
        assertEquals(TextRange(3), editor.blockField.selection)
        codeField().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("```\n\n```", editor.blockField.text.toString())
        codeField().performTextInputSelection(TextRange(0))
        codeField().performTextInput("a")
        waitForIdle()
        codeField().performTextInput("b")
        waitForIdle()
        assertEquals("```\nab\n```", editor.blockField.text.toString())
    }

    @Test
    fun typingAtTheStartAndEndOfExistingCodeAfterATouchTap() = runComposeUiTest {
        val editor = openEditor("```kotlin\nab\n```")
        showEditor(editor)
        // A touch tap on the code activates the block (as on an iPad).
        onNodeWithText("ab").performTouchInput { click(centerLeft) }
        waitForIdle()
        assertEquals(editor.blocks.single().id, editor.activeBlockId)
        // Raw 0 is inside the hidden opening fence: the caret lands at the code's start.
        codeField().performTextInputSelection(TextRange(0))
        codeField().performTextInput("x")
        waitForIdle()
        assertEquals("```kotlin\nxab\n```", editor.blockField.text.toString())
        // The code's end, right before the hidden closing fence.
        codeField().performTextInputSelection(TextRange(13))
        codeField().performTextInput("y")
        waitForIdle()
        assertEquals("```kotlin\nxaby\n```", editor.blockField.text.toString())
        assertEquals(TextRange(14), editor.blockField.selection)
    }
}
