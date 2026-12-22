package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.settings.CodeTabWidth
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Settings → Editing changes what typing does in a real editor (headless desktop composition over SQLite): smart quotes
 * and dashes, the slash menu, the code-block Tab width; the device preferences reach the editor through
 * [LocalDevicePreferences].
 */
@OptIn(ExperimentalTestApi::class)
class EditorSettingsUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-editor-settings-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private val pageId = PageId.generate()
    private val preferences = DevicePreferences(InMemoryKeyValueStorage())

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(text: String): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        store.writer.submit(
            listOf(
                Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Notes"),
                Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), text),
            ),
        )
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Notes" }, propertiesBackend = StorePageProperties(store))
        val editor = editing.open(pageId)
        withTimeout(5_000) { while (editor.properties?.snapshot == null) delay(5) }
        editor
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState, caret: Int, click: Boolean = true) {
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalDevicePreferences provides preferences) {
                    PageEditor(
                        editor = editor,
                        pageTitle = { "Notes" },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Notes",
                        modifier = Modifier.size(700.dp, 600.dp),
                        header = { Text("Header") },
                    )
                }
            }
        }
        if (click) onNodeWithText(editor.blocks.single().text).performClick()
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(caret)) }
        waitForIdle()
    }

    /** Types [text] one key at a time, as a keyboard does. */
    private fun ComposeUiTest.typeKeys(text: String) {
        for (character in text) {
            onNode(isFocused() and hasSetTextAction()).performTextInput(character.toString())
            waitForIdle()
        }
    }

    private fun ComposeUiTest.fieldText(editor: PageEditorState): String = runOnIdle { editor.blockField.text.toString() }

    @Test
    fun smartQuotesAndDashesAreOnByDefault() = runComposeUiTest {
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" \"Hi\" don't -- 'ok'")
        assertEquals("x “Hi” don’t – ‘ok’", fieldText(editor))
    }

    @Test
    fun turnedOffQuotesStayStraight() = runComposeUiTest {
        preferences.editor.setSmartQuotes(false)
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" \"Hi\" a--b")
        assertEquals("x \"Hi\" a--b", fieldText(editor))
    }

    @Test
    fun quotesInInlineCodeStayStraight() = runComposeUiTest {
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" `say \"hi\"`")
        assertEquals("x `say \"hi\"`", fieldText(editor))
    }

    private fun ComposeUiTest.caret(editor: PageEditorState): Int = runOnIdle { editor.blockField.selection.start }

    @Test
    fun bracketsCloseThemselvesAndTheCloserIsTypedOver() = runComposeUiTest {
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" f(a")
        assertEquals("x f(a)", fieldText(editor))
        assertEquals(5, caret(editor), "the caret stays before the closer")
        typeKeys(")")
        assertEquals("x f(a)", fieldText(editor), "the typed ) moves past the closer")
        assertEquals(6, caret(editor))
        typeKeys(" [b] {c}")
        assertEquals("x f(a) [b] {c}", fieldText(editor))
    }

    @Test
    fun backspaceAfterAnInsertedPairDeletesBoth() = runComposeUiTest {
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" (")
        assertEquals("x ()", fieldText(editor))
        onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals("x ", fieldText(editor))
    }

    @Test
    fun straightQuotesAndBackticksPairWhenSmartQuotesAreOff() = runComposeUiTest {
        preferences.editor.setSmartQuotes(false)
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" \"")
        assertEquals("x \"\"", fieldText(editor))
        typeKeys("hi\" `ls` done")
        assertEquals("x \"hi\" `ls` done", fieldText(editor))
    }

    @Test
    fun withSmartQuotesOnQuotesTurnCurlyAndDontPair() = runComposeUiTest {
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" \"")
        assertEquals("x “", fieldText(editor))
    }

    @Test
    fun turnedOffNothingCloses() = runComposeUiTest {
        preferences.editor.setAutoPair(false)
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" f(a [b")
        assertEquals("x f(a [b", fieldText(editor))
    }

    /** The user's request (2026-11-17): typing the closing marker of a run moves past it instead of doubling it. */
    @Test
    fun typingARunsClosingMarkerMovesPastItWithoutAnUndoStep() = runComposeUiTest {
        val text = "a *it* _u_ **b** __c__ ~~s~~ `k` ***both*** snake_case_name"
        val editor = openEditor(text)
        showEditor(editor, caret = 0, click = false)
        val blockId = runOnIdle { editor.blocks.single().id }
        val runs = listOf("*it*" to "*", "_u_" to "_", "**b**" to "**", "__c__" to "__", "~~s~~" to "~~", "`k`" to "`", "***both***" to "***")
        for ((run, marker) in runs) {
            val closing = text.indexOf(run) + run.length - marker.length
            runOnIdle { editor.activate(blockId, CaretPlacement.AtOffset(closing)) }
            waitForIdle()
            typeKeys(marker)
            assertEquals(text, fieldText(editor), "$run: the closing marker isn't doubled")
            assertEquals(closing + marker.length, caret(editor), "$run: the caret is past the closing marker")
        }
        runOnIdle { assertFalse(editor.canUndo, "only the caret moved: no undo step") }
        typeKeys("!")
        val afterBoth = text.indexOf("***both***") + "***both***".length
        assertEquals(text.substring(0, afterBoth) + "!" + text.substring(afterBoth), fieldText(editor), "typing goes after the run")
        // In the middle of a word an underscore closes nothing, so it is typed.
        val beforeUnderscore = fieldText(editor).lastIndexOf('_')
        runOnIdle { editor.activate(blockId, CaretPlacement.AtOffset(beforeUnderscore)) }
        waitForIdle()
        typeKeys("_")
        assertEquals(true, fieldText(editor).endsWith("snake_case__name"), fieldText(editor))
    }

    @Test
    fun turnedOffAClosingMarkerIsTypedAsUsual() = runComposeUiTest {
        preferences.editor.setAutoPair(false)
        val editor = openEditor("a **b**")
        showEditor(editor, caret = 0, click = false)
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(5)) }
        waitForIdle()
        typeKeys("*")
        assertEquals("a **b***", fieldText(editor))
    }

    @Test
    fun theLinkMenuTriggerTypesAsBefore() = runComposeUiTest {
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" [")
        assertEquals("x []", fieldText(editor))
        typeKeys("[")
        assertEquals("x [[", fieldText(editor), "the second [ takes the first one's closer away")
        runOnIdle { assertEquals(true, editor.inlineMenu != null, "the page picker opened") }
    }

    @Test
    fun withSlashMenusOffASlashStaysText() = runComposeUiTest {
        preferences.editor.setInlineMenus(false)
        val editor = openEditor("x")
        showEditor(editor, caret = 1)
        typeKeys(" /")
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        assertEquals("x /", fieldText(editor))
    }

    @Test
    fun tabInACodeBlockInsertsTheChosenWidth() = runComposeUiTest {
        preferences.editor.setCodeTabWidth(CodeTabWidth.Eight)
        val editor = openEditor("```\nab\n```")
        showEditor(editor, caret = 4, click = false)
        onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        assertEquals("```\n        ab\n```", fieldText(editor))
    }
}
