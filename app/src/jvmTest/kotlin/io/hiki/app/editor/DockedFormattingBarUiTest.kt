package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.editing.SlashCommandGroup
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The bar docked on touch (docs/ui-formatting-bar.md "Docked on touch"): two pages, Indent, + and the keyboard button. */
@OptIn(ExperimentalTestApi::class)
class DockedFormattingBarUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-docked-bar-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    /** A page with [texts], the last block tapped and the caret at its end. */
    private fun ComposeUiTest.showPage(vararg texts: String, width: Dp = 375.dp): PageEditorState {
        val editor = runBlocking {
            val openedStore = openDesktopStore(dataDirectory).also { store = it }
            val pageId = PageId.generate()
            var position: FractionalIndex? = null
            val changes = texts.map { text ->
                val next = FractionalIndex.between(position, null).also { position = it }
                Change.BlockCreate(BlockId.generate(), pageId, next, text)
            }
            openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + changes)
            PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" }).open(pageId)
        }
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = listOf(LinkablePage(PageId.generate(), "Other page")),
                    storedTitle = "Page",
                    modifier = Modifier.size(width, 700.dp),
                    header = {},
                )
            }
        }
        waitForIdle()
        // A touch anywhere switches the editor to its docked bar.
        onNodeWithText("Page").performTouchInput { click(center) }
        settle()
        runOnIdle { editor.activate(editor.blocks.last().id, CaretPlacement.AtOffset(editor.blocks.last().text.length)) }
        settle()
        return editor
    }

    private fun ComposeUiTest.settle() {
        waitForIdle()
        mainClock.advanceTimeBy(1_000)
        Thread.sleep(300)
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
    }

    private fun ComposeUiTest.tap(tag: String) {
        onNodeWithTag(tag).performTouchInput { click(center) }
        settle()
    }

    private fun ComposeUiTest.tapText(text: String) {
        onNodeWithText(text).performTouchInput { click(center) }
        settle()
    }

    @Test
    fun bothPagesFitAPhoneAndKeepTheOtherButtonsInPlace() = runComposeUiTest {
        showPage("Hello")
        for (description in listOf("Turn into", "Bold", "Italic", "Link to page")) {
            onNodeWithContentDescription(description, useUnmergedTree = true).assertExists()
        }
        val insertBefore = onNodeWithTag(DOCKED_INSERT_TAG).getUnclippedBoundsInRoot()
        val keyboardBefore = onNodeWithTag(DOCKED_KEYBOARD_TAG).getUnclippedBoundsInRoot()
        assertTrue(keyboardBefore.right <= 375.dp - 8.dp, "ends at ${keyboardBefore.right}")
        assertTrue(insertBefore.right <= keyboardBefore.left, "Hide keyboard is the last button")

        tap(DOCKED_NEXT_TAG)
        for (description in listOf("Indent", "Undo", "More")) {
            onNodeWithContentDescription(description, useUnmergedTree = true).assertExists()
        }
        onNodeWithContentDescription("Bold", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(insertBefore, onNodeWithTag(DOCKED_INSERT_TAG).getUnclippedBoundsInRoot())

        tap(DOCKED_BACK_TAG)
        onNodeWithContentDescription("Bold", useUnmergedTree = true).assertExists()
    }

    @Test
    fun aTabletShowsEverythingInOneBar() = runComposeUiTest {
        showPage("Hello", width = 800.dp)
        onNodeWithTag(DOCKED_NEXT_TAG).assertDoesNotExist()
        for (description in listOf("Bold", "Italic", "Strikethrough", "Inline code", "Link to page", "Indent", "More", "Insert")) {
            onNodeWithContentDescription(description, useUnmergedTree = true).assertExists()
        }
    }

    @Test
    fun indentIsOneTapUntilTheBlockIsIndentedThenAMenuThatStays() = runComposeUiTest {
        val editor = showPage("- one", "- two", "- three")
        tap(DOCKED_NEXT_TAG)
        val widthBefore = onNodeWithTag(DOCKED_INDENT_TAG).getUnclippedBoundsInRoot().let { it.right - it.left }
        assertFalse(editor.isIndented)
        tap(DOCKED_INDENT_TAG)
        assertEquals("  - three", editor.blocks.last().text)
        assertTrue(editor.isIndented)
        assertEquals(widthBefore, onNodeWithTag(DOCKED_INDENT_TAG).getUnclippedBoundsInRoot().let { it.right - it.left })

        tap(DOCKED_INDENT_TAG)
        assertEquals("  - three", editor.blocks.last().text, "now the tap opens the menu")
        tapText("Outdent")
        assertEquals("- three", editor.blocks.last().text)
        onNodeWithText("Outdent").assertExists()
        tapText("Indent")
        assertEquals("  - three", editor.blocks.last().text)
        onNodeWithText("Outdent").assertExists()
    }

    @Test
    fun aBlockInAQuoteCountsAsIndentedACalloutsHeaderDoesNot() = runComposeUiTest {
        val editor = showPage("> [!NOTE] Title", "> inside", "after")
        assertFalse(editor.isIndented)
        runOnIdle { editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(0)) }
        assertTrue(editor.isIndented)
        runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(0)) }
        assertFalse(editor.isIndented)
    }

    @Test
    fun insertFiltersInItsOwnFieldAndWritesNothingIntoThePage() = runComposeUiTest {
        val editor = showPage("Hello")
        tap(DOCKED_INSERT_TAG)
        val menu = onNodeWithTag(INSERT_MENU_TAG).getUnclippedBoundsInRoot()
        assertTrue(menu.bottom <= onNodeWithTag(DOCKED_INSERT_TAG).getUnclippedBoundsInRoot().top, "above the bar")
        assertTrue(menu.top >= 0.dp && menu.right <= 367.dp && menu.right - menu.left == 240.dp, "$menu")
        assertEquals(SlashCommandGroup.Insert, editor.insertMenuEntries("").first().slashGroup)

        onNodeWithTag(INSERT_MENU_FIELD_TAG).requestFocus()
        onNodeWithTag(INSERT_MENU_FIELD_TAG).performTextInput("divi")
        settle()
        onNodeWithText("Heading 1").assertDoesNotExist()
        assertEquals("Hello", editor.blocks.single().text)
        tapText("Divider")
        onNodeWithTag(INSERT_MENU_TAG).assertDoesNotExist()
        assertEquals(listOf("Hello", "---"), editor.blocks.map { it.text }.take(2))
    }

    @Test
    fun insertGoesToTheCaretAndTurnsTheBlock() = runComposeUiTest {
        val editor = showPage("Hello")
        tap(DOCKED_INSERT_TAG)
        onNodeWithTag(INSERT_MENU_FIELD_TAG).requestFocus()
        onNodeWithTag(INSERT_MENU_FIELD_TAG).performTextInput("heading 2")
        settle()
        tapText("Heading 2")
        assertEquals("## Hello", editor.blocks.single().text)
        assertEquals(editor.blocks.single().id, editor.activeBlockId)
        assertEquals("## Hello".length, editor.blockField.selection.start)
    }

    @Test
    fun aTapElsewhereClosesInsert() = runComposeUiTest {
        val editor = showPage("Hello")
        tap(DOCKED_INSERT_TAG)
        onNodeWithTag(INSERT_MENU_TAG).assertExists()
        // On + itself: the tap closes the menu and doesn't open it again.
        val plus = onNodeWithTag(DOCKED_INSERT_TAG).getUnclippedBoundsInRoot()
        onNodeWithTag(INSERT_MENU_SCRIM_TAG).performTouchInput { click(androidx.compose.ui.geometry.Offset(plus.left.toPx() + 20f, plus.top.toPx() + 20f)) }
        settle()
        onNodeWithTag(INSERT_MENU_TAG).assertDoesNotExist()
        assertEquals("Hello", editor.blocks.single().text)
    }

    @Test
    fun theOtherMenusOpenAboveTheBar() = runComposeUiTest {
        showPage("Hello")
        val barTop = onNodeWithTag(DOCKED_INSERT_TAG).getUnclippedBoundsInRoot().top
        onNodeWithContentDescription("Turn into", useUnmergedTree = true).performTouchInput { click(center) }
        settle()
        assertTrue(onNodeWithText("Math block").getUnclippedBoundsInRoot().bottom <= barTop)
    }
}
