package io.hiki.app.platform

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.input.TextEditingScope
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.INLINE_MENU_TAG
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.REMIND_POPOVER_TAG
import io.hiki.app.reminders.LocalReminders
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.DateLinks
import io.hiki.core.reminders.ReminderItem
import io.hiki.core.reminders.RemindersResponse
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * Enter and Backspace as iOS delivers them (FieldKeys.kt): as edits on the field's text session, never as key events.
 * [IosKeyboard] sends the edits of Compose's TextInputConnection for UIKit's insertText and deleteBackward.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class AppKeysTextInputTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-ios-keys-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private class IosKeyboard {
        /** Every running text session: a popup's field has one of its own, over the page's. */
        val sessions = ArrayList<PlatformTextInputMethodRequest>()
        val session: PlatformTextInputMethodRequest? get() = sessions.lastOrNull()

        /** How many sessions were started so far, ended ones included. */
        var startedSessions = 0

        private val focused get() = checkNotNull(session) { "No text field has the keyboard" }

        fun backspace() = focused.run {
            if (state.selection.collapsed) edit { deleteSurroundingTextInCodePoints(1, 0) } else edit { commitText("", 0) }
        }

        /** A one-line field runs its keyboard action; others get a line break. */
        fun enter() = focused.run { if (imeOptions.singleLine) onImeAction!!(imeOptions.imeAction) else edit { commitText("\n", 1) } }

        fun type(text: String) = focused.edit { commitText(text, 1) }

        private fun PlatformTextInputMethodRequest.edit(block: TextEditingScope.() -> Unit) = editText(block)
    }

    @Composable
    private fun OnIos(keyboard: IosKeyboard, content: @Composable () -> Unit) {
        val uikit = remember {
            PlatformTextInputInterceptor { request, _ ->
                keyboard.sessions += request
                keyboard.startedSessions++
                try {
                    awaitCancellation()
                } finally {
                    keyboard.sessions -= request
                }
            }
        }
        InterceptPlatformTextInput(uikit) { AppKeysTextInput(content) }
    }

    private fun openEditor(vararg texts: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        var position = FractionalIndex.between(null, null)
        val blocks = texts.map { text ->
            Change.BlockCreate(BlockId.generate(), pageId, position, text).also { position = FractionalIndex.between(position, null) }
        }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + blocks)
        PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" }).open(pageId)
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState, keyboard: IosKeyboard, block: Int, caretAt: Int) {
        setContent {
            HikiTheme(darkTheme = false) {
                OnIos(keyboard) {
                    PageEditor(
                        editor = editor,
                        pageTitle = { "Page" },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Page",
                        modifier = Modifier.size(900.dp, 700.dp),
                        header = { Text("Header") },
                    )
                }
            }
        }
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks[block].id, CaretPlacement.AtOffset(caretAt)) }
        waitForIdle()
    }

    private fun ComposeUiTest.press(action: () -> Unit) {
        runOnIdle(action)
        waitForIdle()
    }

    private fun PageEditorState.texts() = blocks.map { it.text }

    /**
     * A session that ends takes the keyboard from its view 10 ms later unless the next one has started: in an app that
     * lags, the field lost its focus in the middle of a line. So typing must never restart the field's session.
     */
    @Test
    fun typingInALineKeepsTheSession() = runComposeUiTest {
        val editor = openEditor("First")
        val keyboard = IosKeyboard()
        showEditor(editor, keyboard, block = 0, caretAt = 5)
        val startedBefore = keyboard.startedSessions
        val typed = " line, **bold** \$x^2\$ `code` and more"
        for (character in typed) press { keyboard.type(character.toString()) }
        assertEquals("First$typed", editor.blockField.text.toString())
        assertEquals(startedBefore, keyboard.startedSessions, "Typing restarted the text input session")
    }

    @Test
    fun typingInTheTitleKeepsTheSession() = runComposeUiTest {
        val editor = openEditor("First")
        val keyboard = IosKeyboard()
        showEditor(editor, keyboard, block = 0, caretAt = 5)
        runOnIdle { editor.focusTarget!!.focusTitle() }
        waitForIdle()
        val startedBefore = keyboard.startedSessions
        for (character in " of notes") press { keyboard.type(character.toString()) }
        assertEquals("Page of notes", editor.titleField.text.toString())
        assertEquals(startedBefore, keyboard.startedSessions, "Typing restarted the text input session")
    }

    @Test
    fun typingInATableCellKeepsTheSession() = runComposeUiTest {
        val editor = openEditor("| A | B |\n| --- | --- |\n| one | two |", "After")
        val keyboard = IosKeyboard()
        showEditor(editor, keyboard, block = 1, caretAt = 0)
        onNodeWithText("one").performClick()
        waitForIdle()
        val startedBefore = keyboard.startedSessions
        for (character in " \$x\$ more") press { keyboard.type(character.toString()) }
        assertTrue("\$x\$ more" in keyboard.session!!.state.text)
        assertEquals(startedBefore, keyboard.startedSessions, "Typing restarted the text input session")
    }

    @Test
    fun backspaceInAnEmptyBlockDeletesItAndGoesUp() = runComposeUiTest {
        val editor = openEditor("First", "")
        val keyboard = IosKeyboard()
        showEditor(editor, keyboard, block = 1, caretAt = 0)
        press { keyboard.backspace() }
        assertEquals(listOf("First"), editor.texts())
        // The keyboard goes on in the block above, at its end, and ordinary Backspace still deletes a character.
        press { keyboard.type("!") }
        assertEquals("First!", editor.blockField.text.toString())
        press { keyboard.backspace() }
        press { keyboard.backspace() }
        assertEquals("Firs", editor.blockField.text.toString())
    }

    @Test
    fun backspaceAtTheStartMergesAndEnterSplits() = runComposeUiTest {
        val editor = openEditor("First", "Second")
        val keyboard = IosKeyboard()
        showEditor(editor, keyboard, block = 1, caretAt = 0)
        press { keyboard.backspace() }
        assertEquals(listOf("FirstSecond"), editor.texts())
        press { keyboard.enter() }
        assertEquals(listOf("First", "Second"), editor.texts())
        // The keyboard sees the new block's text once the key is over.
        assertEquals("Second", keyboard.session!!.state.text)
    }

    @Test
    fun enterPicksTheTypedDateAndBackspaceStaysInTheField() = runComposeUiTest {
        val editor = openEditor("Call him ")
        val keyboard = IosKeyboard()
        showEditor(editor, keyboard, block = 0, caretAt = 9)
        press { keyboard.type("/date") }
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        press { keyboard.enter() }
        onNodeWithTag(REMIND_POPOVER_TAG).assertExists()
        onNodeWithTag("remind-when").assert(isFocused())
        waitUntil(timeoutMillis = 5_000) { keyboard.session?.imeOptions?.singleLine == true }
        press { keyboard.type("24 dec 155") }
        press { keyboard.backspace() }
        onNodeWithTag("remind-parsed").assertExists()
        press { keyboard.enter() }
        onNodeWithTag(REMIND_POPOVER_TAG).assertDoesNotExist()
        val link = DateLinks.spansIn(editor.blocks.single().text).single().second
        assertEquals(listOf(12, 24, 15), listOf(link.month, link.day, link.hour))
    }

    @Test
    fun handlersGetTheKeyFromTheOutsideInUntilOneTakesIt() = runComposeUiTest {
        val keyboard = IosKeyboard()
        val seen = ArrayList<String>()
        var innerTakes = false
        setContent {
            OnIos(keyboard) {
                Box(Modifier.onPreviewKeyEvent { seen += "outer"; false }) {
                    val state = rememberTextFieldState("ab")
                    BasicTextField(
                        state,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        modifier = Modifier.testTag("field").onPreviewKeyEvent { seen += "first"; false }.onPreviewKeyEvent { event ->
                            seen += if (event.key == Key.Backspace) "backspace" else "enter"
                            innerTakes
                        },
                    )
                }
            }
        }
        onNodeWithTag("field").performClick()
        press { keyboard.backspace() }
        assertEquals(listOf("outer", "first", "backspace"), seen)
        assertEquals(1, keyboard.session!!.state.text.length, "nobody took it: the field deletes")
        seen.clear()
        innerTakes = true
        press { keyboard.enter() }
        press { keyboard.backspace() }
        assertEquals(listOf("outer", "first", "enter", "outer", "first", "backspace"), seen)
        assertEquals(1, keyboard.session!!.state.text.length)
    }
}
