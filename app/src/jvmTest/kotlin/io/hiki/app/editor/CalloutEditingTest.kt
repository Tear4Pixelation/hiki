package io.hiki.app.editor

import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.editing.Caret
import io.hiki.core.editing.InlineMenuKind
import io.hiki.core.editing.InlineTrigger
import io.hiki.core.markdown.CalloutFold
import io.hiki.core.markdown.CalloutType
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoScope
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import androidx.compose.ui.text.TextRange as FieldRange

/**
 * The editor's quote and callout commands (docs/callouts.md §3; approved mockup Protiki/callouts/callouts.html) on a
 * real store: Backspace at a title, Shift+Tab / Tab, folding, the icon menu, `/note`.
 */
class CalloutEditingTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-callout-test").toFile()
    private val openStores = ArrayList<HikiStore>()
    private val pageId = PageId.generate()

    @AfterTest
    fun cleanUp() {
        runBlocking { openStores.forEach { store -> runCatching { store.close() } } }
        dataDirectory.deleteRecursively()
    }

    private class Fixture(val undoManager: UndoManager, val editor: PageEditorState) {
        val texts: List<String> get() = editor.blocks.map { it.text }
    }

    private suspend fun TestScope.openEditor(vararg texts: String): Fixture {
        val store = openDesktopStore(dataDirectory).also(openStores::add)
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        assertIs<SubmitResult.Committed>(
            store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates),
        )
        val undoManager = UndoManager()
        val editing = PageEditing(HikiEditorStore(store), undoManager, backgroundScope, pageTitle = { "Page" }, nowMillis = { testScheduler.currentTime })
        return Fixture(undoManager, editing.open(pageId))
    }

    private fun PageEditorState.block(index: Int): Block = blocks[index]

    private fun PageEditorState.type(text: String) {
        val selection = blockField.selection
        blockField.edit {
            replace(selection.min, selection.max, text)
            this.selection = FieldRange(selection.min + text.length)
        }
        syncFromField()
    }

    private suspend fun TestScope.settle(editor: PageEditorState) {
        testScheduler.runCurrent()
        editor.flush()
        testScheduler.runCurrent()
    }

    @Test
    fun backspaceAtTheStartOfATitleRemovesTheCalloutInOneUndoStep() = runTest {
        val fixture = openEditor("> [!NOTE] Title", "> body", "> - item", "after")
        val editor = fixture.editor
        // The caret can't go into the hidden marker: offset 0 lands at the title's start.
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        assertEquals("> [!NOTE] ".length, editor.blockField.selection.start)
        assertTrue(editor.backspaceAtStart())
        assertEquals(listOf("Title", "body", "- item", "after"), fixture.texts)
        settle(editor)
        assertEquals(1, fixture.undoManager.undoGroups(UndoScope.OnPage(pageId)).size)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("> [!NOTE] Title", "> body", "> - item", "after"), fixture.texts)
    }

    @Test
    fun backspaceAtTheStartOfTheFirstBodyLineMovesToTheTitle() = runTest {
        val fixture = openEditor("> [!TIP] Title", "> body")
        val editor = fixture.editor
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(2))
        assertTrue(editor.backspaceAtStart())
        assertEquals(listOf("> [!TIP] Title", "> body"), fixture.texts)
        assertEquals(Caret(editor.block(0).id, "> [!TIP] Title".length), editor.caret)
    }

    @Test
    fun shiftTabInTheMiddleTakesTheBlockAndEverythingAfterItOut() = runTest {
        val fixture = openEditor("> [!NOTE]", "> one", "> two", "> three", "after")
        val editor = fixture.editor
        editor.activate(editor.block(2).id, CaretPlacement.AtOffset(4))
        assertTrue(editor.indent(outdent = true))
        assertEquals(listOf("> [!NOTE]", "> one", "two", "three", "after"), fixture.texts)
        assertEquals(Caret(editor.block(2).id, 2), editor.caret, "the caret keeps its place in the text")
    }

    @Test
    fun shiftTabOnALevelZeroListItemLeavesButNestedItemsOutdentFirst() = runTest {
        val fixture = openEditor("> - one", ">   - nested", "> - two")
        val editor = fixture.editor
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(6))
        editor.indent(outdent = true)
        assertEquals(listOf("> - one", "> - nested", "> - two"), fixture.texts, "list levels first")
        editor.indent(outdent = true)
        assertEquals(listOf("> - one", "- nested", "- two"), fixture.texts)
    }

    @Test
    fun shiftTabOnANestedHeaderTakesItsCalloutOut() = runTest {
        val fixture = openEditor("> [!NOTE]", "> > [!TIP] inner", "> > body", "> rest")
        val editor = fixture.editor
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(16))
        editor.indent(outdent = true)
        assertEquals(listOf("> [!NOTE]", "> [!TIP] inner", "> body", "rest"), fixture.texts)
    }

    @Test
    fun tabMovesABlockIntoTheCalloutAboveAndOpensIt() = runTest {
        val fixture = openEditor("> [!NOTE]- Folded", "> body", "below")
        val editor = fixture.editor
        val header = editor.calloutAt(0)!!
        assertTrue(editor.isCollapsed(header))
        assertTrue(editor.isHidden(1))
        editor.activate(editor.block(2).id, CaretPlacement.AtOffset(5))
        editor.indent(outdent = false)
        assertEquals(listOf("> [!NOTE]- Folded", "> body", "> below"), fixture.texts)
        assertFalse(editor.isCollapsed(editor.calloutAt(0)!!), "a collapsed callout opens")
        assertFalse(editor.isHidden(2))
    }

    @Test
    fun foldingIsPerViewerAndMovesTheCaretOutOfTheBody() = runTest {
        val fixture = openEditor("> [!NOTE]+ Title", "> body", "after")
        val editor = fixture.editor
        assertFalse(editor.isHidden(1))
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(4))
        editor.toggleFold(editor.block(0).id)
        assertTrue(editor.isHidden(1))
        assertFalse(editor.isHidden(2))
        assertEquals(Caret(editor.block(0).id, "> [!NOTE]+ Title".length), editor.caret)
        assertEquals(listOf("> [!NOTE]+ Title", "> body", "after"), fixture.texts, "nothing is written")
        // → at the end of the title skips the folded body.
        assertTrue(editor.moveHorizontally(left = false))
        assertEquals(editor.block(2).id, editor.activeBlockId)
    }

    @Test
    fun warningsAndNotFoldableCalloutsNeverFold() = runTest {
        val fixture = openEditor("> [!WARNING]- Careful", "> body", "> [!NOTE] Plain", "> body")
        val editor = fixture.editor
        assertFalse(editor.isFoldable(editor.calloutAt(0)!!))
        editor.toggleFold(editor.block(0).id)
        editor.toggleFold(editor.block(2).id)
        assertFalse(editor.isHidden(1))
        assertFalse(editor.isHidden(3))
    }

    @Test
    fun theIconMenuWritesTypeAndFold() = runTest {
        val fixture = openEditor("> [!NOTE] Title", "> body")
        val editor = fixture.editor
        val headerId = editor.block(0).id
        editor.setCalloutFold(headerId, CalloutFold.Collapsed)
        assertEquals("> [!NOTE]- Title", editor.block(0).text)
        assertTrue(editor.isHidden(1))
        editor.setCalloutType(headerId, CalloutType.Warning)
        assertEquals("> [!WARNING] Title", editor.block(0).text, "the fold marker goes for WARNING")
        assertFalse(editor.isHidden(1))
        editor.removeCallout(headerId)
        assertEquals(listOf("Title", "body"), fixture.texts)
    }

    @Test
    fun deleteCalloutRemovesHeaderAndBody() = runTest {
        val fixture = openEditor("before", "> [!TIP] Title", "> body", "after")
        val editor = fixture.editor
        editor.deleteCallout(editor.block(1).id)
        assertEquals(listOf("before", "after"), fixture.texts)
    }

    @Test
    fun enterInACollapsedTitleOpensTheCalloutAndStartsTheBody() = runTest {
        val fixture = openEditor("> [!NOTE]- Title", "> body")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset("> [!NOTE]- Title".length))
        editor.enter()
        assertFalse(editor.isCollapsed(editor.calloutAt(0)!!))
        assertEquals(listOf("> [!NOTE]- Title", "> ", "> body"), fixture.texts)
        assertEquals(Caret(editor.block(1).id, 2), editor.caret)
    }

    @Test
    fun slashNoteMakesACalloutWithTheCaretInItsBody() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        editor.type("/note")
        val menu = editor.inlineMenu
        assertEquals(InlineMenuType.Slash, menu?.type)
        val entry = editor.inlineMenuEntries.first()
        assertEquals(InlineMenuEntry.AppCommand(AppSlashCommand.CalloutNote), entry)
        editor.chooseInlineMenuEntry(entry)
        assertEquals(listOf("> [!NOTE]", "> "), fixture.texts)
        assertEquals(Caret(editor.block(1).id, 2), editor.caret)
        settle(editor)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf(""), fixture.texts, "one undo step with the typed trigger")
    }

    @Test
    fun slashCalloutAfterTextInsertsBelow() = runTest {
        val fixture = openEditor("Text")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(4))
        editor.type(" /callout")
        editor.chooseInlineMenuEntry(InlineMenuEntry.AppCommand(AppSlashCommand.Callout))
        assertEquals(listOf("Text ", "> [!NOTE]", "> "), fixture.texts)
    }

    @Test
    fun theCaretStaysOutOfTheHiddenPrefixAndTypingKeepsIt() = runTest {
        val fixture = openEditor("> quoted")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        assertEquals(2, editor.blockField.selection.start)
        editor.type("very ")
        assertEquals("> very quoted", editor.block(0).text)
        // Backspace at the visible start leaves the quote.
        editor.blockField.edit { selection = FieldRange(2) }
        editor.syncFromField()
        assertTrue(editor.backspaceAtStart())
        assertEquals("very quoted", editor.block(0).text)
    }

    @Test
    fun typedMarkerBecomesAHeaderWithTheCaretInTheTitle() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        editor.type("> [!tip]")
        assertTrue(editor.calloutAt(0) != null)
        editor.type(" Hint")
        assertEquals("> [!tip] Hint", editor.block(0).text)
        assertEquals("> [!tip] Hint".length, editor.blockField.selection.start)
    }

    @Test
    fun calloutTypesShowInTheSlashMenuOnlyWhenTyped() {
        val all = AppSlashMenu.entries("")
        assertTrue(InlineMenuEntry.AppCommand(AppSlashCommand.Callout) in all)
        assertFalse(all.any { it is InlineMenuEntry.AppCommand && it.command.onlyWhenTyped })
        val warn = AppSlashMenu.entries("warn")
        assertEquals(InlineMenuEntry.AppCommand(AppSlashCommand.CalloutWarning), warn.first())
        assertTrue(InlineMenuEntry.AppCommand(AppSlashCommand.CalloutCaution) in AppSlashMenu.entries("danger"))
        assertTrue(InlineMenuEntry.AppCommand(AppSlashCommand.CalloutTip) in AppSlashMenu.entries("hint"))
        // The trigger is core's.
        assertEquals(InlineTrigger(InlineMenuKind.Slash, 0), InlineMenuState(BlockId.generate(), InlineMenuType.Slash, 0, "").trigger)
    }

    @Test
    fun typingIntoAnEmptyTitleKeepsTheSeparatorAndTheFoldMarker() = runTest {
        val fixture = openEditor("> [!TIP]+", "> body")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        assertEquals("> [!TIP]+".length, editor.blockField.selection.start, "never inside the marker")
        editor.type("a")
        editor.type("bc")
        assertEquals("> [!TIP]+ abc", editor.block(0).text)
        assertEquals("> [!TIP]+ abc".length, editor.blockField.selection.start)
        assertTrue(editor.calloutAt(0) != null)
        // The whole title selected and deleted: no trailing space.
        editor.blockField.edit { selection = FieldRange("> [!TIP]+ ".length, length) }
        editor.syncFromField()
        editor.type("")
        assertEquals("> [!TIP]+", editor.block(0).text)
        assertEquals("> [!TIP]+".length, editor.blockField.selection.start)
    }

    @Test
    fun aSlashCalloutsTitleTakesTyping() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        editor.type("/note")
        editor.chooseInlineMenuEntry(editor.inlineMenuEntries.first())
        assertEquals(listOf("> [!NOTE]", "> "), fixture.texts)
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        editor.type("Title")
        assertEquals(listOf("> [!NOTE] Title", "> "), fixture.texts)
    }

    @Test
    fun draggingACalloutMovesItsBodyInOneUndoStep() = runTest {
        val fixture = openEditor("top", "> [!NOTE]- Title", "> body", "> > [!TIP] inner", "> > tip body", "middle", "end")
        val editor = fixture.editor
        val header = editor.block(1).id
        editor.moveBlock(header, 6)
        val moved = listOf("top", "middle", "> [!NOTE]- Title", "> body", "> > [!TIP] inner", "> > tip body", "end")
        assertEquals(moved, fixture.texts)
        assertTrue(editor.blocks.zipWithNext().all { (before, after) -> before.position < after.position })
        assertTrue(editor.isHidden(3), "still folded: the fold follows the header's id")
        settle(editor)
        assertEquals(1, fixture.undoManager.undoGroups(UndoScope.OnPage(pageId)).size)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("top", "> [!NOTE]- Title", "> body", "> > [!TIP] inner", "> > tip body", "middle", "end"), fixture.texts)
        assertIs<HistoryOutcome.Applied>(editor.redo())
        assertEquals(moved, fixture.texts)
    }

    @Test
    fun draggingACalloutIntoAnotherLandsOutsideItsBody() = runTest {
        val fixture = openEditor("> [!NOTE] Moved", "> moved body", "x", "> [!TIP] Target", "> one", "> two", "y")
        val editor = fixture.editor
        val header = editor.block(0).id
        assertEquals(0..1, editor.movedUnitOf(header))
        assertEquals(6, editor.dropSlotFor(header, 5))
        editor.moveBlock(header, 5)
        assertEquals(listOf("x", "> [!TIP] Target", "> one", "> two", "> [!NOTE] Moved", "> moved body", "y"), fixture.texts)
    }

    @Test
    fun draggingAQuoteMovesItWhole() = runTest {
        val fixture = openEditor("a", "> quoted", "> > nested", "> second", "b")
        val editor = fixture.editor
        editor.moveBlock(editor.block(1).id, 0)
        assertEquals(listOf("> quoted", "> > nested", "> second", "a", "b"), fixture.texts)
        // A body block still moves alone.
        editor.moveBlock(editor.block(2).id, 5)
        assertEquals(listOf("> quoted", "> > nested", "a", "b", "> second"), fixture.texts)
    }

    @Test
    fun cutAndPasteOfAWholeCalloutKeepsItsNesting() = runTest {
        val fixture = openEditor("> [!NOTE] Title", "> body", "> > [!TIP] inner", "> > tip body", "after")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        editor.extendSelectionTo(Caret(editor.block(3).id, editor.block(3).text.length))
        val markdown = assertNotNull(editor.selectionMarkdown())
        editor.deleteSelection()
        val afterIndex = fixture.texts.indexOf("after")
        editor.activate(editor.block(afterIndex).id, CaretPlacement.AtOffset(5))
        editor.enter()
        editor.paste(markdown)
        assertEquals(listOf("> [!NOTE] Title", "> body", "> > [!TIP] inner", "> > tip body"), fixture.texts.takeLast(4), fixture.texts.toString())
    }

    @Test
    fun duplicateCopiesAPlainBlockBelowWithTheCaret() = runTest {
        val fixture = openEditor("one", "two")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(1))
        assertTrue(editor.duplicateBlock(editor.block(0).id))
        assertEquals(listOf("one", "one", "two"), fixture.texts)
        assertEquals(Caret(editor.block(1).id, 3), editor.caret)
        assertTrue(editor.block(1).id != editor.block(0).id)
        settle(editor)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("one", "two"), fixture.texts)
    }

    @Test
    fun duplicateCopiesACalloutWithItsNestedBodyInOneUndoStep() = runTest {
        val fixture = openEditor("> [!NOTE]- Title", "> body", "> > [!TIP] inner", "> > tip body", "after")
        val editor = fixture.editor
        editor.activate(editor.block(4).id, CaretPlacement.AtOffset(2))
        editor.duplicateBlock(editor.block(0).id)
        val callout = listOf("> [!NOTE]- Title", "> body", "> > [!TIP] inner", "> > tip body")
        assertEquals(callout + callout + "after", fixture.texts)
        assertEquals(9, editor.blocks.map { it.id }.toSet().size, "new ids")
        assertEquals(Caret(editor.block(4).id, "> [!NOTE]- Title".length), editor.caret)
        assertTrue(editor.isHidden(5), "the copy starts folded like its marker says")
        settle(editor)
        assertEquals(1, fixture.undoManager.undoGroups(UndoScope.OnPage(pageId)).size)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(callout + "after", fixture.texts)
    }
}
