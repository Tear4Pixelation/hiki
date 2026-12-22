package io.hiki.storage

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** docs/rtc.md §2.4, "Clock allocation": every text id of a device comes from one persisted, monotonic counter. */
class TextClockAllocationTest {
    private val directory = newTestDirectory()
    private val pageId = PageId.generate()
    private val blockId = BlockId.generate()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private suspend fun SqliteHikiStore.block() = loadAllBlocks().single { it.id == blockId }

    private suspend fun SqliteHikiStore.createBlock(text: String) {
        commit(listOf(Change.PageCreate(pageId, null, FractionalIndex("a0"), "Page"), Change.BlockCreate(blockId, pageId, FractionalIndex("a0"), text)))
    }

    /**
     * Two editors of one device on the same stored state (two windows, or the editor and another local writer) both
     * type before either write lands: with clocks from the state they would pick the same ids, and the second insert
     * would be skipped everywhere as a duplicate. From the device's counter they can't.
     */
    @Test
    fun twoReplicasOnTheSameStoredStateNeverPickTheSameIds() = runTest {
        val store = openTestStore(directory)
        store.createBlock("ab")
        val stored = store.block()
        val first = BlockTexts.stateOf(stored)!!
        val second = BlockTexts.stateOf(stored)!!
        val firstDelta = first.insert(store.deviceId, 1, "X", store.writer.textClocks)
        val secondDelta = second.insert(store.deviceId, 1, "Y", store.writer.textClocks)
        assertTrue(firstDelta.inserts.single().id != secondDelta.inserts.single().id)
        store.commit(listOf(Change.BlockTextDelta(blockId, firstDelta)))
        val written = store.writer.submit(listOf(Change.BlockTextDelta(blockId, secondDelta)))
        assertEquals(secondDelta, assertIs<Change.BlockTextDelta>(assertIs<SubmitResult.Committed>(written).operation.changes.single()).delta, "no re-numbering needed")
        assertTrue(store.block().text in setOf("aXYb", "aYXb"), "both characters arrived: ${store.block().text}")
        store.close()
    }

    @Test
    fun theCounterSurvivesARestartAndPassesEveryWrittenClock() = runTest {
        val store = openTestStore(directory)
        store.createBlock("")
        // A delta whose ids did not come from the counter (a test, an old outbox): the counter moves past them.
        val delta = BlockTexts.stateOf(store.block())!!.insert(store.deviceId, 0, "0123456789")
        store.commit(listOf(Change.BlockTextDelta(blockId, delta)))
        assertTrue(store.writer.textClocks.next >= 10)
        val before = store.writer.textClocks.next
        store.close()

        val reopened = openTestStore(directory)
        assertEquals(before, reopened.writer.textClocks.next, "persisted as device.next_text_clock")
        val next = BlockTexts.stateOf(reopened.block())!!.insert(reopened.deviceId, 0, "z", reopened.writer.textClocks)
        assertTrue(next.inserts.single().id.clock >= before)
        reopened.close()
    }

    @Test
    fun theWritersOwnIdsComeFromTheCounterToo() = runTest {
        val store = openTestStore(directory)
        store.createBlock("hello")
        // The editor holds unwritten ids of the counter (typing not emitted yet)…
        val editorState = BlockTexts.stateOf(store.block())!!
        val unwritten = editorState.insert(store.deviceId, 5, "!", store.writer.textClocks)
        // …while a full-text write of the editor's commands is diffed in the writer (the client rule, §2.4).
        val bold = store.writer.submit(listOf(Change.BlockEditText(blockId, "**hello**", baseTextVersion = store.block().textVersion)), fullTextAsDeltas = true)
        val boldDelta = assertIs<Change.BlockTextDelta>(assertIs<SubmitResult.Committed>(bold).operation.changes.single()).delta
        val unwrittenId = unwritten.inserts.single().id
        assertTrue(boldDelta.inserts.none { insert -> unwrittenId.clock in insert.id.clock until insert.id.clock + insert.text.length })
        store.commit(listOf(Change.BlockTextDelta(blockId, unwritten)))
        val text = store.block().text
        assertTrue(text == "**hello**!" || text == "**hello!**", "the typed \"!\" arrived, not skipped as a duplicate: $text")
        store.close()
    }
}
