package io.hiki.app.editor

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

/** Minimal regressions for editor bugs MultiEditorFuzzTest found (docs/rtc.md §8). */
class RtcHardeningRegressionTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-rtc-regression").toFile()
    private val openStores = ArrayList<HikiStore>()
    private val pageId = PageId.generate()

    @AfterTest
    fun cleanUp() {
        runBlocking { openStores.forEach { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private suspend fun TestScope.openEditor(vararg texts: String): PageEditorState {
        val store = openDesktopStore(dataDirectory).also(openStores::add)
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        assertIs<SubmitResult.Committed>(store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates))
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), backgroundScope, pageTitle = { "Page" }, nowMillis = { testScheduler.currentTime })
        return editing.open(pageId)
    }

    /**
     * A caret restored by number (undo's caret, a command's result) after someone else's edit shifted the text can fall
     * between the two halves of an emoji; Enter there cut it in half (a lone surrogate the server refuses).
     */
    @Test
    fun aCaretIsNeverPlacedInsideAnEmoji() = runTest {
        val editor = openEditor("a😀b")
        editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(2))
        assertEquals(FieldRange(1), editor.blockField.selection, "moved to the emoji's start")
        editor.blockField.edit { selection = FieldRange(4, 2) }
        editor.syncFromField()
        assertEquals(FieldRange(4, 1), editor.blockField.selection)
        editor.blockField.edit { selection = FieldRange(2) }
        editor.syncFromField()
        editor.enter()
        assertEquals(listOf("a", "😀b"), editor.blocks.map { it.text })
    }
}
