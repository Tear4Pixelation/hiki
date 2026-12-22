package io.hiki.app.editor

import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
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
import kotlin.test.assertIs
import androidx.compose.ui.text.TextRange as FieldRange

/**
 * Undo and redo of text edits bring back exactly the text before each undo step, in order (user report: "when in
 * contact with math blocks the undo order gets weird, and sometimes word order changes"). Edits go through the field's
 * input transformation, as the user's keystrokes do (math blocks rewrite their fences there, docs/ui-math.md).
 */
class UndoTextOrderTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-undo-order-test").toFile()
    private val openStores = ArrayList<HikiStore>()
    private val pageId = PageId.generate()

    @AfterTest
    fun cleanUp() {
        runBlocking { openStores.forEach { store -> runCatching { store.close() } } }
        dataDirectory.deleteRecursively()
    }

    private suspend fun TestScope.openEditor(vararg texts: String): PageEditorState {
        val store = openDesktopStore(dataDirectory).also(openStores::add)
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        assertIs<SubmitResult.Committed>(
            store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates),
        )
        val editing = PageEditing(
            HikiEditorStore(store),
            UndoManager(),
            backgroundScope,
            pageTitle = { "Page" },
            nowMillis = { testScheduler.currentTime },
        )
        val editor = editing.open(pageId)
        editor.reloadFromStore()
        return editor
    }

    /** One user edit of the field: [range] replaced by [inserted], through the input transformation and change list. */
    private fun PageEditorState.editAsUser(range: FieldRange, inserted: String) {
        val editAsUser = TextFieldState::class.java.methods.first { it.name == "editAsUser\$org_jetbrains_compose_foundation_foundation\$default" }
        val edit = { buffer: TextFieldBuffer ->
            buffer.replace(range.min, range.max, inserted)
            buffer.selection = FieldRange(range.min + inserted.length)
        }
        editAsUser.invoke(null, blockField, blockInputTransformation, false, null, edit, 6, null)
        syncFromField(fieldChanged = true)
    }

    /** Types [text] one character per edit at the caret. */
    private fun PageEditorState.typeKeys(text: String) {
        for (character in text) editAsUser(blockField.selection, character.toString())
    }

    private fun PageEditorState.backspace(times: Int = 1) {
        repeat(times) {
            val caret = blockField.selection.min
            editAsUser(FieldRange(caret - 1, caret), "")
        }
    }

    private fun PageEditorState.placeCaret(offset: Int) {
        blockField.edit { selection = FieldRange(offset) }
        syncFromField()
    }

    private val PageEditorState.text: String get() = blocks.single().text

    /** A pause long enough to write the typing and to start a new undo group. */
    private suspend fun TestScope.pause(editor: PageEditorState) {
        testScheduler.advanceTimeBy(2_000)
        testScheduler.runCurrent()
        editor.flush()
        testScheduler.runCurrent()
    }

    /**
     * Undoes every step recorded in [history] (the text before each step, oldest first), checking the text after each
     * undo, then redoes them all, checking again.
     */
    private suspend fun undoAndRedo(editor: PageEditorState, history: List<String>, finalText: String) {
        for (index in history.indices.reversed()) {
            assertIs<HistoryOutcome.Applied>(editor.undo(), "undo of step $index")
            assertEquals(history[index], editor.text, "after undoing step $index (history ${history.map { "\"$it\"" }})")
        }
        for (index in history.indices) {
            assertIs<HistoryOutcome.Applied>(editor.redo(), "redo of step $index")
            val expected = if (index + 1 < history.size) history[index + 1] else finalText
            assertEquals(expected, editor.text, "after redoing step $index")
        }
    }

    /** Ctrl+Backspace as the field does it: the word before the caret (and the spaces after it) deleted in one edit. */
    private fun PageEditorState.deleteWordBackward() {
        val text = blockField.text.toString()
        val caret = blockField.selection.min
        var start = caret
        while (start > 0 && text[start - 1].isWhitespace()) start--
        while (start > 0 && !text[start - 1].isWhitespace()) start--
        editAsUser(FieldRange(start, caret), "")
    }

    /** Runs [edit] as one undo step of [history] (records the text before it). */
    private suspend fun TestScope.step(editor: PageEditorState, history: MutableList<String>, pauseAfter: Boolean = true, edit: () -> Unit) {
        history += editor.text
        edit()
        if (pauseAfter) pause(editor) else testScheduler.advanceTimeBy(100)
    }

    /** User report: type, Ctrl+Backspace, Ctrl+Z gave wrong text; the deleted word is its own step. */
    @Test
    fun ctrlBackspaceRightAfterTypingIsItsOwnUndoStep() = runTest {
        val editor = openEditor("")
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0))
        val history = ArrayList<String>()
        step(editor, history, pauseAfter = false) { editor.typeKeys("hello ") }
        step(editor, history, pauseAfter = false) { editor.typeKeys("world") }
        step(editor, history) { editor.deleteWordBackward() }
        assertEquals(listOf("", "hello ", "hello world"), history)
        undoAndRedo(editor, history, "hello ")
    }

    @Test
    fun ctrlBackspaceAfterTheTypingWasWrittenIsItsOwnUndoStep() = runTest {
        val editor = openEditor("")
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0))
        val history = ArrayList<String>()
        step(editor, history, pauseAfter = false) { editor.typeKeys("hello ") }
        step(editor, history, pauseAfter = false) {
            editor.typeKeys("world")
            // Written (the half-second debounce), still within the second of one typing group.
            testScheduler.advanceTimeBy(600)
            testScheduler.runCurrent()
        }
        step(editor, history) { editor.deleteWordBackward() }
        undoAndRedo(editor, history, "hello ")
    }

    /** Found by the first reproduction: text typed, written, then deleted in the same second came back on undo ("lo"). */
    @Test
    fun deletingWhatWasTypedAndWrittenIsUndoneStepByStep() = runTest {
        val editor = openEditor("")
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0))
        val history = ArrayList<String>()
        // Backspace fixing a typo stays in the typing step (TypingStep): one undo takes both, and leaves nothing behind.
        step(editor, history) {
            editor.typeKeys("hello")
            testScheduler.advanceTimeBy(700)
            testScheduler.runCurrent()
            editor.backspace(2)
        }
        undoAndRedo(editor, history, "hel")
    }

    @Test
    fun deletingTextTypedInAnEarlierStepIsUndoneStepByStep() = runTest {
        val editor = openEditor("")
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0))
        val history = ArrayList<String>()
        step(editor, history) { editor.editAsUser(editor.blockField.selection, "hello world") }
        step(editor, history) { editor.editAsUser(FieldRange(6, 11), "") }
        undoAndRedo(editor, history, "hello ")
    }

    @Test
    fun ctrlBackspaceInsideInlineMathIsUndoneStepByStep() = runTest {
        val start = "see \$x + yy\$ ok"
        val editor = openEditor(start)
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(start.indexOf("yy") + 2))
        val history = ArrayList<String>()
        step(editor, history, pauseAfter = false) { editor.typeKeys("zz") }
        step(editor, history) { editor.deleteWordBackward() }
        assertEquals("see \$x + \$ ok", editor.text)
        undoAndRedo(editor, history, editor.text)
    }

    @Test
    fun ctrlBackspaceInAMathBlockBodyIsUndoneStepByStep() = runTest {
        val start = "\$\$\nx + yy\n\$\$"
        val editor = openEditor(start)
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(start.indexOf("yy") + 2))
        val history = ArrayList<String>()
        step(editor, history, pauseAfter = false) { editor.typeKeys("zz") }
        step(editor, history) { editor.deleteWordBackward() }
        assertEquals("\$\$\nx + \n\$\$", editor.text)
        undoAndRedo(editor, history, editor.text)
    }

    @Test
    fun ctrlBackspaceInTheBlockAfterAMathBlockIsUndoneStepByStep() = runTest {
        val editor = openEditor("\$\$\nx^2\n\$\$", "")
        editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(0))
        val history = ArrayList<List<String>>()
        suspend fun mathStep(pauseAfter: Boolean, edit: () -> Unit) {
            history += editor.blocks.map { it.text }
            edit()
            if (pauseAfter) pause(editor) else testScheduler.advanceTimeBy(100)
        }
        mathStep(pauseAfter = false) { editor.typeKeys("hello ") }
        mathStep(pauseAfter = false) { editor.typeKeys("world") }
        mathStep(pauseAfter = true) { editor.deleteWordBackward() }
        val final = editor.blocks.map { it.text }
        for (index in history.indices.reversed()) {
            assertIs<HistoryOutcome.Applied>(editor.undo())
            assertEquals(history[index], editor.blocks.map { it.text }, "after undoing step $index")
        }
        for (index in history.indices) {
            assertIs<HistoryOutcome.Applied>(editor.redo())
            assertEquals(if (index + 1 < history.size) history[index + 1] else final, editor.blocks.map { it.text }, "after redoing step $index")
        }
    }

    @Test
    fun openingAMathBlockByTypingIsUndoneStepByStep() = runTest {
        val editor = openEditor("")
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0))
        val history = ArrayList<String>()
        step(editor, history) { editor.typeKeys("\$\$") }
        step(editor, history) { editor.typeKeys("x^2") }
        step(editor, history) { editor.typeKeys("+y") }
        assertEquals("\$\$\nx^2+y\n\$\$", editor.text)
        undoAndRedo(editor, history, editor.text)
    }

    @Test
    fun aLineBreakInAOneLineMathBlockIsUndoneStepByStep() = runTest {
        val editor = openEditor("\$\$a + b\$\$")
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(5))
        val history = ArrayList<String>()
        step(editor, history) { editor.typeKeys("c") }
        // A line break pasted into the body: the one-line block takes the fenced form (MathBlockBody.normalize).
        step(editor, history) { editor.editAsUser(editor.blockField.selection, "\\\\\nd") }
        step(editor, history) { editor.typeKeys("ef") }
        undoAndRedo(editor, history, editor.text)
    }

    /** Types [text] key by key, slowly: each word (with the spaces after it) is one undo step of [history]. */
    private suspend fun TestScope.typeWordsSlowly(editor: PageEditorState, history: MutableList<String>, text: String) {
        for (word in Regex("\\S*\\s*").findAll(text).map { it.value }.filter { it.isNotEmpty() }) {
            step(editor, history) { editor.typeKeys(word) }
        }
    }

    private enum class DeleteKind { BackspacePerCharacter, CtrlBackspace, SelectAndDelete, Cut }

    private fun PageEditorState.deleteAsUser(kind: DeleteKind) {
        val end = blockField.text.length
        when (kind) {
            DeleteKind.BackspacePerCharacter -> backspace(3)
            DeleteKind.CtrlBackspace -> deleteWordBackward()
            // "world" selected, then Delete (a cut changes the field the same way).
            DeleteKind.SelectAndDelete, DeleteKind.Cut -> {
                val start = blockField.text.indexOf("world")
                editAsUser(FieldRange(start, start + 5), "")
            }
        }
        if (kind == DeleteKind.Cut) placeCaret(end - 5)
    }

    /**
     * The user's report: write a sentence slowly, delete (any kind), undo, type something, undo several times: each undo
     * goes back exactly one step, and redo forward again.
     */
    private suspend fun TestScope.deleteUndoTypeThenUndo(kind: DeleteKind, prefix: String) {
        val editor = openEditor(prefix)
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(prefix.length))
        val history = ArrayList<String>()
        typeWordsSlowly(editor, history, "hello world; this is text")
        val written = editor.text
        editor.deleteAsUser(kind)
        pause(editor)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(written, editor.text, "$kind: the undo brings the deleted text back")
        editor.placeCaret(editor.blockField.text.length)
        step(editor, history) { editor.typeKeys("!") }
        undoAndRedo(editor, history, "$written!")
    }

    @Test
    fun deleteUndoTypeThenUndoWithBackspace() = runTest { deleteUndoTypeThenUndo(DeleteKind.BackspacePerCharacter, "") }

    @Test
    fun deleteUndoTypeThenUndoWithCtrlBackspace() = runTest { deleteUndoTypeThenUndo(DeleteKind.CtrlBackspace, "") }

    @Test
    fun deleteUndoTypeThenUndoWithSelectAndDelete() = runTest { deleteUndoTypeThenUndo(DeleteKind.SelectAndDelete, "") }

    @Test
    fun deleteUndoTypeThenUndoWithCut() = runTest { deleteUndoTypeThenUndo(DeleteKind.Cut, "") }

    @Test
    fun deleteUndoTypeThenUndoAfterInlineMath() = runTest { deleteUndoTypeThenUndo(DeleteKind.CtrlBackspace, "see \$x^2\$ ") }

    @Test
    fun deleteUndoTypeThenUndoInAMathBlockBody() = runTest {
        val start = "\$\$\nx\n\$\$"
        val editor = openEditor(start)
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(3))
        val history = ArrayList<String>()
        typeWordsSlowly(editor, history, "a + b ")
        val written = editor.text
        editor.backspace(4)
        pause(editor)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals(written, editor.text)
        step(editor, history) { editor.typeKeys("c") }
        undoAndRedo(editor, history, editor.text)
    }

    /**
     * Text typed into the middle of earlier typing, both undone, both redone: the redone middle lands where it was typed
     * (it came out in front of everything: "XYabcd"), with no math involved.
     */
    @Test
    fun textTypedIntoEarlierTypingIsRedoneInPlace() = runTest {
        val editor = openEditor("")
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0))
        val history = ArrayList<String>()
        step(editor, history) { editor.typeKeys("abcd") }
        editor.placeCaret(2)
        step(editor, history) { editor.typeKeys("XY") }
        undoAndRedo(editor, history, "abXYcd")
    }

    /** One platform edit as the web and desktop input methods deliver it: the WHOLE text replaced (docs/rtc.md §4.3). */
    private fun PageEditorState.editAsPlatformInput(range: FieldRange, inserted: String) {
        val newText = blockField.text.toString().replaceRange(range.min, range.max, inserted)
        val editAsUser = TextFieldState::class.java.methods.first { it.name == "editAsUser\$org_jetbrains_compose_foundation_foundation\$default" }
        val edit = { buffer: TextFieldBuffer ->
            buffer.replace(0, buffer.length, newText)
            buffer.selection = FieldRange(range.min + inserted.length)
        }
        editAsUser.invoke(null, blockField, blockInputTransformation, false, null, edit, 6, null)
        syncFromField(fieldChanged = true)
    }

    /**
     * Coordinator report: after an undo, text sometimes appeared at the END of the block. A word deleted (middle or
     * last), then typing at the end, then undo twice: the word comes back exactly where it was (the full text is
     * compared, so the place is checked), and redo too. [platformInput]: every edit as a whole-text replace (the web).
     */
    private suspend fun TestScope.deleteThenTypeAtTheEnd(start: String, deleted: String, typed: String, platformInput: Boolean) {
        val editor = openEditor(start)
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0))
        fun edit(range: FieldRange, inserted: String) = if (platformInput) editor.editAsPlatformInput(range, inserted) else editor.editAsUser(range, inserted)
        val history = ArrayList<String>()
        val wordStart = start.indexOf(deleted)
        step(editor, history) { edit(FieldRange(wordStart, wordStart + deleted.length), "") }
        val bodyEnd = editor.text.lastIndexOf("\n\$\$").takeIf { start.startsWith("\$\$") } ?: editor.text.length
        editor.placeCaret(bodyEnd)
        step(editor, history) { for (character in typed) edit(editor.blockField.selection, character.toString()) }
        val final = editor.text
        assertEquals(start.replaceFirst(deleted, "").let { if (start.startsWith("\$\$")) it.replace("\n\$\$", typed + "\n\$\$") else it + typed }, final)
        undoAndRedo(editor, history, final)
    }

    @Test
    fun aDeletedMiddleWordComesBackInPlaceAfterTypingAtTheEnd() = runTest { deleteThenTypeAtTheEnd("one two three", "two ", "four", platformInput = false) }

    @Test
    fun aDeletedLastWordComesBackInPlaceAfterTypingAtTheEnd() = runTest { deleteThenTypeAtTheEnd("one two three", "three", "four", platformInput = false) }

    @Test
    fun aDeletedMiddleWordComesBackInPlaceWithPlatformInput() = runTest { deleteThenTypeAtTheEnd("one two three", "two ", "four", platformInput = true) }

    @Test
    fun aDeletedLastWordComesBackInPlaceWithPlatformInput() = runTest { deleteThenTypeAtTheEnd("one two three", "three", "four", platformInput = true) }

    @Test
    fun aDeletedTermOfAMathBodyComesBackInPlace() = runTest { deleteThenTypeAtTheEnd("\$\$\na + b + c\n\$\$", "b + ", "d", platformInput = false) }

    @Test
    fun aDeletedTermOfAMathBodyComesBackInPlaceWithPlatformInput() = runTest { deleteThenTypeAtTheEnd("\$\$\na + b + c\n\$\$", "b + ", "d", platformInput = true) }

    /** The same, all typed in the session first (only this device's ids, re-created by the undo), then the 5 steps. */
    @Test
    fun typedTextWithADeletedMiddleWordComesBackInPlace() = runTest {
        val editor = openEditor("")
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0))
        val history = ArrayList<String>()
        typeWordsSlowly(editor, history, "one two three")
        step(editor, history) { editor.editAsUser(FieldRange(4, 8), "") }
        editor.placeCaret(editor.text.length)
        step(editor, history) { editor.typeKeys("!") }
        assertEquals("one three!", editor.text)
        undoAndRedo(editor, history, "one three!")
    }

    /** Coordinator lead: typing right after an undo (before any reload of the block), in the middle, then undo again. */
    @Test
    fun typingInTheMiddleRightAfterAnUndoIsUndoneInPlace() = runTest {
        val editor = openEditor("")
        editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0))
        val history = ArrayList<String>()
        typeWordsSlowly(editor, history, "one two three")
        editor.deleteWordBackward()
        pause(editor)
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertEquals("one two three", editor.text)
        editor.placeCaret(4)
        step(editor, history) { editor.typeKeys("X") }
        assertEquals("one Xtwo three", editor.text)
        undoAndRedo(editor, history, "one Xtwo three")
    }
}
