package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import io.hiki.app.comments.CommentAuthor
import io.hiki.app.comments.CommentRights
import io.hiki.app.comments.CommentTarget
import io.hiki.app.comments.CommentsGeometry
import io.hiki.app.comments.CommentsLane
import io.hiki.app.comments.PageComments
import io.hiki.app.comments.StubCommentsRepository
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.UserId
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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The editor's read-only mode (no Edit on the page: Can comment, Can view, View as): text can be selected, copied and
 * commented on, callouts fold; no input path changes anything — keys, typing, IME and the web's input (the input
 * transformation), paste and cut, the context menu, block drag, the formatting bar, undo and redo, and the operation
 * pipeline as the last line.
 */
@OptIn(ExperimentalTestApi::class)
class ReadOnlyEditorUiTest {
    private val dataDirectory = File("build/test-tmp/read-only-editor-${System.nanoTime()}").apply { mkdirs() }
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private val pageId = PageId.generate()
    private val original = listOf("Bring hand lenses and maps", "- [ ] Book the bus", "Third block")

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(texts: List<String> = original): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        var position: FractionalIndex? = null
        val blocks = texts.map { blockText ->
            val next = FractionalIndex.between(position, null)
            position = next
            Change.BlockCreate(BlockId.generate(), pageId, next, blockText)
        }
        store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Trip")) + blocks)
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Trip" }, propertiesBackend = StorePageProperties(store))
        val editor = editing.open(pageId)
        withTimeout(5_000) { while (editor.blocks.size < texts.size) delay(5) }
        editor
    }

    /** Shows [editor] read only; with [canComment], a Can comment user's comments (the stub). */
    private fun ComposeUiTest.show(editor: PageEditorState, canComment: Boolean = false): () -> PageComments? {
        var shown: PageComments? = null
        runOnIdle { editor.readOnly = true }
        setContent {
            HikiTheme(darkTheme = false) {
                val scope = rememberCoroutineScope()
                val comments = if (!canComment) {
                    null
                } else {
                    remember {
                        val repository = StubCommentsRepository(
                            me = CommentAuthor("u-cara", "Cara"),
                            rightsOf = { CommentRights(UserId("u-cara"), "Cara", canComment = true, canEdit = false, fullAccess = false) },
                        )
                        PageComments(pageId, repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Trip" }).also { shown = it }
                    }
                }
                if (comments != null) LaunchedEffect(comments) { comments.collect() }
                PageEditor(
                    editor = editor,
                    pageTitle = { null },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Trip",
                    modifier = Modifier.size(900.dp, 600.dp),
                    header = { Text("Header") },
                    comments = comments,
                    commentsLayout = comments?.let { CommentsGeometry(16.dp, 300.dp, 584.dp, CommentsLane.Cards) },
                )
            }
        }
        waitForIdle()
        return { shown }
    }

    private fun ComposeUiTest.caretIn(editor: PageEditorState, index: Int, offset: Int) {
        runOnIdle { editor.activate(editor.blocks[index].id, CaretPlacement.AtOffset(offset)) }
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { runOnIdle { editor.activeBlockId == editor.blocks[index].id } }
    }

    private fun ComposeUiTest.select(editor: PageEditorState, start: Int, end: Int) {
        runOnIdle {
            editor.blockField.edit { selection = TextRange(start, end) }
            editor.syncFromField()
        }
        waitForIdle()
    }

    private fun ComposeUiTest.texts(editor: PageEditorState): List<String> = runOnIdle { editor.blocks.map { it.text } }

    /** What the store holds for the page (nothing written behind the editor's back). */
    private fun storedTexts(): List<String> = runBlocking {
        delay(150)
        store.loadBlocks(pageId).map { it.text }
    }

    private fun ComposeUiTest.press(key: Key, modifier: Key? = null) {
        onRoot().performKeyInput { if (modifier != null) withKeyDown(modifier) { pressKey(key) } else pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.onRoot() = onNode(isFocused())

    @Test
    fun typingAndEditingKeysChangeNothing() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        caretIn(editor, 0, 5)
        // The block's field is read only: it has no text input, so typing reaches nothing.
        assertTrue(onAllNodes(isFocused() and hasSetTextAction()).fetchSemanticsNodes().isEmpty())
        press(Key.A)
        press(Key.Enter)
        press(Key.Tab)
        press(Key.B, Key.CtrlLeft)
        press(Key.D, Key.CtrlLeft)
        caretIn(editor, 1, 0)
        press(Key.Backspace)
        caretIn(editor, 0, original[0].length)
        press(Key.Delete)
        assertEquals(original, texts(editor))
        assertEquals(original, storedTexts())
    }

    @Test
    fun theInputTransformationRevertsImeAndWebInput() = runComposeUiTest {
        // The second line of defence: input that reaches the field another way (an IME commit, the web's whole-block
        // replace) goes through the block's input transformation, which reverts it while read only.
        val editor = openEditor()
        runOnIdle { editor.readOnly = true }
        caretIn(editor, 0, 0)
        setContent {
            HikiTheme(darkTheme = false) {
                BasicTextField(state = editor.blockField, inputTransformation = editor.blockInputTransformation, modifier = Modifier.testTag("raw-field"))
            }
        }
        onNodeWithTag("raw-field").performTextInput("Typed by an IME ")
        waitForIdle()
        assertEquals(original[0], runOnIdle { editor.blockField.text.toString() })
        assertEquals(original, storedTexts())
    }

    @Test
    fun pasteCutAndCommandsAreRefused() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        caretIn(editor, 0, 0)
        select(editor, 0, 5)
        runOnIdle {
            editor.paste("pasted")
            editor.pasteText("pasted\n\nblocks")
            editor.deleteSelection()
            editor.replaceSelection("x")
            editor.toggleFormat(io.hiki.core.editing.InlineFormat.Bold)
            editor.setBlockKind(io.hiki.core.markdown.BlockKind.Heading2)
            editor.insertBlockAbove(editor.blocks[0].id)
            assertNull(editor.deleteBlock(editor.blocks[2].id))
            assertFalse(editor.duplicateBlock(editor.blocks[0].id))
            // Dropped pages and images.
            editor.insertPageLinks(io.hiki.core.editing.Caret(editor.blocks[0].id, 0), listOf(PageId.generate() to "Other"))
            assertNull(editor.insertImageBlocks(listOf("![a](b.png)"), PageEditorState.ImageInsertTarget.After(editor.blocks[0].id)))
            // A checkbox is not toggled.
            assertFalse(editor.toggleCheckbox(editor.blocks[1].id))
        }
        waitForIdle()
        assertEquals(original, texts(editor))
        assertEquals(original, storedTexts())
    }

    @Test
    fun blocksDontMoveAndThePipelineSendsNothing() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        runOnIdle {
            editor.moveBlock(editor.blocks[0].id, 3)
            assertNull(editor.submitPropertyChanges(listOf(Change.PageRename(pageId, "Renamed"))))
            assertNull(editor.submitDatabaseChanges(listOf(Change.PageRename(pageId, "Renamed"))))
        }
        waitForIdle()
        assertEquals(original, texts(editor))
        assertEquals("Trip", runBlocking { store.loadEveryPage().first { it.id == pageId }.title })
    }

    @Test
    fun undoAndRedoChangeNothing() = runComposeUiTest {
        val editor = openEditor()
        // An edit made while the page could still be edited…
        runOnIdle { editor.editActiveText { it } }
        caretIn(editor, 2, 0)
        runOnIdle { editor.pasteText("Before ") }
        waitUntil(timeoutMillis = 5_000) { storedTexts()[2] == "Before Third block" }
        // …stays once the page is read only.
        show(editor)
        caretIn(editor, 2, 0)
        press(Key.Z, Key.CtrlLeft)
        assertEquals(HistoryOutcome.Nothing, runBlocking { editor.undo() })
        assertEquals(HistoryOutcome.Nothing, runBlocking { editor.redo() })
        assertEquals("Before Third block", storedTexts()[2])
    }

    @Test
    fun theContextMenuAndTheBarOfferOnlyReading() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        caretIn(editor, 0, 0)
        select(editor, 0, 5)
        // The bar: Copy only for Can view.
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasContentDescription("Copy")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(onAllNodes(hasContentDescription("Bold")).fetchSemanticsNodes().isEmpty())
        // The context menu (Shift+F10): Copy, Select all, Copy link; nothing that edits.
        press(Key.F10, Key.ShiftLeft)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Copy link")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(onAllNodes(hasText("Select all")).fetchSemanticsNodes().isNotEmpty())
        for (editing in listOf("Cut", "Paste", "Turn into", "Delete block", "Duplicate", "Add block above")) {
            assertTrue(onAllNodes(hasText(editing)).fetchSemanticsNodes().isEmpty(), "$editing must not be offered")
        }
    }

    @Test
    fun aCommenterSelectsTextAndComments() = runComposeUiTest {
        val editor = openEditor()
        val comments = show(editor, canComment = true)
        waitUntil(timeoutMillis = 5_000) { comments()?.rights != null }
        caretIn(editor, 0, 0)
        select(editor, 6, 17)
        // The commenter's bar: Comment and Copy.
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("bar-comment")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("bar-comment").performClick()
        waitForIdle()
        val target = comments()!!.draft?.target
        assertEquals(CommentTarget.Text(editor.blocks[0].id, 6, 17), target)
        runOnIdle { comments()!!.cancelDraft() }
        // The shortcut too, and the selection is still the user's.
        caretIn(editor, 0, 0)
        select(editor, 0, 5)
        onRoot().performKeyInput { withKeyDown(Key.CtrlLeft) { withKeyDown(Key.ShiftLeft) { pressKey(Key.M) } } }
        waitForIdle()
        assertEquals(CommentTarget.Text(editor.blocks[0].id, 0, 5), comments()!!.draft?.target)
        assertEquals(original, texts(editor))
    }

    @Test
    fun theCalloutMenuOffersOnlyThisViewersFolding() = runComposeUiTest {
        val editor = openEditor(listOf("> [!tip]+ Packing", "> Lenses", "After"))
        show(editor)
        onNodeWithTag(CALLOUT_ICON_TAG).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("callout-menu-read-only-fold")).fetchSemanticsNodes().isNotEmpty() }
        for (editing in listOf("Note", "Important", "Warning", "Caution", "Not foldable", "Remove callout", "Delete callout")) {
            assertTrue(onAllNodes(hasText(editing)).fetchSemanticsNodes().isEmpty(), "$editing must not be offered")
        }
        onNodeWithTag("callout-menu-read-only-fold").performClick()
        waitForIdle()
        assertTrue(runOnIdle { editor.calloutAt(0)?.let(editor::isCollapsed) } == true)
        assertEquals(listOf("> [!tip]+ Packing", "> Lenses", "After"), storedTexts())
    }

    @Test
    fun thePropertiesOfferNothingToAdd() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        // A page without properties: no "Add type", "Add property", "Add tags" chips, only the gap.
        waitForIdle()
        assertTrue(onAllNodes(hasTestTag(io.hiki.app.properties.PropertiesTestTags.EMPTY_CHIPS)).fetchSemanticsNodes().isEmpty())
        // The same page editable offers them (on hover or title focus; composed either way).
        runOnIdle { editor.readOnly = false }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(io.hiki.app.properties.PropertiesTestTags.EMPTY_CHIPS)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun calloutsStillFold() = runComposeUiTest {
        val editor = openEditor(listOf("> [!note]+ Packing", "> Lenses", "After"))
        show(editor)
        val header = runOnIdle { editor.blocks[0].id }
        val before = runOnIdle { editor.calloutAt(0)?.let(editor::isCollapsed) }
        runOnIdle { editor.toggleFold(header) }
        waitForIdle()
        assertEquals(before?.not(), runOnIdle { editor.calloutAt(0)?.let(editor::isCollapsed) })
        assertEquals(listOf("> [!note]+ Packing", "> Lenses", "After"), storedTexts())
    }

}
