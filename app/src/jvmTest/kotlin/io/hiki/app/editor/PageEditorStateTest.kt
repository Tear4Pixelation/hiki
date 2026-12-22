package io.hiki.app.editor

import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import io.hiki.app.sidebar.ChangedAspect
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.editing.Caret
import io.hiki.core.editing.InlineFormat
import io.hiki.core.editing.InlineMenuKind
import io.hiki.core.editing.InlineTrigger
import io.hiki.core.editing.SlashCommand
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.operations.BlockTexts
import io.hiki.core.text.BlockText
import io.hiki.core.text.CharId
import io.hiki.core.text.TextCodec
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoScope
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.Deferred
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import androidx.compose.ui.text.TextRange as FieldRange

/** [EditorStore] that records every operation the editor queues. */
private class RecordingEditorStore(private val delegate: EditorStore) : EditorStore by delegate {
    val operations = ArrayList<List<Change>>()

    override fun enqueue(changes: List<Change>): Deferred<SubmitResult> = enqueue(changes, null)

    /**
     * Runs at the store read of the page row, after the blocks were read: what the web's single event loop may run at
     * that suspension (the debounced write, keystrokes). The JVM tests otherwise reload with `runBlocking`, where
     * nothing else runs in between (R5.4 browser findings 1a, 1b, 3).
     */
    var duringLoadPage: (() -> Unit)? = null

    override suspend fun loadPage(pageId: io.hiki.core.model.PageId): io.hiki.core.model.Page? {
        duringLoadPage?.let { work ->
            duringLoadPage = null
            work()
        }
        return delegate.loadPage(pageId)
    }

    // Typing writes carry a fallback (docs/rtc-r5.md §3.5); `by delegate` would forward this form past the recording.
    override fun enqueue(changes: List<Change>, staleTextFallback: List<Change>?): Deferred<SubmitResult> {
        operations.add(changes)
        return delegate.enqueue(changes, staleTextFallback)
    }
}

/**
 * The page editor's state on a real SQLite store (docs/editor.md): which operations commands produce, when typing is
 * written (debounce, §3), undo grouping (§4) and remote changes. Virtual time drives the debounce.
 */
class PageEditorStateTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-editor-test").toFile()
    private val openStores = ArrayList<HikiStore>()
    private val pageId = PageId.generate()

    /** What the page tree would say the page's title is (the editor's `pageTitle`); see [refreshTitle]. */
    private var storedTitle = "Page"

    /** Every title preview the editor asked the page tree to show. */
    private val titlePreviews = ArrayList<String?>()

    @AfterTest
    fun cleanUp() {
        runBlocking { openStores.forEach { store -> runCatching { store.close() } } }
        dataDirectory.deleteRecursively()
    }

    private class Fixture(
        val store: HikiStore,
        val recording: RecordingEditorStore,
        val undoManager: UndoManager,
        val editing: PageEditing,
        val editor: PageEditorState,
    ) {
        val operations: List<List<Change>> get() = recording.operations
        val texts: List<String> get() = editor.blocks.map { it.text }
    }

    /** A page with blocks [texts] (written through the store, not recorded) and its editor. */
    private suspend fun TestScope.openEditor(vararg texts: String, confirmed: Boolean = false): Fixture {
        val store = openDesktopStore(dataDirectory).also(openStores::add)
        if (confirmed) {
            val positions = FractionalIndex.nBetween(null, null, texts.size)
            val page = Page(pageId, null, FractionalIndex.between(null, null), "Page")
            val blocks = texts.mapIndexed { index, text -> Block(BlockId.generate(), pageId, positions[index], text, textVersion = 1) }
            store.writer.rebase { applyFeedRows(listOf(page) + blocks) }
        } else if (store.loadAllPages().none { it.id == pageId }) {
            val positions = FractionalIndex.nBetween(null, null, texts.size.coerceAtLeast(1))
            val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
            assertIs<SubmitResult.Committed>(
                store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates),
            )
        }
        val recording = RecordingEditorStore(HikiEditorStore(store))
        val undoManager = UndoManager()
        val editing = PageEditing(
            recording,
            undoManager,
            backgroundScope,
            pageTitle = { storedTitle },
            nowMillis = { testScheduler.currentTime },
            titlePreview = { _, title -> titlePreviews.add(title) },
        )
        val editor = editing.open(pageId)
        // The title's replica is built on the store's row (docs/rtc-r5.md §6) once the store is read (its writer is a
        // real thread: wait for it rather than for virtual time).
        editor.reloadFromStore()
        return Fixture(store, recording, undoManager, editing, editor)
    }

    private fun PageEditorState.block(index: Int): Block = blocks[index]

    /** [change] is typing in [blockId] written as a text delta (docs/rtc.md §2.3) that inserts [inserted] and deletes nothing. */
    private fun assertTyped(blockId: BlockId, inserted: String, change: Change) {
        val delta = assertIs<Change.BlockTextDelta>(change, "typing is written as a text delta")
        assertEquals(blockId, delta.blockId)
        assertEquals(inserted, delta.delta.inserts.joinToString("") { it.text })
        assertTrue(delta.delta.deletes.isEmpty())
    }

    /** Types [text] at the field's selection, as the user would. */
    private fun PageEditorState.type(text: String) {
        val selection = blockField.selection
        blockField.edit {
            replace(selection.min, selection.max, text)
            this.selection = FieldRange(selection.min + text.length)
        }
        syncFromField()
    }

    private fun PageEditorState.placeCaret(offset: Int) {
        blockField.edit { selection = FieldRange(offset) }
        syncFromField()
    }

    private suspend fun TestScope.settle(fixture: Fixture) {
        testScheduler.runCurrent()
        fixture.editor.flush()
        testScheduler.runCurrent()
    }

    /** RTC R3 adaptive batching (docs/rtc.md §4.2): while someone else is on the page, steady typing goes out every 100 ms. */
    @Test
    fun whileOthersAreOnThePageTypingIsWrittenEveryHundredMilliseconds() = runTest {
        val fixture = openEditor("hello")
        val editor = fixture.editor
        // As the shell sets it from presence (`SessionSync.viewersOf`).
        fixture.editing.othersPresentSource.value = { kotlinx.coroutines.flow.flowOf(true) }
        testScheduler.runCurrent()
        assertTrue(editor.othersPresent)
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(5))
        editor.type("a")
        testScheduler.advanceTimeBy(60)
        editor.type("b")
        testScheduler.advanceTimeBy(60)
        testScheduler.runCurrent()
        assertTyped(editor.block(0).id, "ab", fixture.operations.single().single())
        editor.type("c")
        testScheduler.advanceTimeBy(60)
        editor.type("d")
        testScheduler.advanceTimeBy(60)
        testScheduler.runCurrent()
        assertEquals(2, fixture.operations.size, "written while typing goes on, not only at a pause")
        assertTyped(editor.block(0).id, "cd", fixture.operations.last().single())
        // Alone again: the half-second idle rule.
        fixture.editing.othersPresentSource.value = { kotlinx.coroutines.flow.flowOf(false) }
        testScheduler.runCurrent()
        editor.type("e")
        testScheduler.advanceTimeBy(300)
        testScheduler.runCurrent()
        assertEquals(2, fixture.operations.size)
    }

    /** RTC R3: rebases that wrote only blocks of other pages (live typing elsewhere) don't make this editor reload. */
    @Test
    fun onlyRebasesThatMayConcernThePageReachItsEditor() {
        val other = PageId.generate()
        fun blockOn(page: PageId) = Block(BlockId.generate(), page, FractionalIndex.between(null, null), "x")
        val elsewhere = blockOn(other)
        val here = blockOn(pageId)
        fun rebased(vararg rows: Block) = io.hiki.storage.StoreEvent.Rebased(touched = rows.associate { io.hiki.core.operations.RowKey(io.hiki.core.model.EntityKind.Block, it.id.value) to it })
        assertFalse(HikiEditorStore.mayConcern(rebased(elsewhere), pageId))
        assertTrue(HikiEditorStore.mayConcern(rebased(elsewhere, here), pageId))
        assertTrue(HikiEditorStore.mayConcern(io.hiki.storage.StoreEvent.Rebased(touched = null), pageId), "a large feed")
        val movedAway = io.hiki.storage.StoreEvent.Rebased(
            touched = mapOf(io.hiki.core.operations.RowKey(io.hiki.core.model.EntityKind.Block, here.id.value) to here.copy(pageId = other)),
            pulled = listOf(io.hiki.core.operations.RowWrite.of(here, here.copy(pageId = other))),
        )
        assertTrue(HikiEditorStore.mayConcern(movedAway, pageId), "a block that left the page")
    }

    @Test
    fun typingIsWrittenAfterHalfASecondIdle() = runTest {
        val fixture = openEditor("hello")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(5))
        editor.type(" w")
        testScheduler.advanceTimeBy(300)
        editor.type("orld")
        testScheduler.advanceTimeBy(400)
        testScheduler.runCurrent()
        assertTrue(fixture.operations.isEmpty(), "no write while typing goes on")
        assertTrue(editor.hasPendingText)
        testScheduler.advanceTimeBy(200)
        testScheduler.runCurrent()
        assertTyped(editor.block(0).id, " world", fixture.operations.single().single())
        assertFalse(editor.hasPendingText)
    }

    @Test
    fun leavingTheBlockWritesItsTextAtOnce() = runTest {
        val fixture = openEditor("a", "b")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(1))
        editor.type("x")
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(0))
        assertTyped(editor.block(0).id, "x", fixture.operations.single().single())
    }

    @Test
    fun typingBackToTheOriginalWritesNothing() = runTest {
        val fixture = openEditor("a")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(1))
        editor.type("x")
        editor.blockField.edit { replace(1, 2, "") }
        editor.syncFromField()
        editor.deactivate()
        assertTrue(fixture.operations.isEmpty())
    }

    @Test
    fun enterWritesPendingTypingThenTheSplit() = runTest {
        val fixture = openEditor("hello")
        val editor = fixture.editor
        val first = editor.block(0).id
        editor.activate(first, CaretPlacement.AtOffset(5))
        editor.type(" world")
        editor.placeCaret(5)
        editor.enter()
        assertEquals(listOf("hello", " world"), fixture.texts)
        val (typing, split) = fixture.operations
        assertTyped(first, " world", typing.single())
        // docs/rtc-r5.md §5.5: the tail moves with its ids, after the "o" (a seed character of the stored block).
        val move = assertIs<Change.BlockSplit>(split.single())
        assertEquals(first, move.blockId)
        assertEquals(editor.block(1).id, move.newBlockId)
        assertEquals(io.hiki.core.text.BlockText.SEED_REPLICA, move.afterId?.replica)
        assertEquals(Caret(editor.block(1).id, 0), editor.caret)
        assertEquals(" world", editor.blockField.text.toString())
    }

    @Test
    fun withoutMovesEnterSplitsByEditAndCreateAsBefore() = runTest {
        val fixture = openEditor("hello world")
        val editor = fixture.editor
        editor.writesMoves = false
        val first = editor.block(0).id
        editor.activate(first, CaretPlacement.AtOffset(5))
        editor.enter()
        val split = fixture.operations.single()
        assertEquals(Change.BlockEditText(first, "hello", 0), split[0])
        assertEquals(" world", assertIs<Change.BlockCreate>(split[1]).text)
    }

    @Test
    fun enterInAListMovesTheTailAndTypesTheMarker() = runTest {
        val fixture = openEditor("- one two")
        val editor = fixture.editor
        val first = editor.block(0).id
        editor.activate(first, CaretPlacement.AtOffset(5))
        editor.enter()
        assertEquals(listOf("- one", "-  two"), fixture.texts)
        val changes = fixture.operations.single()
        assertIs<Change.BlockSplit>(changes[0])
        val marker = assertIs<Change.BlockTextDelta>(changes[1])
        assertEquals(editor.block(1).id, marker.blockId)
        assertEquals("- ", marker.delta.inserts.joinToString("") { it.text })
        settle(fixture)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("- one two"), fixture.texts)
    }

    @Test
    fun enterInAListContinuesItAndEnterAgainEndsIt() = runTest {
        val fixture = openEditor("- item")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(6))
        editor.enter()
        assertEquals(listOf("- item", "- "), fixture.texts)
        editor.enter()
        assertEquals(listOf("- item", ""), fixture.texts)
        assertEquals(Change.BlockEditText(editor.block(1).id, "", 0), fixture.operations.last().single())
    }

    @Test
    fun backspaceAtStartMergesAndDeleteAtEndToo() = runTest {
        val fixture = openEditor("one", "two", "three")
        val editor = fixture.editor
        val (first, second) = editor.blocks.map { it.id }
        editor.activate(second, CaretPlacement.AtOffset(0))
        assertTrue(editor.backspaceAtStart())
        assertEquals(listOf("onetwo", "three"), fixture.texts)
        // docs/rtc-r5.md §5.5: the second block's characters move with their ids.
        assertEquals(listOf(Change.BlockMerge(second, into = first)), fixture.operations.single())
        assertEquals(Caret(first, 3), editor.caret)
        editor.placeCaret(6)
        assertTrue(editor.deleteAtEnd())
        assertEquals(listOf("onetwothree"), fixture.texts)
        editor.placeCaret(2)
        assertFalse(editor.backspaceAtStart(), "not at the start: the field deletes a character itself")
    }

    @Test
    fun tabIndentsListItemsAsOneTextEdit() = runTest {
        val fixture = openEditor("- a", "- b")
        val editor = fixture.editor
        val second = editor.block(1).id
        editor.activate(second, CaretPlacement.AtOffset(3))
        assertTrue(editor.indent(outdent = false))
        assertEquals(listOf("- a", "  - b"), fixture.texts)
        assertEquals(listOf(Change.BlockEditText(second, "  - b", 0)), fixture.operations.single())
        assertEquals(5, editor.blockField.selection.start)
        assertTrue(editor.indent(outdent = false), "Tab is still taken, even when the item cannot go deeper")
        assertEquals(1, fixture.operations.size)
        editor.indent(outdent = true)
        assertEquals(listOf("- a", "- b"), fixture.texts)
    }

    @Test
    fun formattingShortcutsAreTheirOwnTextEdit() = runTest {
        val fixture = openEditor("word")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0, 4))
        editor.toggleFormat(InlineFormat.Italic)
        assertEquals("*word*", editor.blockField.text.toString())
        assertEquals(FieldRange(1, 5), editor.blockField.selection)
        assertEquals(listOf(Change.BlockEditText(editor.block(0).id, "*word*", 0)), fixture.operations.single())
    }

    @Test
    fun checkboxToggleIsATextEdit() = runTest {
        val fixture = openEditor("- [ ] task", "other")
        val editor = fixture.editor
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(5))
        editor.type("!")
        assertTrue(editor.toggleCheckbox(editor.block(0).id))
        assertEquals(listOf("- [x] task", "other!"), fixture.texts)
        assertEquals(listOf(Change.BlockEditText(editor.block(0).id, "- [x] task", 0)), fixture.operations.last())
        assertEquals(editor.block(1).id, editor.activeBlockId, "ticking a box elsewhere keeps the caret")
    }

    @Test
    fun pasteOfSeveralBlocksCreatesThem() = runTest {
        val fixture = openEditor("start end")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(6))
        editor.paste("one\n\n- two\n- three")
        assertEquals(listOf("start one", "- two", "- threeend"), fixture.texts)
        val changes = fixture.operations.single()
        assertIs<Change.BlockEditText>(changes[0])
        assertEquals(2, changes.count { it is Change.BlockCreate })
        assertEquals(Caret(editor.block(2).id, 7), editor.caret)
    }

    @Test
    fun largePasteIsChunkedButUndoneInOneStep() = runTest {
        val fixture = openEditor("x")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(1))
        editor.paste((1..700).joinToString("\n\n") { "line $it" })
        assertEquals(listOf(500, 200), fixture.operations.map { it.size })
        settle(fixture)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("x"), fixture.texts)
    }

    @Test
    fun selectAllTwiceSelectsEveryBlockAndCopiesMarkdown() = runTest {
        val fixture = openEditor("# Title", "text", "- item")
        val editor = fixture.editor
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(1))
        assertFalse(editor.selectAllBlocksIfBlockSelected(), "the first Ctrl+A selects the block's text")
        editor.blockField.edit { selection = FieldRange(0, length) }
        assertTrue(editor.selectAllBlocksIfBlockSelected())
        assertNull(editor.activeBlockId)
        assertEquals("# Title\n\ntext\n\n- item", editor.selectionMarkdown())
        assertEquals("# Title\n\ntext\n\n- item", editor.selectionField.text.toString())
        assertEquals(FieldRange(0, editor.selectionField.text.length), editor.selectionField.selection)
    }

    @Test
    fun deletingASelectionAcrossBlocksIsOneOperation() = runTest {
        val fixture = openEditor("first block", "middle", "last STUFF")
        val editor = fixture.editor
        val (first, middle, last) = editor.blocks.map { it.id }
        editor.dragSelectTo(Caret(first, 6), Caret(last, 5))
        editor.endDragSelection()
        editor.deleteSelection()
        assertEquals(listOf("first STUFF"), fixture.texts)
        // docs/rtc-r5.md §5.5: the first block's end and the last's start deleted, the middle deleted, the rest merged.
        val changes = fixture.operations.single()
        assertEquals(listOf(Change.BlockTextDelta.KIND, Change.BlockDelete.KIND, Change.BlockTextDelta.KIND, Change.BlockMerge.KIND), changes.map { it.kind })
        assertEquals(Change.BlockDelete(middle), changes[1])
        assertEquals(Change.BlockMerge(last, into = first), changes[3])
        assertEquals(Caret(first, 6), editor.caret)
        settle(fixture)
        assertEquals(listOf("first STUFF"), fixture.texts)
    }

    @Test
    fun typingOverASelectionReplacesIt() = runTest {
        val fixture = openEditor("abc", "def")
        val editor = fixture.editor
        val (first, second) = editor.blocks.map { it.id }
        editor.extendSelectionTo(Caret(first, 1))
        editor.extendSelectionTo(Caret(second, 2))
        editor.replaceSelection("X")
        assertEquals(listOf("aXf"), fixture.texts)
        assertEquals(Caret(first, 2), editor.caret)
    }

    @Test
    fun dragInsideOneBlockBecomesATextSelection() = runTest {
        val fixture = openEditor("hello world")
        val editor = fixture.editor
        val block = editor.block(0).id
        editor.dragSelectTo(Caret(block, 6), Caret(block, 11))
        editor.endDragSelection()
        assertEquals(block, editor.activeBlockId)
        assertEquals(FieldRange(6, 11), editor.blockField.selection)
    }

    @Test
    fun shiftArrowAtTheEdgeStartsASelectionAcrossBlocks() = runTest {
        val fixture = openEditor("ab", "cd")
        val editor = fixture.editor
        val (first, second) = editor.blocks.map { it.id }
        editor.activate(first, CaretPlacement.AtOffset(2))
        assertTrue(editor.extendSelectionFromField(SelectionDirection.Right))
        assertEquals(MultiBlockSelection(Caret(first, 2), Caret(second, 0)), editor.multiSelection)
        editor.extendMultiSelection(SelectionDirection.Right)
        assertEquals("\n\nc", editor.selectionMarkdown())
        editor.collapseMultiSelection(SelectionDirection.Right)
        assertEquals(Caret(second, 1), editor.caret)
    }

    @Test
    fun codeBlockEnterAddsLinesAndSecondEnterLeaves() = runTest {
        val fixture = openEditor("```")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(3))
        editor.enter()
        assertEquals("```\n\n```", editor.blockField.text.toString())
        editor.type("code")
        editor.enter()
        assertEquals(listOf("```\ncode\n\n```"), fixture.texts)
        editor.enter()
        assertEquals(listOf("```\ncode\n```", ""), fixture.texts)
        assertEquals(Caret(editor.block(1).id, 0), editor.caret)
    }

    @Test
    fun typingInOneBlockIsOneUndoStepUntilAPause() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        val block = editor.block(0).id
        editor.activate(block, CaretPlacement.AtOffset(0))
        editor.type("a")
        testScheduler.advanceTimeBy(600)
        testScheduler.runCurrent()
        // 0.9 s after the last keystroke: same group, although "a" was already written.
        testScheduler.advanceTimeBy(300)
        editor.type("b")
        testScheduler.advanceTimeBy(600)
        testScheduler.runCurrent()
        assertEquals(2, fixture.operations.size)
        // A pause of more than a second: a new group.
        testScheduler.advanceTimeBy(1_500)
        editor.type("c")
        settle(fixture)
        assertEquals(2, fixture.undoManager.undoGroups(UndoScope.OnPage(pageId)).size)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("ab"), fixture.texts)
        assertEquals(Caret(block, 2), editor.caret, "the caret goes back to where the undone typing started")
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf(""), fixture.texts)
        assertIs<HistoryOutcome.Applied>(editor.redo())
        assertEquals(listOf("ab"), fixture.texts)
    }

    @Test
    fun undoOfASplitKeepsTheTypingBeforeIt() = runTest {
        val fixture = openEditor("hello")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(5))
        editor.type("!")
        editor.enter()
        settle(fixture)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("hello!"), fixture.texts)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("hello"), fixture.texts)
    }

    @Test
    fun undoWritesThePendingTypingFirst() = runTest {
        val fixture = openEditor("a")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(1))
        editor.type("bc")
        assertTrue(editor.canUndo, "pending typing is undoable before it is written")
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("a"), fixture.texts)
        assertEquals("a", editor.blockField.text.toString())
    }

    /**
     * A page with blocks [texts] confirmed by the server (written as feed rows, so no pending operation of this device
     * holds them) and its editor: another device's rows can then arrive on top of this device's pending typing.
     */
    private suspend fun TestScope.openConfirmedEditor(vararg texts: String): Fixture = openEditor(*texts, confirmed = true)

    /**
     * Another device's typing reaches this store through sync: [edit] made by that device on [base] (the block as the
     * server had it), written as the server's row. The editor reloads, as after any rebase.
     */
    private suspend fun Fixture.remoteTyping(base: Block, edit: (BlockText, DeviceId) -> Unit) {
        val otherDevice = DeviceId.generate()
        val state = BlockTexts.stateOf(base)!!
        edit(state, otherDevice)
        val row = base.copy(text = state.text, textState = TextCodec.encodeBase64(state), textVersion = base.textVersion + 1, textDeviceId = otherDevice)
        store.writer.rebase { applyFeedRows(listOf(row)) }
        editor.reloadFromStore()
    }

    @Test
    fun undoingMyTypingAfterAnotherDeviceTypedRevertsOnlyMine() = runTest {
        val fixture = openConfirmedEditor("hello")
        val editor = fixture.editor
        val confirmed = fixture.store.loadBlocks(pageId).single()
        editor.activate(confirmed.id, CaretPlacement.AtOffset(5))
        editor.type(" world")
        editor.deactivate()
        settle(fixture)
        // Meanwhile another device typed at the start of the same block; sync brings its row under the pending typing.
        fixture.remoteTyping(confirmed) { state, otherDevice -> state.insert(otherDevice, 0, "Oh, ") }
        assertEquals(listOf("Oh, hello world"), fixture.texts)
        assertIs<HistoryOutcome.Applied>(editor.undo(), "text undo is selective: no \"Undo anyway?\" (docs/rtc.md §4.4)")
        assertEquals(listOf("Oh, hello"), fixture.texts, "only my typing is reverted")
        assertEquals("Oh, hello", fixture.store.loadBlocks(pageId).single().text)
        assertIs<HistoryOutcome.Applied>(editor.redo())
        assertEquals(listOf("Oh, hello world"), fixture.texts)
    }

    /** Types [text] at the field's selection as user input: through the field's input transformation and change list. */
    private fun PageEditorState.typeAsUser(text: String) {
        val selection = blockField.selection
        val editAsUser = TextFieldState::class.java.methods.first { it.name == "editAsUser\$org_jetbrains_compose_foundation_foundation\$default" }
        val edit = { buffer: TextFieldBuffer ->
            buffer.replace(selection.min, selection.max, text)
            buffer.selection = FieldRange(selection.min + text.length)
        }
        // Defaults (mask 0b110) for restartImeIfContentChanges and undoBehavior.
        editAsUser.invoke(null, blockField, blockInputTransformation, false, null, edit, 6, null)
        syncFromField(fieldChanged = true)
    }

    @Test
    fun typingBetweenTwoEqualCharactersIsAnchoredBetweenThem() = runTest {
        val fixture = openConfirmedEditor("aa")
        val editor = fixture.editor
        val confirmed = fixture.store.loadBlocks(pageId).single()
        editor.activate(confirmed.id, CaretPlacement.AtOffset(1))
        editor.typeAsUser("a")
        assertEquals("aaa", editor.blockField.text.toString())
        // Another device types "X" after the second "a" at the same time.
        fixture.remoteTyping(confirmed) { state, otherDevice -> state.insert(otherDevice, 2, "X") }
        assertEquals("aaaX", editor.blockField.text.toString(), "my \"a\" stays between the two, before the remote X")
        assertEquals(FieldRange(2), editor.blockField.selection)
        editor.deactivate()
        settle(fixture)
        val seed = BlockTexts.stateOf(confirmed)!!
        val firstA = seed.copy().delete(0, 1).deletes.single().let { CharId(it.replica, it.clock) }
        val secondA = seed.copy().delete(1, 1).deletes.single().let { CharId(it.replica, it.clock) }
        val typed = assertIs<Change.BlockTextDelta>(fixture.operations.single().single()).delta.inserts.single()
        assertEquals(firstA, typed.originLeft, "typed after the first \"a\" (a diff of \"aa\" → \"aaa\" would say the second)")
        assertEquals(secondA, typed.originRight)
        assertEquals("aaaX", fixture.store.loadBlocks(pageId).single().text)
    }

    /**
     * One edit as Compose's skiko input session applies platform edit commands (web keystrokes, desktop input-method
     * events): `TextInputSession.skiko.kt` runs the commands on a copy, then replaces the WHOLE text with the result
     * and sets the selection, so the field's change list holds one change over everything.
     */
    private fun PageEditorState.editAsPlatformInput(newText: String, newSelection: FieldRange) {
        val editAsUser = TextFieldState::class.java.methods.first { it.name == "editAsUser\$org_jetbrains_compose_foundation_foundation\$default" }
        val edit = { buffer: TextFieldBuffer ->
            buffer.replace(0, buffer.length, newText)
            buffer.selection = newSelection
        }
        editAsUser.invoke(null, blockField, blockInputTransformation, false, null, edit, 6, null)
        syncFromField(fieldChanged = true)
    }

    /** Types [text] one character per platform edit (as the web delivers keystrokes) at the field's selection. */
    private fun PageEditorState.typeAsPlatformInput(text: String) {
        for (character in text) {
            val current = blockField.text.toString()
            val selection = blockField.selection
            editAsPlatformInput(current.replaceRange(selection.min, selection.max, character.toString()), FieldRange(selection.min + 1))
        }
    }

    /** Backspace as the web delivers it (a platform edit command, so a whole-text replace). */
    private fun PageEditorState.backspaceAsPlatformInput() {
        val current = blockField.text.toString()
        val caret = blockField.selection.min
        editAsPlatformInput(current.removeRange(caret - 1, caret), FieldRange(caret - 1))
    }

    /** Every text delta the editor emitted for [blockId], in order. */
    private fun Fixture.textDeltas(blockId: BlockId) = operations.flatten().filterIsInstance<Change.BlockTextDelta>().filter { it.blockId == blockId }.map { it.delta }

    /**
     * Found by the editor fuzz (seed 9): an edit without a change list (here a programmatic one) replacing "ñ**ñ" by "n"
     * with decomposed ñ (n + U+0303) was written as a diff that kept the FIRST tilde and deleted the second, one the user
     * never selected. The caret after the edit picks which of the equal characters goes.
     */
    @Test
    fun anEditWithoutAChangeListDeletesWhatWasReplacedWhereTheCaretIs() = runTest {
        val text = "ü**ñ**ñ"
        val fixture = openConfirmedEditor(text)
        val editor = fixture.editor
        val confirmed = fixture.store.loadBlocks(pageId).single()
        editor.activate(confirmed.id, CaretPlacement.AtOffset(3))
        editor.blockField.edit {
            replace(3, 8, "n")
            selection = FieldRange(4)
        }
        editor.syncFromField(fieldChanged = true)
        editor.deactivate()
        settle(fixture)
        val seed = BlockTexts.stateOf(confirmed)!!
        val deleted = fixture.textDeltas(confirmed.id).flatMap { delta ->
            delta.deletes.flatMap { range -> (0 until range.length).map { CharId(range.replica, range.clock + it) } }
        }.toSet()
        assertEquals((4 until 8).map { seed.idAt(it) }.toSet(), deleted, "the selection's characters after the kept n, not the last tilde")
        assertEquals("ü**ñ", fixture.store.loadBlocks(pageId).single().text)
    }

    @Test
    fun platformKeystrokesBecomeDeltasOfExactlyTheTypedCharacters() = runTest {
        val fixture = openConfirmedEditor("Ben writes the first line.")
        val editor = fixture.editor
        val confirmed = fixture.store.loadBlocks(pageId).single()
        editor.activate(confirmed.id, CaretPlacement.AtOffset(confirmed.text.length))
        editor.typeAsPlatformInput("[B]")
        editor.backspaceAsPlatformInput()
        editor.typeAsPlatformInput("]")
        editor.deactivate()
        settle(fixture)
        val deltas = fixture.textDeltas(confirmed.id)
        assertTrue(deltas.isNotEmpty())
        val seed = BlockTexts.stateOf(confirmed)!!
        val lastPeriod = seed.copy().delete(confirmed.text.length - 1, 1).deletes.single().let { CharId(it.replica, it.clock) }
        for (delta in deltas) {
            assertTrue(delta.deletes.none { it.replica == seed.idAt(0).replica }, "no keystroke deletes a character it didn't remove: $delta")
            assertTrue(delta.inserts.all { it.text.length <= 3 }, "no keystroke re-inserts the block: $delta")
        }
        assertTrue(deltas.sumOf { delta -> delta.inserts.sumOf { it.text.length } } <= 4, "only the typed characters are inserted: $deltas")
        assertEquals(lastPeriod, deltas.first().inserts.first().originLeft, "typed after the last character, not instead of the block")
        assertEquals("Ben writes the first line.[B]", fixture.store.loadBlocks(pageId).single().text)
    }

    /**
     * Found by the multi-editor fuzz's platform-input mode: a whole-text replace "touches" a code block's hidden fences by
     * definition, and when it didn't keep them (Backspace at the start of the code deletes the line break after the
     * opening fence) the fence guard clamped the whole replace into the code: the field got the whole text again inside
     * it. Each change is narrowed to what it changed before it is clamped.
     */
    @Test
    fun platformInputAtACodeBlocksFenceNeverDuplicatesTheBlock() = runTest {
        val fixture = openConfirmedEditor("```kotlin\nval x = 1\n```")
        val editor = fixture.editor
        val block = fixture.store.loadBlocks(pageId).single()
        editor.activate(block.id, CaretPlacement.AtOffset("```kotlin\n".length))
        editor.backspaceAsPlatformInput()
        assertEquals("```kotlin\nval x = 1\n```", editor.blockField.text.toString(), "the fence stays, nothing is repeated")
        editor.typeAsPlatformInput("y")
        assertEquals("```kotlin\nyval x = 1\n```", editor.blockField.text.toString())
        editor.deactivate()
        settle(fixture)
        assertEquals("```kotlin\nyval x = 1\n```", fixture.store.loadBlocks(pageId).single().text)
    }

    /**
     * Found by the multi-editor fuzz's platform-input mode: the field's input transformation read a platform keystroke
     * (a replace of the whole text) as a paste of the whole text, so in a block holding a line that starts a block of its
     * own every keystroke pasted the block again behind itself. It now decides on the narrowed change.
     */
    @Test
    fun platformTypingInABlockWithAListLineIsTypingNotAPasteOfTheBlock() = runTest {
        val fixture = openConfirmedEditor("intro\n- item")
        val editor = fixture.editor
        val block = fixture.store.loadBlocks(pageId).single()
        editor.activate(block.id, CaretPlacement.AtOffset(block.text.length))
        editor.typeAsPlatformInput("x")
        assertEquals("intro\n- itemx", editor.blockField.text.toString())
        editor.deactivate()
        settle(fixture)
        assertEquals(listOf("intro\n- itemx"), fixture.store.loadBlocks(pageId).map { it.text })
    }

    /**
     * Found by the RTC fuzz: smart quotes, dashes and auto-closed brackets read the field's raw change list, which on the
     * web is one replace of the whole text per keystroke, so they never ran there. They now read the narrowed change and
     * work as on desktop; the deltas still carry only the typed (and paired) characters.
     */
    @Test
    fun smartQuotesAndDashesWorkForPlatformKeystrokes() = runTest {
        val fixture = openConfirmedEditor("He said")
        val editor = fixture.editor
        val block = fixture.store.loadBlocks(pageId).single()
        editor.activate(block.id, CaretPlacement.AtOffset(block.text.length))
        editor.settings = editor.settings.copy(smartQuotes = true, autoPair = false)
        editor.typeAsPlatformInput(" \"don't\" -- ok")
        assertEquals("He said “don’t” – ok", editor.blockField.text.toString())
        assertEquals(FieldRange(editor.blockField.text.length), editor.blockField.selection)
        editor.deactivate()
        settle(fixture)
        assertEquals("He said “don’t” – ok", fixture.store.loadBlocks(pageId).single().text)
        val seed = BlockTexts.stateOf(block)!!
        for (delta in fixture.textDeltas(block.id)) {
            assertTrue(delta.deletes.none { it.replica == seed.idAt(0).replica }, "no keystroke deletes the block's characters: $delta")
            assertTrue(delta.inserts.all { it.text.length <= 2 }, "no keystroke re-inserts the block: $delta")
        }
    }

    @Test
    fun bracketsAutoCloseTypeOverAndDeleteAsPairsForPlatformKeystrokes() = runTest {
        val fixture = openConfirmedEditor("call")
        val editor = fixture.editor
        val block = fixture.store.loadBlocks(pageId).single()
        editor.activate(block.id, CaretPlacement.AtOffset(block.text.length))
        editor.settings = editor.settings.copy(smartQuotes = false, autoPair = true)
        editor.typeAsPlatformInput("(")
        assertEquals("call()", editor.blockField.text.toString(), "the closer comes with the opener")
        assertEquals(FieldRange(5), editor.blockField.selection)
        editor.typeAsPlatformInput("x)")
        assertEquals("call(x)", editor.blockField.text.toString(), "the typed closer goes over the paired one")
        assertEquals(FieldRange(7), editor.blockField.selection)
        editor.typeAsPlatformInput(" [")
        assertEquals("call(x) []", editor.blockField.text.toString())
        editor.backspaceAsPlatformInput()
        assertEquals("call(x) ", editor.blockField.text.toString(), "Backspace in an empty pair deletes both")
        assertEquals(FieldRange(8), editor.blockField.selection)
        editor.deactivate()
        settle(fixture)
        assertEquals("call(x) ", fixture.store.loadBlocks(pageId).single().text)
        val seed = BlockTexts.stateOf(block)!!
        for (delta in fixture.textDeltas(block.id)) {
            assertTrue(delta.deletes.none { it.replica == seed.idAt(0).replica }, "no keystroke deletes the block's characters: $delta")
        }
    }

    /**
     * Found by the live multi-editor fuzz (seed 80): right after the editor writes a block, its entry in [PageEditorState.blocks]
     * is a local copy with the new text but no state; the caret was described on that copy's implicit seed, ids no other
     * device has, so the caret never showed for anyone. Until the next reload the caret names nothing, then real ids.
     */
    @Test
    fun theCaretIsNeverDescribedOnALocalCopyOfAJustWrittenBlock() = runTest {
        val fixture = openConfirmedEditor("abc")
        val editor = fixture.editor
        val block = fixture.store.loadBlocks(pageId).single()
        editor.activate(block.id, CaretPlacement.AtOffset(0, 3))
        editor.toggleFormat(io.hiki.core.editing.InlineFormat.Bold)
        // Right after the command, before the editor reads the block again (the caret is reported at once).
        val shown = editor.blockField.text.toString()
        val ref = editor.caretRefOf(block.id, shown, shown.length, preferBefore = false)
        settle(fixture)
        val stored = BlockTexts.stateOf(fixture.store.loadBlocks(pageId).single())!!
        assertEquals("**abc**", stored.text)
        assertTrue(ref == null || ref.charId == null || stored.contains(ref.charId!!), "the caret names a character peers have: $ref")
        editor.reloadFromStore()
        settle(fixture)
        val reloaded = editor.blockField.text.toString()
        val afterReload = editor.caretRefOf(block.id, reloaded, reloaded.length, preferBefore = false)
        assertTrue(afterReload?.charId?.let(stored::contains) == true, "after the reload it names the stored last character: $afterReload")
    }

    @Test
    fun aRemoteInsertBeforeTheCaretKeepsPlatformTypingAtTheCaret() = runTest {
        val fixture = openConfirmedEditor("Ben writes the first line.")
        val editor = fixture.editor
        val confirmed = fixture.store.loadBlocks(pageId).single()
        editor.activate(confirmed.id, CaretPlacement.AtOffset(confirmed.text.length))
        editor.typeAsPlatformInput("[B]")
        // Anna types "XY" at the start of the same block (her delta names only her two characters).
        fixture.remoteTyping(confirmed) { state, otherDevice -> state.insert(otherDevice, 0, "XY") }
        assertEquals("XYBen writes the first line.[B]", editor.blockField.text.toString())
        assertEquals(FieldRange(editor.blockField.text.length), editor.blockField.selection, "the caret stays at the end")
        editor.typeAsPlatformInput("[b]")
        assertEquals("XYBen writes the first line.[B][b]", editor.blockField.text.toString())
        editor.deactivate()
        settle(fixture)
        assertEquals("XYBen writes the first line.[B][b]", fixture.store.loadBlocks(pageId).single().text)
    }

    @Test
    fun remoteEditsAroundTheCaretOrSelectionKeepItOnItsCharacters() = runTest {
        val fixture = openConfirmedEditor("alpha beta gamma")
        val editor = fixture.editor
        val confirmed = fixture.store.loadBlocks(pageId).single()
        // Clicked after "beta", nothing typed yet (no replica): the caret still follows its character.
        editor.activate(confirmed.id, CaretPlacement.AtOffset(10))
        // A remote delete before the caret ("alpha " goes) and an insert exactly at it.
        fixture.remoteTyping(confirmed) { state, otherDevice ->
            state.delete(0, 6)
            state.insert(otherDevice, 4, "~")
        }
        assertEquals("beta~ gamma", editor.blockField.text.toString())
        assertEquals(FieldRange(4), editor.blockField.selection, "after \"beta\": the remote ~ typed right at the caret goes after it")
        editor.typeAsPlatformInput("!")
        assertEquals("beta!~ gamma", editor.blockField.text.toString())
        // Now with my typing pending: another remote delete before the caret.
        val afterFirst = fixture.store.loadBlocks(pageId).single()
        fixture.remoteTyping(afterFirst) { state, _ -> state.delete(0, 1) }
        assertEquals("eta!~ gamma", editor.blockField.text.toString())
        assertEquals(FieldRange(4), editor.blockField.selection, "still right after my \"!\"")
        editor.typeAsPlatformInput("?")
        assertEquals("eta!?~ gamma", editor.blockField.text.toString())
        // A shift-selected range ("gamma", made right to left) while a remote insert lands inside it.
        editor.deactivate()
        settle(fixture)
        editor.reloadFromStore() // as after any write the store confirms: the editor holds the store's rows again
        val stored = fixture.store.loadBlocks(pageId).single()
        editor.activate(stored.id, CaretPlacement.AtOffset(stored.text.length))
        editor.blockField.edit { selection = FieldRange(stored.text.length, stored.text.length - 5) }
        editor.syncFromField(fieldChanged = true)
        fixture.remoteTyping(stored) { state, otherDevice -> state.insert(otherDevice, stored.text.length - 2, "MM") }
        assertEquals("eta!?~ gamMMma", editor.blockField.text.toString())
        assertEquals(FieldRange(editor.blockField.text.length, editor.blockField.text.length - 7), editor.blockField.selection, "the selection still holds \"gam…ma\", reversed")
        editor.typeAsPlatformInput("G")
        assertEquals("eta!?~ G", editor.blockField.text.toString())
    }

    @Test
    fun unemittedTypingSurvivesAnOldClientsWholeBlockReplacement() = runTest {
        val fixture = openConfirmedEditor("Anna1 Anna2 the first")
        val editor = fixture.editor
        val confirmed = fixture.store.loadBlocks(pageId).single()
        editor.activate(confirmed.id, CaretPlacement.AtOffset(3))
        editor.typeAsPlatformInput("BENKEEP")
        // Not emitted yet. An app without the fix (rolling update) writes Anna's undo as a delta that deletes every
        // character it saw and inserts the whole text again.
        fixture.remoteTyping(confirmed) { state, otherDevice ->
            state.delete(0, state.length)
            state.insert(otherDevice, 0, "Anna1 Anna2 the first")
        }
        assertTrue("BENKEEP" in editor.blockField.text.toString(), "typed text is never discarded by a reload: ${editor.blockField.text}")
        editor.typeAsPlatformInput("!")
        editor.deactivate()
        settle(fixture)
        editor.reloadFromStore()
        val stored = fixture.store.loadBlocks(pageId).single().text
        assertTrue("BENKEEP!" in stored, stored)
        assertEquals(stored, editor.block(0).text)
    }

    @Test
    fun remoteEditsShowAtOnceAndMergeWithPendingTyping() = runTest {
        val fixture = openEditor("one", "two")
        val editor = fixture.editor
        val (first, second) = editor.blocks.map { it.id }
        editor.activate(first, CaretPlacement.AtOffset(3))
        editor.type(" local")
        runBlocking {
            fixture.store.writer.submit(listOf(Change.BlockEditText(first, "one! remote", 0), Change.BlockEditText(second, "two remote", 0)))
            editor.reloadFromStore()
        }
        val merged = editor.block(0).text
        assertTrue(merged == "one local! remote" || merged == "one! remote local", "both people's text, at once: $merged")
        assertEquals(merged, editor.blockField.text.toString())
        assertEquals("two remote", editor.block(1).text)
        assertEquals(FieldRange(merged.indexOf(" local") + 6), editor.blockField.selection, "the caret stays behind the typed text")
        assertTrue(editor.hasPendingText, "the typed text is still to be written")
        settle(fixture)
        assertEquals(listOf(merged, "two remote"), fixture.store.loadBlocks(pageId).map { it.text }, "merged, no conflict copy")

        editor.activate(second, CaretPlacement.AtOffset(0))
        fixture.store.writer.submit(listOf(Change.BlockEditText(second, "two again", 1)))
        editor.reloadFromStore()
        assertEquals("two again", editor.blockField.text.toString(), "the active block follows without pending text")
    }

    /**
     * Another device's write of the block's whole text (simulated: a write the editor does not record), arriving before
     * the editor's debounce runs out (blocking: virtual time must not advance meanwhile), and the reload after it.
     */
    private fun Fixture.remoteText(index: Int, text: String) = runBlocking {
        val block = store.loadBlocks(pageId)[index]
        assertIs<SubmitResult.Committed>(store.writer.submit(listOf(Change.BlockEditText(block.id, text, block.textVersion))))
        editor.reloadFromStore()
    }

    @Test
    fun aRemoteInsertBeforeTheCaretMovesItWithItsText() = runTest {
        val fixture = openEditor("hello world")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(6))
        fixture.remoteText(0, "oh, hello world")
        assertEquals("oh, hello world", editor.blockField.text.toString())
        assertEquals(FieldRange(10), editor.blockField.selection)
        editor.type("big ")
        assertEquals("oh, hello big world", editor.block(0).text)
    }

    @Test
    fun aRemoteInsertAtTheCaretGoesBehindIt() = runTest {
        val fixture = openEditor("abcd")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(2))
        fixture.remoteText(0, "abZcd")
        assertEquals("abZcd", editor.blockField.text.toString())
        assertEquals(FieldRange(2), editor.blockField.selection, "the caret sticks to the character before it")
        editor.type("x")
        assertEquals("abxZcd", editor.block(0).text)
    }

    @Test
    fun aRemoteInsertAfterTheCaretLeavesItAndTypingContinues() = runTest {
        val fixture = openEditor("abc")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(1))
        editor.type("1")
        fixture.remoteText(0, "abc and more")
        assertEquals("a1bc and more", editor.blockField.text.toString())
        assertEquals(FieldRange(2), editor.blockField.selection)
        editor.type("2")
        settle(fixture)
        assertEquals("a12bc and more", fixture.store.loadBlocks(pageId).single().text)
        assertEquals(listOf("a12bc and more"), fixture.texts)
    }

    @Test
    fun aSelectionIsMappedAndKeepsItsDirection() = runTest {
        val fixture = openEditor("hello world")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(11, selectionEnd = 6))
        assertEquals(FieldRange(11, 6), editor.blockField.selection)
        fixture.remoteText(0, ">> hello world!")
        assertEquals(FieldRange(14, 9), editor.blockField.selection, "still exactly \"world\", focus at its start")
    }

    @Test
    fun aRemoteDeleteOfTheTextAroundTheCaretLeavesItWhereTheTextWas() = runTest {
        val fixture = openEditor("alpha beta gamma")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(8))
        fixture.remoteText(0, "alpha gamma")
        assertEquals("alpha gamma", editor.blockField.text.toString())
        assertEquals(FieldRange(6), editor.blockField.selection)
    }

    @Test
    fun aRemoteEditUndoesNothingInTheField() = runTest {
        val fixture = openEditor("abc")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(3))
        fixture.remoteText(0, "abc!")
        assertFalse(editor.blockField.undoState.canUndo, "the field's own history does not hold someone else's edit")
    }

    @Test
    fun typingIntoABlockDeletedElsewhereIsWrittenAndTheBlockLeft() = runTest {
        val fixture = openEditor("keep", "gone")
        val editor = fixture.editor
        val gone = editor.block(1).id
        editor.activate(gone, CaretPlacement.AtOffset(4))
        editor.type(" typed")
        assertIs<SubmitResult.Committed>(fixture.store.writer.submit(listOf(Change.BlockDelete(gone))))
        editor.reloadFromStore()
        assertTyped(gone, " typed", fixture.operations.single().single())
        assertNull(editor.activeBlockId)
        assertEquals(listOf("keep"), fixture.texts)
    }

    @Test
    fun aRemoteEditWaitsForAnImeCompositionToEnd() = runTest {
        val fixture = openEditor("abc ")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(4))
        editor.blockField.imeEdit { buffer ->
            buffer.replace(4, 4, "ni")
            buffer.selection = FieldRange(6)
            buffer.imeSetComposition(4, 6)
        }
        editor.syncFromField(fieldChanged = true)
        assertEquals(FieldRange(4, 6), editor.blockField.composition)

        fixture.remoteText(0, "R abc ")
        assertEquals("abc ni", editor.blockField.text.toString(), "the field is not touched while composing")
        assertEquals(FieldRange(4, 6), editor.blockField.composition, "the composition goes on")
        assertEquals("abc ni", editor.block(0).text)

        editor.blockField.imeEdit { buffer ->
            buffer.replace(4, 6, "你")
            buffer.selection = FieldRange(5)
            buffer.imeCommitComposition()
        }
        editor.syncFromField(fieldChanged = true)
        assertNull(editor.blockField.composition)
        assertEquals("R abc 你", editor.blockField.text.toString(), "patched once the composition ended")
        assertEquals(FieldRange(7), editor.blockField.selection)
        settle(fixture)
        assertEquals("R abc 你", fixture.store.loadBlocks(pageId).single().text)
    }

    @Test
    fun aCommandDuringACompositionWritesTheHeldBackEditsFirst() = runTest {
        val fixture = openEditor("abc ")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(4))
        editor.blockField.imeEdit { buffer ->
            buffer.replace(4, 4, "ni")
            buffer.selection = FieldRange(6)
            buffer.imeSetComposition(4, 6)
        }
        editor.syncFromField(fieldChanged = true)
        fixture.remoteText(0, "R abc ")
        assertEquals("abc ni", editor.blockField.text.toString())
        editor.enter()
        assertEquals(listOf("R abc ni", ""), fixture.texts, "the split works on the merged text: nothing remote is lost")
        settle(fixture)
        assertEquals(listOf("R abc ni", ""), fixture.store.loadBlocks(pageId).map { it.text })
    }

    // region Simulated IME composition (the field's internal API, as the platform's input session uses it)

    private fun TextFieldState.imeEdit(block: (TextFieldBuffer) -> Unit) {
        val method = TextFieldState::class.java.getMethod("editWithNoSideEffects\$org_jetbrains_compose_foundation_foundation", Function1::class.java)
        method.invoke(this, { buffer: TextFieldBuffer -> block(buffer) })
    }

    private fun TextFieldBuffer.imeSetComposition(start: Int, end: Int) {
        TextFieldBuffer::class.java.getMethod(
            "setComposition\$org_jetbrains_compose_foundation_foundation",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            List::class.java,
        ).invoke(this, start, end, null)
    }

    private fun TextFieldBuffer.imeCommitComposition() {
        TextFieldBuffer::class.java.getMethod("commitComposition\$org_jetbrains_compose_foundation_foundation").invoke(this)
    }

    // endregion

    @Test
    fun anEmptyPageGetsItsFirstBlockOnTheFirstKeystroke() = runTest {
        val fixture = openEditor()
        val editor = fixture.editor
        val draft = editor.block(0)
        assertTrue(editor.isDraft(draft.id))
        editor.activate(draft.id, CaretPlacement.AtOffset(0))
        assertTrue(fixture.operations.isEmpty(), "opening an empty page writes nothing")
        editor.type("first")
        editor.enter()
        assertEquals(Change.BlockCreate(draft.id, pageId, draft.position, "first"), fixture.operations.first().single())
        assertEquals(listOf("first", ""), fixture.texts)
        settle(fixture)
        assertEquals(listOf("first", ""), fixture.store.loadBlocks(pageId).map { it.text })
    }

    @Test
    fun editsReachTheDatabaseAndSurviveReopening() = runTest {
        val fixture = openEditor("# Notes", "- [ ] buy milk")
        val editor = fixture.editor
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(14))
        editor.enter()
        editor.type("call Bob")
        editor.toggleCheckbox(editor.block(1).id)
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(7))
        editor.enter()
        editor.type("```")
        editor.enter()
        editor.type("val x = 1")
        settle(fixture)
        fixture.store.close()

        val reopened = openDesktopStore(dataDirectory).also(openStores::add)
        assertEquals(
            listOf("# Notes", "```\nval x = 1\n```", "- [x] buy milk", "- [ ] call Bob"),
            reopened.loadBlocks(pageId).map { it.text },
        )
        reopened.close()
    }

    // region The inline page title

    /** The page tree's part: read the stored title and hand it to the editor, as the UI does when the tree changes. */
    private suspend fun TestScope.refreshTitle(fixture: Fixture) {
        settle(fixture)
        storedTitle = fixture.store.loadAllPages().single { it.id == pageId }.title
        fixture.editor.onStoredTitle(storedTitle)
    }

    /** Types [text] at the end of the title, as the user would. */
    private fun PageEditorState.typeTitle(text: String) {
        titleField.edit {
            append(text)
            selection = FieldRange(length)
        }
        syncFromTitleField()
    }

    private class RecordingFocusTarget : EditorFocusTarget {
        val requests = ArrayList<String>()
        override fun focusBlockField() {
            requests.add("block")
        }

        override fun focusSelectionField() {
            requests.add("selection")
        }

        override fun focusTitle() {
            requests.add("title")
        }
    }

    @Test
    fun titleTypingIsADebouncedTitleDeltaUndoneInThePageScope() = runTest {
        val fixture = openEditor("body")
        val editor = fixture.editor
        assertEquals("Page", editor.titleField.text.toString())
        editor.onTitleFocusChanged(true)
        editor.typeTitle(" one")
        testScheduler.advanceTimeBy(300)
        editor.typeTitle(" two")
        testScheduler.runCurrent()
        assertTrue(fixture.operations.isEmpty(), "no write while typing goes on")
        assertEquals("Page one two", titlePreviews.last(), "the sidebar shows the title while it is typed")
        assertTrue(editor.canUndo)
        testScheduler.advanceTimeBy(600)
        testScheduler.runCurrent()
        // Live titles (docs/rtc-r5.md §6): the typing is one title delta of this device's own ids, nothing deleted.
        val written = assertIs<Change.PageTitleDelta>(fixture.operations.single().single())
        assertEquals(" one two", written.delta.inserts.joinToString("") { it.text })
        assertTrue(written.delta.deletes.isEmpty() && written.delta.inserts.all { it.id.replica == fixture.store.deviceId })
        refreshTitle(fixture)
        assertEquals(1, fixture.undoManager.undoGroups(UndoScope.OnPage(pageId)).size, "one burst, one group")
        assertFalse(fixture.undoManager.canUndo(UndoScope.Workspace), "the page's history, not the sidebar's")

        assertIs<HistoryOutcome.Applied>(editor.undo())
        refreshTitle(fixture)
        assertEquals("Page", storedTitle)
        assertEquals("Page", editor.titleField.text.toString(), "focused without pending text: the field follows")
        assertIs<HistoryOutcome.Applied>(editor.redo())
        refreshTitle(fixture)
        assertEquals("Page one two", editor.titleField.text.toString())
    }

    @Test
    fun titleCommitsOnBlurAndTrimsAndAnEmptyTitleIsUntitled() = runTest {
        val fixture = openEditor("body")
        val editor = fixture.editor
        editor.onTitleFocusChanged(true)
        editor.typeTitle("  ")
        editor.onTitleFocusChanged(false)
        assertTrue(fixture.operations.isEmpty(), "trailing spaces alone change nothing")
        assertEquals("Page", editor.titleField.text.toString())

        editor.onTitleFocusChanged(true)
        editor.titleField.edit { replace(0, length, "") }
        editor.syncFromTitleField()
        editor.onTitleFocusChanged(false)
        settle(fixture)
        assertIs<Change.PageTitleDelta>(fixture.operations.single().single())
        refreshTitle(fixture)
        assertEquals("Untitled", storedTitle)
        assertEquals("", editor.titleField.text.toString(), "“Untitled” shows as the placeholder")
    }

    @Test
    fun enterAndDownInTheTitleContinueInTheFirstBlockAndUpComesBack() = runTest {
        val fixture = openEditor("first", "second")
        val editor = fixture.editor
        val focus = RecordingFocusTarget()
        editor.focusTarget = focus
        editor.onTitleFocusChanged(true)
        editor.typeTitle("!")
        editor.titleEnter()
        assertEquals("!", assertIs<Change.PageTitleDelta>(fixture.operations.single().single(), "Enter commits the title").delta.inserts.single().text)
        assertEquals(Caret(editor.block(0).id, 0), editor.caret)
        assertEquals("block", focus.requests.last())

        // ↑ on the first block's first line goes back into the title (no layout here: to its end).
        editor.onTitleFocusChanged(false)
        assertTrue(editor.moveVertically(up = true))
        assertEquals(null, editor.activeBlockId)
        assertEquals("title", focus.requests.last())
        assertEquals(FieldRange(5), editor.titleField.selection)
        editor.onTitleFocusChanged(true)
        assertTrue(editor.titleDown())
        assertEquals(editor.block(0).id, editor.activeBlockId)
    }

    @Test
    fun enterInTheTitleOfAnEmptyPageStartsItsFirstBlock() = runTest {
        val store = openDesktopStore(dataDirectory).also(openStores::add)
        assertIs<SubmitResult.Committed>(store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"))))
        store.close()
        val fixture = openEditor()
        val editor = fixture.editor
        editor.onTitleFocusChanged(true)
        editor.titleEnter()
        val draft = editor.block(0)
        assertTrue(editor.isDraft(draft.id))
        assertEquals(draft.id, editor.activeBlockId)
        editor.type("text")
        settle(fixture)
        assertEquals(listOf("text"), fixture.store.loadBlocks(pageId).map { it.text })
    }

    /**
     * Another device's title, written as the server's row (docs/rtc-r5.md §6): [edit] made by that device on the title as
     * the store has it now. The editor reloads, as after any rebase.
     */
    private suspend fun TestScope.remoteTitle(fixture: Fixture, edit: (BlockText, DeviceId) -> Unit) {
        settle(fixture)
        val otherDevice = DeviceId.generate()
        // The server's row: this device's own typing is there too once written (rows are joined by ids).
        val base = fixture.store.loadAllPages().single { it.id == pageId }
        val state = io.hiki.core.operations.PageTitles.stateOf(base)!!
        edit(state, otherDevice)
        val row = base.copy(title = state.text, titleState = TextCodec.encodeBase64(state), titleVersion = base.titleVersion + 1)
        fixture.store.writer.rebase { applyFeedRows(listOf(row)) }
        fixture.editor.reloadFromStore()
    }

    @Test
    fun remoteTitleTypingShowsAtOnceKeepsTheCaretAndMergesWithPendingTyping() = runTest {
        val fixture = openEditor("body")
        val editor = fixture.editor
        // Not focused: the field follows the store's title, by ids.
        remoteTitle(fixture) { state, other -> state.insert(other, 4, " one") }
        assertEquals("Page one", editor.titleField.text.toString())
        // Focused with pending typing: both merge; the caret stays after my typing.
        editor.onTitleFocusChanged(true)
        editor.titleField.edit { selection = FieldRange(4) }
        editor.titleField.edit {
            replace(4, 4, "!")
            selection = FieldRange(5)
        }
        editor.syncFromTitleField()
        remoteTitle(fixture) { state, other -> state.insert(other, 0, "My ") }
        assertEquals("My Page! one", editor.titleField.text.toString(), "remote text shows while mine is pending")
        assertEquals(FieldRange(8), editor.titleField.selection, "the caret stays right after my character")
        editor.onTitleFocusChanged(false)
        settle(fixture)
        assertEquals("!", assertIs<Change.PageTitleDelta>(fixture.operations.last().single()).delta.inserts.single().text, "only my typing is written")
        refreshTitle(fixture)
        assertEquals("My Page! one", storedTitle, "no conflict, nothing lost")
    }

    /**
     * Platform input (docs/rtc.md §4.3): the web and desktop input methods report every keystroke as a replace of the
     * whole text. In the title too, it becomes one minimal insert, placed by the caret between equal neighbours.
     */
    @Test
    fun aPlatformKeystrokeInTheTitleIsAMinimalInsertWhereTheCaretIs() = runTest {
        val fixture = openEditor("body")
        val editor = fixture.editor
        editor.onTitleFocusChanged(true)
        // "Page" → "Pagge": the "g" typed right after the first "g" (caret 4), reported as a whole-text replace.
        editor.titleField.edit {
            replace(0, length, "Pagge")
            selection = FieldRange(4)
        }
        editor.syncFromTitleField()
        editor.onTitleFocusChanged(false)
        settle(fixture)
        val delta = assertIs<Change.PageTitleDelta>(fixture.operations.single().single()).delta
        assertTrue(delta.deletes.isEmpty(), "nothing deleted: $delta")
        val insert = delta.inserts.single()
        assertEquals("g", insert.text)
        val stored = io.hiki.core.operations.PageTitles.stateOf(fixture.store.loadAllPages().single { it.id == pageId })!!
        assertEquals(stored.idAt(3), insert.id, "the typed character is the fourth, right after the first g")
        assertEquals(stored.idAt(2), insert.originLeft)
    }

    @Test
    fun aRemoteTitleEditWaitsForAnImeCompositionToEnd() = runTest {
        val fixture = openEditor("body")
        val editor = fixture.editor
        editor.onTitleFocusChanged(true)
        editor.titleField.imeEdit { buffer ->
            buffer.replace(4, 4, " ni")
            buffer.selection = FieldRange(7)
            buffer.imeSetComposition(5, 7)
        }
        editor.syncFromTitleField()
        remoteTitle(fixture) { state, other -> state.insert(other, 0, "R ") }
        assertEquals("Page ni", editor.titleField.text.toString(), "the field is not touched while composing")
        assertTrue(editor.titleHoldsBackForTests)
        editor.titleField.imeEdit { buffer ->
            buffer.replace(5, 7, "你")
            buffer.selection = FieldRange(6)
            buffer.imeCommitComposition()
        }
        editor.syncFromTitleField()
        assertNull(editor.titleField.composition)
        assertEquals("R Page 你", editor.titleField.text.toString(), "patched once the composition ended")
        assertEquals(FieldRange(8), editor.titleField.selection)
        editor.onTitleFocusChanged(false)
        refreshTitle(fixture)
        assertEquals("R Page 你", storedTitle)
    }

    /**
     * Selective title undo (docs/rtc-r5.md §6): undoing my title typing after someone else changed the title reverts only
     * mine, without "Undo anyway?" (a rename's undo keeps asking, StorePageTreeStoreTest).
     */
    @Test
    fun undoingTitleTypingAfterSomeoneElseTypedRevertsOnlyMine() = runTest {
        val fixture = openEditor("body")
        val editor = fixture.editor
        editor.onTitleFocusChanged(true)
        editor.typeTitle(" mine")
        editor.onTitleFocusChanged(false)
        settle(fixture)
        remoteTitle(fixture) { state, other -> state.insert(other, state.length, " (remote)") }
        assertEquals("Page mine (remote)", editor.titleField.text.toString())
        assertIs<HistoryOutcome.Applied>(editor.undo())
        refreshTitle(fixture)
        assertEquals("Page (remote)", storedTitle, "the other device's typing stays")
        assertEquals("Page (remote)", editor.titleField.text.toString())
        assertIs<HistoryOutcome.Applied>(editor.redo())
        refreshTitle(fixture)
        assertEquals("Page mine (remote)", storedTitle)
    }

    // endregion

    // region Slash menu and [[ picker

    private suspend fun TestScope.undoOnce(fixture: Fixture) {
        settle(fixture)
        assertIs<HistoryOutcome.Applied>(fixture.editor.undo())
    }

    @Test
    fun slashHeadingTurnsTheBlockAsOneOperationAndOneUndoStep() = runTest {
        val fixture = openEditor("Plan ")
        val editor = fixture.editor
        val block = editor.block(0).id
        editor.activate(block, CaretPlacement.AtOffset(5))
        editor.type("/")
        assertEquals(InlineMenuState(block, InlineTrigger(InlineMenuKind.Slash, 5), ""), editor.inlineMenu)
        editor.type("h1")
        assertEquals("h1", editor.inlineMenu?.query)
        assertEquals(InlineMenuEntry.Command(SlashCommand.Heading1), editor.inlineMenuEntries.first())
        testScheduler.advanceTimeBy(2_000)
        testScheduler.runCurrent()
        assertTrue(fixture.operations.isEmpty(), "the trigger and query are not written while the menu is open")
        editor.enter()
        assertNull(editor.inlineMenu)
        assertEquals(listOf("# Plan "), fixture.texts)
        assertEquals(listOf(listOf(Change.BlockEditText(block, "# Plan ", 0))), fixture.operations)
        assertEquals(Caret(block, 7), editor.caret)
        undoOnce(fixture)
        assertEquals(listOf("Plan "), fixture.texts, "one undo step goes back to before the slash")
        assertFalse(editor.canUndo)
    }

    @Test
    fun textTypedBeforeTheSlashIsItsOwnUndoStep() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        val block = editor.block(0).id
        editor.activate(block, CaretPlacement.AtOffset(0))
        editor.type("Plan ")
        editor.type("/")
        // Written when the "/" (a new word after the space, TypingStep) starts its own undo step, as the menu opens.
        assertTyped(block, "Plan ", fixture.operations.single().single())
        editor.type("quo")
        editor.indent(outdent = false)
        assertEquals(listOf("> Plan "), fixture.texts, "Tab chooses like Enter")
        undoOnce(fixture)
        assertEquals(listOf("Plan "), fixture.texts)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf(""), fixture.texts)
    }

    @Test
    fun escapeAndSpaceWithoutMatchLeaveTheTypedText() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        val block = editor.block(0).id
        editor.activate(block, CaretPlacement.AtOffset(0))
        editor.type("/he")
        editor.closeInlineMenu()
        assertNull(editor.inlineMenu)
        testScheduler.advanceTimeBy(600)
        testScheduler.runCurrent()
        assertTyped(block, "/he", fixture.operations.single().single())
        editor.type(" /zz")
        assertEquals("zz", editor.inlineMenu?.query)
        assertTrue(editor.inlineMenuEntries.isEmpty())
        editor.type(" ")
        assertNull(editor.inlineMenu, "a space after a query without matches closes the menu")
        assertEquals(listOf("/he /zz "), fixture.texts)
    }

    @Test
    fun backspacePastTheSlashOrMovingAwayClosesTheMenu() = runTest {
        val fixture = openEditor("a", "b")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(1))
        editor.type(" /")
        editor.blockField.edit { replace(1, 3, "") }
        editor.syncFromField()
        assertNull(editor.inlineMenu)
        editor.type(" /")
        editor.placeCaret(0)
        assertNull(editor.inlineMenu, "a caret move without typing closes it")
        editor.placeCaret(3)
        editor.type("x")
        assertNull(editor.inlineMenu, "it does not come back")
        editor.type(" /")
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(0))
        assertNull(editor.inlineMenu, "another block closes it")
    }

    @Test
    fun noResultsEnterSplitsAsUsual() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        editor.type("/zz")
        editor.enter()
        assertNull(editor.inlineMenu)
        assertEquals(listOf("/zz", ""), fixture.texts)
    }

    @Test
    fun slashPageCreatesASubpageAndLinksItInOneOperation() = runTest {
        val fixture = openEditor("see ")
        val editor = fixture.editor
        val block = editor.block(0).id
        editor.activate(block, CaretPlacement.AtOffset(4))
        editor.type("/page")
        assertEquals(InlineMenuEntry.Command(SlashCommand.Page), editor.inlineMenuEntries.first())
        editor.enter()
        val changes = fixture.operations.single()
        val create = assertIs<Change.PageCreate>(changes[0])
        assertEquals(pageId, create.parentId)
        assertEquals("Untitled", create.title)
        val link = "[Untitled](hiki:page/${create.pageId.value})"
        assertEquals(Change.BlockEditText(block, "see $link", 0), changes[1])
        assertEquals(listOf("see $link"), fixture.texts)
        assertEquals(Caret(block, 4 + link.length), editor.caret, "the editor stays on this page, after the link")
        settle(fixture)
        assertTrue(fixture.store.loadAllPages().any { it.id == create.pageId && !it.deleted })
        undoOnce(fixture)
        assertEquals(listOf("see "), fixture.texts)
        assertTrue(fixture.store.loadAllPages().single { it.id == create.pageId }.deleted, "undo sends the subpage to the trash")
        assertFalse(editor.canUndo)
    }

    @Test
    fun pagePickerInsertsALinkAsOneUndoStep() = runTest {
        val fixture = openEditor("see ")
        val editor = fixture.editor
        val block = editor.block(0).id
        val roadMap = PageId.generate()
        editor.linkCandidates = listOf(LinkablePage(pageId, "Page"), LinkablePage(roadMap, "Road map", path = listOf("Projects")))
        editor.activate(block, CaretPlacement.AtOffset(4))
        editor.type("[")
        assertNull(editor.inlineMenu)
        editor.type("[")
        assertEquals(InlineMenuKind.PageLink, editor.inlineMenu?.trigger?.kind)
        editor.type("road")
        assertEquals(
            listOf(InlineMenuEntry.Page(LinkablePage(roadMap, "Road map", path = listOf("Projects"))), InlineMenuEntry.CreatePage("road")),
            editor.inlineMenuEntries,
        )
        editor.enter()
        val link = "[Road map](hiki:page/${roadMap.value})"
        assertEquals(listOf("see $link"), fixture.texts)
        assertEquals(listOf(listOf(Change.BlockEditText(block, "see $link", 0))), fixture.operations)
        undoOnce(fixture)
        assertEquals(listOf("see "), fixture.texts)
        assertFalse(editor.canUndo)
    }

    @Test
    fun pagePickerCreatesThePageItCannotFind() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        val block = editor.block(0).id
        editor.activate(block, CaretPlacement.AtOffset(0))
        editor.type("[[Ideas")
        assertEquals(listOf<InlineMenuEntry>(InlineMenuEntry.CreatePage("Ideas")), editor.inlineMenuEntries)
        editor.moveInlineMenuHighlight(1)
        assertEquals(0, editor.inlineMenu?.highlighted, "one entry: the highlight wraps onto itself")
        editor.enter()
        val changes = fixture.operations.single()
        val create = assertIs<Change.PageCreate>(changes[0])
        assertEquals("Ideas", create.title)
        assertEquals(pageId, create.parentId)
        assertEquals(listOf("[Ideas](hiki:page/${create.pageId.value})"), fixture.texts)
        undoOnce(fixture)
        assertEquals(listOf(""), fixture.texts)
        assertTrue(fixture.store.loadAllPages().single { it.id == create.pageId }.deleted)
    }

    @Test
    fun typedClosingBracketsCloseThePicker() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        editor.type("[[x]")
        assertEquals("x]", editor.inlineMenu?.query)
        editor.type("]")
        assertNull(editor.inlineMenu)
        assertEquals(listOf("[[x]]"), fixture.texts)
    }

    @Test
    fun linkToPageSwapsTheSlashForThePicker() = runTest {
        val fixture = openEditor("a ")
        val editor = fixture.editor
        val block = editor.block(0).id
        val target = PageId.generate()
        editor.linkCandidates = listOf(LinkablePage(target, "Target"))
        editor.activate(block, CaretPlacement.AtOffset(2))
        editor.type("/link")
        editor.enter()
        assertEquals("a [[", editor.blockField.text.toString())
        assertEquals(InlineMenuState(block, InlineTrigger(InlineMenuKind.PageLink, 2), ""), editor.inlineMenu)
        editor.type("tar")
        editor.chooseInlineMenuEntry(editor.inlineMenuEntries.first())
        assertEquals(listOf("a [Target](hiki:page/${target.value})"), fixture.texts)
        undoOnce(fixture)
        assertEquals(listOf("a "), fixture.texts, "slash, picker and link are one undo step")
    }

    @Test
    fun slashDividerInAnEmptyBlockContinuesBelow() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        editor.type("/div")
        editor.enter()
        assertEquals(listOf("---", ""), fixture.texts)
        assertEquals(Caret(editor.block(1).id, 0), editor.caret)
        undoOnce(fixture)
        assertEquals(listOf(""), fixture.texts)
    }

    @Test
    fun slashTableInsertsATableAndAsksItForTheCaret() = runTest {
        val fixture = openEditor("")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(0))
        editor.type("/tab")
        assertEquals(InlineMenuEntry.Command(SlashCommand.Table), editor.inlineMenuEntries.first())
        editor.enter()
        val table = editor.block(0)
        assertTrue(editor.isTable(table.id), fixture.texts.toString())
        assertEquals(listOf(io.hiki.core.markdown.TableMarkdown.render(io.hiki.core.markdown.Table.empty()), ""), fixture.texts)
        assertNull(editor.activeBlockId, "the caret goes into the table's first cell, not a text block")
        assertEquals(PageEditorState.TableFocusRequest(table.id, fromEnd = false), editor.tableFocusRequest)
    }

    @Test
    fun tableCellTypingIsOneUndoStepAndStructuralEditsAnother() = runTest {
        val fixture = openEditor("| a | b |\n| --- | --- |\n| 1 | 2 |")
        val editor = fixture.editor
        val table = editor.block(0).id
        editor.startTableEditing()
        editor.typeInTable(table, "| a | b |\n| --- | --- |\n| 12 | 2 |")
        editor.typeInTable(table, "| a | b |\n| --- | --- |\n| 123 | 2 |")
        testScheduler.advanceTimeBy(2_000)
        testScheduler.runCurrent()
        editor.replaceTable(table, "| a | b |\n| --- | --- |\n| 123 | 2 |\n|  |  |")
        settle(fixture)
        assertEquals(listOf("| a | b |\n| --- | --- |\n| 123 | 2 |\n|  |  |"), fixture.texts)
        undoOnce(fixture)
        assertEquals(listOf("| a | b |\n| --- | --- |\n| 123 | 2 |"), fixture.texts, "the added row is its own step")
        undoOnce(fixture)
        assertEquals(listOf("| a | b |\n| --- | --- |\n| 1 | 2 |"), fixture.texts, "the typing pause is one step")
    }

    @Test
    fun slashMenuInANeverSavedDraftBlock() = runTest {
        val store = openDesktopStore(dataDirectory).also(openStores::add)
        assertIs<SubmitResult.Committed>(store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"))))
        store.close()
        val fixture = openEditor()
        val editor = fixture.editor
        val draft = editor.block(0)
        assertTrue(editor.isDraft(draft.id))
        editor.activate(draft.id, CaretPlacement.AtOffset(0))
        editor.type("/h2")
        editor.enter()
        assertEquals(Change.BlockCreate(draft.id, pageId, draft.position, ""), fixture.operations[0].single())
        assertEquals(listOf(Change.BlockEditText(draft.id, "## ", 0)), fixture.operations[1])
        settle(fixture)
        assertEquals(listOf("## "), fixture.store.loadBlocks(pageId).map { it.text })
        undoOnce(fixture)
        assertEquals(listOf(""), fixture.texts)
    }

    // endregion

    // region Block handle and block menu (editor.md "Block handle")

    @Test
    fun movingABlockIsOneMoveAndOneUndoStep() = runTest {
        val fixture = openEditor("a", "b", "c")
        val editor = fixture.editor
        val moved = editor.block(2).id
        editor.moveBlock(moved, 0)
        settle(fixture)
        assertEquals(listOf("c", "a", "b"), fixture.texts)
        val change = assertIs<Change.BlockMove>(fixture.operations.single().single())
        assertEquals(moved, change.blockId)
        assertTrue(editor.blocks.zipWithNext().all { (before, after) -> before.position < after.position }, "positions follow the new order")
        // Down past the last block.
        editor.moveBlock(moved, 3)
        settle(fixture)
        assertEquals(listOf("a", "b", "c"), fixture.texts)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("c", "a", "b"), fixture.texts)
    }

    @Test
    fun droppingNextToItselfChangesNothing() = runTest {
        val fixture = openEditor("a", "b", "c")
        val editor = fixture.editor
        editor.moveBlock(editor.block(1).id, 1)
        editor.moveBlock(editor.block(1).id, 2)
        settle(fixture)
        assertEquals(listOf("a", "b", "c"), fixture.texts)
        assertTrue(fixture.operations.isEmpty())
    }

    @Test
    fun turnIntoFromAHandleLeavesTheCaretAlone() = runTest {
        val fixture = openEditor("title", "body")
        val editor = fixture.editor
        val body = editor.block(1).id
        editor.activate(body, CaretPlacement.AtOffset(2))
        editor.setBlockKind(editor.block(0).id, io.hiki.core.markdown.BlockKind.Heading1)
        settle(fixture)
        assertEquals(listOf("# title", "body"), fixture.texts)
        assertEquals(body, editor.activeBlockId)
        assertEquals(Caret(body, 2), editor.caret)
    }

    @Test
    fun addBlockAboveInsertsAnEmptyBlockWithTheCaret() = runTest {
        val fixture = openEditor("first", "second")
        val editor = fixture.editor
        val below = editor.block(0).id
        editor.insertBlockAbove(below)
        settle(fixture)
        assertEquals(listOf("", "first", "second"), fixture.texts)
        assertEquals(Caret(editor.block(0).id, 0), editor.caret)
        assertTrue(editor.block(0).position < editor.block(1).position)
        assertIs<Change.BlockCreate>(fixture.operations.single().single())
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(listOf("first", "second"), fixture.texts)
    }

    // endregion

    // region Remote moves under the typist (docs/rtc-r5.md §5.5; R5.4 browser findings 2026-11-29)

    /** Another device's `block.split` of block [index] after its character [after] (simulated: a write the editor doesn't record). */
    private fun Fixture.remoteSplit(index: Int, after: Int): BlockId = runBlocking {
        val block = store.loadBlocks(pageId)[index]
        val state = BlockTexts.stateOf(block)!!
        val newBlock = BlockId.generate()
        val position = FractionalIndex.after(store.loadBlocks(pageId).map { it.position }, index)
        assertIs<SubmitResult.Committed>(store.writer.submit(listOf(Change.BlockSplit(block.id, newBlock, position, state.idAt(after).toString(), seed = state.seedVersion))))
        editor.reloadFromStore()
        newBlock
    }

    /** Web-style input: the platform replaces the field's whole text and sets the caret (no change list). */
    private fun PageEditorState.typeAsPlatform(text: String) {
        val current = blockField.text.toString()
        val at = blockField.selection.min
        val next = current.substring(0, at) + text + current.substring(blockField.selection.max)
        blockField.edit {
            replace(0, length, next)
            selection = FieldRange(at + text.length)
        }
        syncFromField()
    }

    /** Finding 1 and 4: typing in the tail while someone splits before it follows the tail into the new block. */
    @Test
    fun aRemoteSplitTakesTheCaretAndUnsentTypingAlongIntoTheNewBlock() = runTest {
        val fixture = openEditor("hello world")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(11))
        editor.type(" again")
        val newBlock = fixture.remoteSplit(0, after = 4)
        assertEquals(listOf("hello", " world again"), fixture.texts)
        assertEquals(newBlock, editor.activeBlockId, "the caret follows its character")
        assertEquals(" world again", editor.blockField.text.toString())
        assertEquals(FieldRange(12), editor.blockField.selection)
        editor.type("!")
        settle(fixture)
        assertEquals(listOf("hello", " world again!"), fixture.store.loadBlocks(pageId).map { it.text }, "no re-inserted tail, no conflict copy")
        assertEquals(listOf("hello", " world again!"), fixture.texts)
    }

    /** Finding 1 (later keystrokes) with web-style input and the store's reload between keystrokes. */
    @Test
    fun keepTypingAfterARemoteSplitWritesNoStaleFieldText() = runTest {
        val fixture = openEditor("abcdef ghijk")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(12))
        editor.typeAsPlatform("l")
        fixture.remoteSplit(0, after = 5)
        for (character in "mnopq") {
            editor.typeAsPlatform(character.toString())
            testScheduler.advanceTimeBy(150)
            testScheduler.runCurrent()
            runBlocking { editor.reloadFromStore() }
        }
        settle(fixture)
        val stored = fixture.store.loadBlocks(pageId).map { it.text }
        assertEquals(listOf("abcdef", " ghijklmnopq"), stored)
        assertTrue(stored.none { io.hiki.core.operations.isConflictCopyText(it) })
    }

    /**
     * Findings 1a, 1b and 3 (web): a typing write that goes out while a reload waits for the page row (the web's event
     * loop runs it there) must not make the reload rebuild the replica on blocks read before that write: the field lost
     * the written characters, the caret jumped back, and the next keystrokes anchored on the wrong neighbours.
     */
    @Test
    fun aWriteDuringTheReloadsPageReadKeepsTheTypedTextAndTheCaret() = runTest {
        val fixture = openEditor("one two three four")
        val editor = fixture.editor
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(8))
        editor.typeAsPlatform("B")
        editor.typeAsPlatform("E")
        editor.typeAsPlatform("N")
        editor.typeAsPlatform("-")
        fixture.recording.duringLoadPage = { editor.emitPending() }
        runBlocking { editor.reloadFromStore() }
        assertEquals("one two BEN-three four", editor.blockField.text.toString(), "the written characters stay in the field")
        assertEquals(FieldRange(12), editor.blockField.selection, "the caret stays behind them")
        for (character in "before ") editor.typeAsPlatform(character.toString())
        settle(fixture)
        assertEquals(listOf("one two BEN-before three four"), fixture.store.loadBlocks(pageId).map { it.text })
    }

    /**
     * Browser bisect (every release since 26.11.3.0) and its trace: Compose's web input placed a keystroke at the hidden
     * DOM input's older caret (`[SetSelection(7), CommitText("q")]` while the field's caret was 8), so "q" went before the
     * space typed just before it, every later key followed it, and the space drifted to the end of the block. The written
     * delta's second run was anchored one character too early. [StaleWebCaret] types it at the field's caret.
     */
    @Test
    fun aWebKeystrokeAtAnOlderCaretIsTypedAtTheFieldsCaret() = runTest {
        StaleWebCaret.enabled = true
        try {
            val fixture = openEditor("burst 1")
            val editor = fixture.editor
            val blockId = editor.block(0).id
            editor.activate(blockId, CaretPlacement.AtOffset(7))
            // As traced: " " (caret 8), then "q" at the DOM's caret 7 before the UI synced the field, then a sync.
            editor.blockField.typeAsPlatformInput(editor.blockInputTransformation, " ") {}
            editor.blockField.typeAtStaleWebCaret(editor.blockInputTransformation, "q", staleCaret = 7)
            editor.syncFromField(fieldChanged = true)
            assertEquals("burst 1 q", editor.blockField.text.toString())
            assertEquals(FieldRange(9), editor.blockField.selection)
            editor.blockField.typeAsPlatformInput(editor.blockInputTransformation, "uick") { editor.syncFromField(fieldChanged = true) }
            settle(fixture)
            assertEquals("burst 1 quick", fixture.store.loadBlocks(pageId).single().text)
            // Every insert run after the first anchors right after the run before it (its last character).
            val deltas = fixture.operations.flatten().filterIsInstance<Change.BlockTextDelta>()
            for (delta in deltas) {
                for ((previous, next) in delta.delta.inserts.zipWithNext()) {
                    if (next.id.replica != previous.id.replica || next.id.clock != previous.id.clock + previous.text.length) continue
                    assertEquals(io.hiki.core.text.CharId(previous.id.replica, previous.id.clock + previous.text.length - 1), next.originLeft, "${delta.delta}")
                }
            }
        } finally {
            StaleWebCaret.enabled = false
        }
    }

    /** The same for Backspace (`deleteContentBackward` takes the DOM's range too): the character before the caret goes. */
    @Test
    fun aWebBackspaceAtAnOlderCaretDeletesBeforeTheFieldsCaret() = runTest {
        StaleWebCaret.enabled = true
        try {
            val fixture = openEditor("abc")
            val editor = fixture.editor
            editor.activate(editor.block(0).id, CaretPlacement.AtOffset(3))
            editor.blockField.typeAsPlatformInput(editor.blockInputTransformation, "d") {}
            editor.blockField.typeAtStaleWebCaret(editor.blockInputTransformation, "", staleCaret = 3)
            editor.syncFromField(fieldChanged = true)
            assertEquals("abc", editor.blockField.text.toString())
            assertEquals(FieldRange(3), editor.blockField.selection)
            settle(fixture)
            assertEquals("abc", fixture.store.loadBlocks(pageId).single().text)
        } finally {
            StaleWebCaret.enabled = false
        }
    }

    /**
     * The same session, second form (browser log: 21 times in 10 bursts at 30 ms): right after a typed key it writes the
     * text again with its older caret, one character back, and the next key went there. The field keeps its caret; a
     * selection edit further back (a real caret move) is taken.
     */
    @Test
    fun aWebSelectionEditOneBackRightAfterTypingKeepsTheCaret() = runTest {
        StaleWebCaret.enabled = true
        try {
            val fixture = openEditor("burst 1")
            val editor = fixture.editor
            editor.activate(editor.block(0).id, CaretPlacement.AtOffset(7))
            editor.blockField.typeAsPlatformInput(editor.blockInputTransformation, " ") {}
            editor.blockField.selectAsWebInput(editor.blockInputTransformation, at = 7)
            editor.blockField.typeAsPlatformInput(editor.blockInputTransformation, "q") { editor.syncFromField(fieldChanged = true) }
            assertEquals("burst 1 q", editor.blockField.text.toString())
            assertEquals(FieldRange(9), editor.blockField.selection)
            editor.blockField.selectAsWebInput(editor.blockInputTransformation, at = 5)
            assertEquals(FieldRange(5), editor.blockField.selection, "three back: a real move")
        } finally {
            StaleWebCaret.enabled = false
        }
    }

    /** Not on other platforms, and never a real edit elsewhere: a click moves the field's caret first. */
    @Test
    fun aWebKeystrokeAfterACaretMoveStaysWhereTheCaretWent() = runTest {
        StaleWebCaret.enabled = true
        try {
            val fixture = openEditor("abc")
            val editor = fixture.editor
            editor.activate(editor.block(0).id, CaretPlacement.AtOffset(3))
            editor.blockField.edit { selection = FieldRange(1) }
            editor.syncFromField(fieldChanged = true)
            editor.blockField.typeAsPlatformInput(editor.blockInputTransformation, "x") { editor.syncFromField(fieldChanged = true) }
            assertEquals("axbc", editor.blockField.text.toString())
        } finally {
            StaleWebCaret.enabled = false
        }
    }

    /** Finding 2: a remote merge of the block being typed in keeps the caret and focus on the same characters. */
    @Test
    fun aRemoteMergeKeepsTheCaretOnItsCharactersInTheTargetBlock() = runTest {
        val fixture = openEditor("one", "two")
        val editor = fixture.editor
        val (first, second) = editor.blocks.map { it.id }
        editor.activate(second, CaretPlacement.AtOffset(3))
        editor.type("x")
        runBlocking {
            assertIs<SubmitResult.Committed>(fixture.store.writer.submit(listOf(Change.BlockMerge(second, into = first))))
            editor.reloadFromStore()
        }
        assertEquals(first, editor.activeBlockId, "still editing, in the block the characters went to")
        assertEquals("onetwox", editor.blockField.text.toString())
        assertEquals(FieldRange(7), editor.blockField.selection)
        editor.type("y")
        settle(fixture)
        assertEquals(listOf("onetwoxy"), fixture.store.loadBlocks(pageId).map { it.text })
    }

    /**
     * R5.4 browser scenario 2: the merge reached the store while the typist kept typing (the editor reloads only when the
     * typing pauses). Her writes since went to the merged-away block's tombstones in the trash (the server routed them to
     * the target), so at the reload no live block showed her last characters: the follow found nothing, the editor ended
     * editing (no focus) and her next keys were lost. The store routes them to the target as the server does.
     */
    @Test
    fun aRemoteMergeWhileTypingContinuesFollowsWithTheTypingWrittenSince() = runTest {
        val fixture = openEditor("one", "two")
        val editor = fixture.editor
        val (first, second) = editor.blocks.map { it.id }
        editor.activate(second, CaretPlacement.AtOffset(3))
        editor.type("x")
        editor.emitPending()
        settle(fixture)
        runBlocking { assertIs<SubmitResult.Committed>(fixture.store.writer.submit(listOf(Change.BlockMerge(second, into = first)))) }
        // Typing goes on before any reload: written to the merged-away block's tombstones.
        editor.type("yz")
        editor.emitPending()
        runBlocking {
            fixture.store.writer.awaitIdle()
            editor.reloadFromStore()
        }
        assertEquals(first, editor.activeBlockId, "still editing, in the block the characters went to")
        assertEquals("onetwoxyz", editor.blockField.text.toString())
        assertEquals(FieldRange(9), editor.blockField.selection)
        editor.type("!")
        settle(fixture)
        assertEquals(listOf("onetwoxyz!"), fixture.store.loadBlocks(pageId).map { it.text })
    }

    /** Finding 3: a fast web-style burst with Enter and store reloads in between keeps every character in order. */
    @Test
    fun aFastBurstWithEnterAndReloadsKeepsEveryCharacterInOrder() = runTest {
        val fixture = openEditor("start")
        val editor = fixture.editor
        fixture.editing.othersPresentSource.value = { kotlinx.coroutines.flow.flowOf(true) }
        testScheduler.runCurrent()
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(5))
        val burst = " the quick brown fox jumps over the lazy dog wn"
        val expected = ArrayList<String>()
        var line = "start"
        for ((index, character) in (burst + burst).withIndex()) {
            if (index % 23 == 22) {
                editor.enter()
                expected += line
                line = ""
                testScheduler.advanceTimeBy(80)
                testScheduler.runCurrent()
            }
            editor.typeAsPlatform(character.toString())
            line += character
            testScheduler.advanceTimeBy(30)
            testScheduler.runCurrent()
            if (index % 5 == 4) runBlocking { editor.reloadFromStore() }
        }
        expected += line
        settle(fixture)
        assertEquals(expected, fixture.store.loadBlocks(pageId).map { it.text })
        assertEquals(expected, fixture.texts)
    }

    // endregion
}
