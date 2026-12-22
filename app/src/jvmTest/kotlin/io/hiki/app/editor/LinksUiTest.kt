package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.StorePageProperties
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Links as atomic items in a real editor (docs/links.md, approved mockup Protiki/links/links.html): the caret skips a
 * link, Shift+arrows select it whole, Backspace selects then deletes, the popover edits text (custom vs. default),
 * Esc closes without saving, Ctrl+K, and a URL pasted over selected text.
 */
@OptIn(ExperimentalTestApi::class)
class LinksUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-links-ui-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private val pageId = PageId.generate()
    private val planId = PageId.generate()
    private val titles = mapOf(pageId to "Notes", planId to "Plan")
    private val link = "[Plan](hiki:page/${planId.value})"
    private val text = "See $link now"
    private val linkStart = 4
    private val linkEnd = linkStart + link.length

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(vararg texts: String): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        var position: FractionalIndex? = null
        val blocks = texts.map { blockText ->
            val next = FractionalIndex.between(position, null)
            position = next
            Change.BlockCreate(BlockId.generate(), pageId, next, blockText)
        }
        store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Notes")) + blocks)
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { id -> titles[id] }, propertiesBackend = StorePageProperties(store))
        val editor = editing.open(pageId)
        withTimeout(5_000) { while (editor.blocks.size < texts.size) delay(5) }
        editor
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState, caret: Int) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { id -> titles[id] },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = listOf(LinkablePage(planId, "Plan")),
                    storedTitle = "Notes",
                    modifier = Modifier.size(800.dp, 600.dp),
                    header = { Text("Header") },
                )
            }
        }
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(caret)) }
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(isFocused() and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.field() = onNode(isFocused() and hasSetTextAction())

    private fun ComposeUiTest.selection(editor: PageEditorState): Pair<Int, Int> = runOnIdle { editor.blockField.selection.let { it.min to it.max } }

    private fun ComposeUiTest.firstText(editor: PageEditorState): String = runOnIdle { editor.blocks[0].text }

    private fun ComposeUiTest.press(key: Key, shift: Boolean = false) {
        field().performKeyInput { if (shift) withKeyDown(Key.ShiftLeft) { pressKey(key) } else pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.select(editor: PageEditorState, start: Int, end: Int) {
        runOnIdle {
            editor.blockField.edit { selection = TextRange(start, end) }
            editor.syncFromField()
        }
        waitForIdle()
    }

    @Test
    fun arrowKeysSkipALinkAndShiftArrowsSelectItWhole() = runComposeUiTest {
        val editor = openEditor(text)
        showEditor(editor, linkStart)
        press(Key.DirectionRight)
        assertEquals(linkEnd to linkEnd, selection(editor))
        press(Key.DirectionLeft)
        assertEquals(linkStart to linkStart, selection(editor))
        press(Key.DirectionRight, shift = true)
        assertEquals(linkStart to linkEnd, selection(editor))
        assertNotNull(runOnIdle { editor.selectedLink() })
        // The field shows the title with an icon slot, never the raw id.
        val shown = ChippedText.forField(text, hiddenPrefix = 0, values = null, linkTitle = { id -> titles[id] })
        val output = buildString {
            var cursor = 0
            for (replacement in shown.map.replacements) {
                append(text, cursor, replacement.start)
                append(shown.textFor(replacement))
                cursor = replacement.end
            }
            append(text, cursor, text.length)
        }
        assertEquals("See ${PlacedLink.ICON_SLOT}Plan now", output)
    }

    @Test
    fun backspaceSelectsALinkThenDeletesIt() = runComposeUiTest {
        val editor = openEditor(text)
        showEditor(editor, linkEnd)
        press(Key.Backspace)
        assertEquals(text, firstText(editor))
        assertEquals(linkStart to linkEnd, selection(editor))
        press(Key.Backspace)
        assertEquals("See  now", firstText(editor))
        // Delete before it: the same two steps.
        runOnIdle { runBlocking { editor.undo() } }
        waitForIdle()
        assertEquals(text, firstText(editor))
        select(editor, linkStart, linkStart)
        press(Key.Delete)
        assertEquals(linkStart to linkEnd, selection(editor))
        press(Key.Delete)
        assertEquals("See  now", firstText(editor))
    }

    @Test
    fun enterOnASelectedLinkOpensThePopoverAndDoneWritesCustomOrDefaultText() = runComposeUiTest {
        val editor = openEditor(text)
        showEditor(editor, linkStart)
        press(Key.DirectionRight, shift = true)
        press(Key.Enter)
        assertNotNull(runOnIdle { editor.openLink })
        onNodeWithTag(LINK_POPOVER_TAG).assertExists()
        onNodeWithTag(LINK_TEXT_FIELD_TAG).performTextReplacement("the plan")
        onNodeWithTag(LINK_DONE_TAG).performClick()
        waitForIdle()
        assertNull(runOnIdle { editor.openLink })
        val custom = "[the plan](hiki:page/${planId.value} \"custom\")"
        assertEquals("See $custom now", firstText(editor))
        // Typed back to exactly the title: a default link again.
        val customLink = runOnIdle { EditorLinks.of(editor.blocks[0].text).single() }
        runOnIdle { editor.openLinkPopover(editor.blocks[0].id, customLink) }
        waitForIdle()
        onNodeWithTag(LINK_TEXT_FIELD_TAG).performTextReplacement("Plan")
        onNodeWithTag(LINK_DONE_TAG).performClick()
        waitForIdle()
        assertEquals(text, firstText(editor))
    }

    @Test
    fun escapeClosesThePopoverWithoutSaving() = runComposeUiTest {
        val editor = openEditor(text)
        showEditor(editor, linkStart)
        val placed = runOnIdle { EditorLinks.of(editor.blocks[0].text).single() }
        runOnIdle { editor.openLinkPopover(editor.blocks[0].id, placed) }
        waitForIdle()
        onNodeWithTag(LINK_TEXT_FIELD_TAG).performTextReplacement("something else")
        onNodeWithTag(LINK_TEXT_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertNull(runOnIdle { editor.openLink })
        assertEquals(text, firstText(editor))
    }

    @Test
    fun removeLinkKeepsItsShownText() = runComposeUiTest {
        val editor = openEditor(text)
        showEditor(editor, linkStart)
        val placed = runOnIdle { EditorLinks.of(editor.blocks[0].text).single() }
        runOnIdle { editor.openLinkPopover(editor.blocks[0].id, placed) }
        waitForIdle()
        onNodeWithTag(LINK_REMOVE_TAG).performClick()
        waitForIdle()
        assertEquals("See Plan now", firstText(editor))
    }

    @Test
    fun ctrlKOpensThePickerForSelectedTextAndThePopoverForASelectedLink() = runComposeUiTest {
        val editor = openEditor("Read the docs", text)
        showEditor(editor, 0)
        // No selection: not the editor's (the shell's search opens).
        assertFalse(runOnIdle { editor.linkShortcut() })
        select(editor, 9, 13)
        field().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.K) } }
        waitForIdle()
        assertTrue(runOnIdle { editor.isLinkPickerOpen })
        // Picking the page links the selected text with it as custom text.
        runOnIdle {
            editor.closeLinkPicker()
            editor.linkSelection(planId, "Plan")
        }
        waitForIdle()
        assertEquals("Read the [docs](hiki:page/${planId.value} \"custom\")", firstText(editor))
        // A selected link: its popover.
        val linkInText = runOnIdle { EditorLinks.of(editor.blocks[0].text).single() }
        select(editor, linkInText.raw.start, linkInText.raw.end)
        field().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.K) } }
        waitForIdle()
        assertNotNull(runOnIdle { editor.openLink })
    }

    @Test
    fun pastingAUrlOverSelectedTextMakesALink() = runComposeUiTest {
        val editor = openEditor("Read the Kotlin docs today")
        showEditor(editor, 0)
        select(editor, 9, 20)
        field().performTextInput("https://kotlinlang.org/docs/")
        waitForIdle()
        val linked = "Read the [Kotlin docs](https://kotlinlang.org/docs/) today"
        // In the same edit as the paste: the field has it at once, and the caret is after the link.
        assertEquals(linked, runOnIdle { editor.blockField.text.toString() })
        assertEquals(linked.length - " today".length to linked.length - " today".length, selection(editor))
        runOnIdle { runBlocking { editor.flush() } }
        assertEquals(linked, firstText(editor))
        // Over nothing selected a URL is just text (a bare URL).
        val length = runOnIdle { editor.blockField.text.length }
        select(editor, length, length)
        field().performTextInput(" www.example.com")
        waitForIdle()
        assertEquals("Read the [Kotlin docs](https://kotlinlang.org/docs/) today www.example.com", runOnIdle { editor.blockField.text.toString() })
    }

    @Test
    fun aCopiedPageLinkPastesBackAsALink() = runComposeUiTest {
        val editor = openEditor("Before ")
        showEditor(editor, 7)
        val copiedDefault = EditorLinks.copiedPageLink(planId, "Plan", pageTitle = "Plan", fallbackLabel = "Plan")
        val copiedCustom = EditorLinks.copiedPageLink(planId, "the plan", pageTitle = "Plan", fallbackLabel = "Plan")
        runOnIdle { editor.pasteText(copiedDefault) }
        waitForIdle()
        runOnIdle { editor.pasteText(" and $copiedCustom") }
        waitForIdle()
        runOnIdle { runBlocking { editor.flush() } }
        assertEquals("Before $link and [the plan](hiki:page/${planId.value} \"custom\")", firstText(editor))
        val pasted = EditorLinks.of(firstText(editor)).mapNotNull { it.pageLinkInfo() }
        assertEquals(listOf(false, true), pasted.map { it.custom })
        assertEquals(listOf(planId, planId), pasted.map { it.target })
    }
}
