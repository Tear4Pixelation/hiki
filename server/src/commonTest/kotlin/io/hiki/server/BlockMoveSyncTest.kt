package io.hiki.server

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.PushResult
import io.hiki.core.text.BlockText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * RTC R5.4, block moves on the server (docs/rtc-r5.md §5): `text_moves`, routing of late deltas and splits, concurrent
 * merges, a merge into a deleted block, older apps' splits, and a reset of a block whose characters moved. Common, so
 * the native release test (`:server:linuxX64ReleaseTest`) runs it too.
 */
class BlockMoveSyncTest {
    private class TestClock : kotlin.time.Clock {
        @kotlin.concurrent.Volatile
        private var current: kotlin.time.Instant = kotlin.time.Instant.parse("2026-11-28T10:00:00Z")

        override fun now(): kotlin.time.Instant = current

        fun advance(duration: Duration) {
            current += duration
        }
    }

    private val secret = newServerSecret()
    private val clock = TestClock()

    private fun withService(body: suspend (SyncService) -> Unit) = runBlocking {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope, secret = secret, clock = clock)
        try {
            body(service)
        } finally {
            service.close()
            scope.cancel()
        }
    }

    private suspend fun blockOf(service: SyncService, blockId: BlockId): Block = service.readState { view, _ -> view.block(blockId) }!!

    private suspend fun stateOf(service: SyncService, blockId: BlockId): BlockText = BlockTexts.stateOf(blockOf(service, blockId))!!

    private suspend fun count(service: SyncService, sql: String): Long = service.runOnReader { executor -> executor.queryBlocking(sql) { it.long(0) }.single() }

    private suspend fun accepted(service: SyncService, device: TestDevice, vararg changes: Change) =
        assertEquals(listOf(PushResult.Accepted), service.push(listOf(device.operation(*changes))))

    private suspend fun page(service: SyncService, device: TestDevice, vararg blocks: Pair<BlockId, String>): PageId {
        val page = PageId.generate()
        accepted(service, device, createPage(page), *blocks.mapIndexed { index, (id, text) -> createBlock(id, page, text, key = "a$index") }.toTypedArray())
        return page
    }

    @Test
    fun typingIntoTheTailDuringAnEnterLandsInTheNewBlock() = withService { service ->
        val alice = TestDevice()
        val bob = TestDevice()
        val block = BlockId.generate()
        page(service, alice, block to "Hello brave world")
        val before = stateOf(service, block)
        // Alice presses Enter after "Hello"; Bob, who hasn't seen it, types in "world" and deletes "brave".
        val newBlock = BlockId.generate()
        accepted(service, alice, Change.BlockSplit(block, newBlock, FractionalIndex("a05"), before.idAt(4).toString()))
        assertTrue(count(service, "SELECT COUNT(*) FROM text_moves") >= 1)
        val bobs = before.copy()
        val typed = bobs.insert(bob.deviceId, 15, "!!") + bobs.delete(5, 6)
        accepted(service, bob, Change.BlockTextDelta(block, typed))
        assertEquals("Hello", blockOf(service, block).text)
        assertEquals(" wor!!ld", blockOf(service, newBlock).text)
        val stored = service.log().operations.last().operation
        assertTrue(stored.changes.all { it is Change.BlockTextDelta && it.blockId == newBlock }, "stored as routed: $stored")
        assertEquals(1L, service.health().epochs!!.routedOperations)
    }

    /**
     * A delta on moved text whose origins came out crossed (a device's view of the block differs from the server's after
     * moves; live editor fuzz seed 95, non-live 106) is re-anchored, not refused: the typed text arrives. On a block that
     * never took part in a move a crossed delta stays refused (EpochResetTest.theServerRefusesADeltaWithCrossedOrigins).
     */
    @Test
    fun crossedOriginsOnMovedTextAreReanchoredNotRefused() = withService { service ->
        val alice = TestDevice()
        val bob = TestDevice()
        val block = BlockId.generate()
        page(service, alice, block to "abcdef")
        val newBlock = BlockId.generate()
        accepted(service, alice, Change.BlockSplit(block, newBlock, FractionalIndex("a05"), stateOf(service, block).idAt(2).toString()))
        val moved = stateOf(service, newBlock)
        val crossed = io.hiki.core.text.TextDelta(
            moved.seedVersion,
            inserts = listOf(io.hiki.core.text.TextInsert(io.hiki.core.text.CharId(bob.deviceId, 0), originLeft = moved.idAt(2), originRight = moved.idAt(0), text = "X")),
        )
        accepted(service, bob, Change.BlockTextDelta(newBlock, crossed))
        val text = blockOf(service, newBlock).text
        assertTrue("X" in text && text.replace("X", "") == "def", text)
    }

    @Test
    fun concurrentMergesOfOneBlockDuplicateNothing() = withService { service ->
        val alice = TestDevice()
        val bob = TestDevice()
        val first = BlockId.generate()
        val second = BlockId.generate()
        page(service, alice, first to "one ", second to "two")
        accepted(service, alice, Change.BlockMerge(second, into = first))
        accepted(service, bob, Change.BlockMerge(second, into = first))
        assertEquals("one two", blockOf(service, first).text)
        assertTrue(blockOf(service, second).deleted)
    }

    @Test
    fun typingIntoABlockMergedAwayLandsInTheMergedText() = withService { service ->
        val alice = TestDevice()
        val bob = TestDevice()
        val first = BlockId.generate()
        val second = BlockId.generate()
        val page = page(service, alice, first to "one ", second to "two")
        val bobsView = stateOf(service, second).copy()
        accepted(service, alice, Change.BlockMerge(second, into = first))
        accepted(service, bob, Change.BlockTextDelta(second, bobsView.insert(bob.deviceId, 3, "!") + bobsView.insert(bob.deviceId, 0, "<")))
        assertEquals("one <two!", blockOf(service, first).text)
        // No conflict copy: nothing went into the trash.
        assertEquals(1, service.readState { view, _ -> view.blocksOfPage(page).count { !it.deleted } })
    }

    @Test
    fun aSecondEnterWhoseCharacterMovedSplitsItsHolder() = withService { service ->
        val alice = TestDevice()
        val bob = TestDevice()
        val block = BlockId.generate()
        val page = page(service, alice, block to "abcdefgh")
        val before = stateOf(service, block)
        val aliceNew = BlockId.generate()
        accepted(service, alice, Change.BlockSplit(block, aliceNew, FractionalIndex("a05"), before.idAt(1).toString()))
        val bobNew = BlockId.generate()
        accepted(service, bob, Change.BlockSplit(block, bobNew, FractionalIndex("a05"), before.idAt(4).toString()))
        assertEquals("ab", blockOf(service, block).text)
        assertEquals("cde", blockOf(service, aliceNew).text)
        assertEquals("fgh", blockOf(service, bobNew).text)
        val order = service.readState { view, _ -> view.blocksOfPage(page).filter { !it.deleted }.sortedWith(io.hiki.core.model.blockOrder).map { it.id } }
        assertEquals(listOf(block, aliceNew, bobNew), order, "the new block right after the one that held the characters")
    }

    @Test
    fun aMergeIntoADeletedBlockKeepsACopy() = withService { service ->
        val alice = TestDevice()
        val bob = TestDevice()
        val first = BlockId.generate()
        val second = BlockId.generate()
        val page = page(service, alice, first to "one", second to "two")
        accepted(service, bob, Change.BlockDelete(first))
        accepted(service, alice, Change.BlockMerge(second, into = first))
        val live = service.readState { view, _ -> view.blocksOfPage(page).filter { !it.deleted }.map { it.text } }
        assertTrue(live.any { "two" in it }, "the merged text is not silently in the trash: $live")
    }

    @Test
    fun anOlderAppsEnterByDeleteAndCreateStillWorks() = withService { service ->
        val old = TestDevice()
        val block = BlockId.generate()
        val page = page(service, old, block to "Hello world")
        accepted(service, old, Change.BlockEditText(block, "Hello", 1), createBlock(BlockId.generate(), page, " world", key = "a5"))
        assertEquals(listOf("Hello", " world"), service.readState { view, _ -> view.blocksOfPage(page).sortedWith(io.hiki.core.model.blockOrder).map { it.text } })
    }

    @Test
    fun routedTypingIntoATargetResetSinceIsTranslated() = withService { service ->
        service.reseedSettings = ReseedSettings(softFactor = 0, softBytes = 1, idle = Duration.ZERO)
        val alice = TestDevice()
        val bob = TestDevice()
        val block = BlockId.generate()
        page(service, alice, block to "Hello brave world")
        val before = stateOf(service, block)
        val newBlock = BlockId.generate()
        accepted(service, alice, Change.BlockSplit(block, newBlock, FractionalIndex("a05"), before.idAt(4).toString()))
        clock.advance(1.hours)
        service.reseedIdleBlocks(ReseedSettings(softFactor = 0, softBytes = 1, idle = Duration.ZERO))
        assertTrue(blockOf(service, newBlock).reseededAt != null, "the new block was reset")
        accepted(service, bob, Change.BlockTextDelta(block, before.copy().insert(bob.deviceId, 12, "X")))
        assertEquals(" brave Xworld", blockOf(service, newBlock).text)
    }

    /**
     * The undo of a merge (a split into the merged block, which it restores) whose `after` character once moved into
     * that very block: Enter moved "efgh" into the new block, the new block was reset (its items renamed, so the merge
     * back appended them instead of reviving them in place, and `text_moves` has no move of the old ids back), then
     * Backspace merged it, then undo. `after` is the source's tombstone of "h", which the move log places in the merged
     * block; routed there, the split went "into the block itself" and the server refused the undo (editor fuzz seed 38).
     */
    @Test
    fun theUndoOfAMergeWhoseCharacterMovedIntoTheMergedBlockSplitsWhereItWasWritten() = withService { service ->
        val alice = TestDevice()
        val block = BlockId.generate()
        val page = page(service, alice, block to "abcdefgh")
        val before = stateOf(service, block)
        val newBlock = BlockId.generate()
        accepted(service, alice, Change.BlockSplit(block, newBlock, FractionalIndex("a05"), before.idAt(3).toString()))
        clock.advance(1.hours)
        // Only the new block is reset (the larger state: its moved ids are qualified); the source keeps its tombstones.
        service.reseedIdleBlocks(ReseedSettings(softFactor = 0, softBytes = 1, idle = Duration.ZERO, maxSoftPerRun = 1))
        assertTrue(blockOf(service, newBlock).reseededAt != null, "the new block was reset")
        assertEquals(null, blockOf(service, block).reseededAt, "the source was not")
        // Backspace at the start of the new block merges it back; its undo is computed on the state before (the editor's).
        val merge = Change.BlockMerge(newBlock, into = block)
        val undo = service.readState { view, _ -> io.hiki.core.operations.invert(merge, view) }
        val split = undo.map { it.change }.filterIsInstance<Change.BlockSplit>().single()
        assertEquals(before.idAt(7).toString(), split.after, "after the source's tombstone of the moved \"h\"")
        accepted(service, alice, merge)
        assertEquals("abcdefgh", blockOf(service, block).text)
        assertTrue(blockOf(service, newBlock).deleted)
        accepted(service, alice, split)
        assertEquals("abcd", blockOf(service, block).text, "split after ${split.after}")
        assertEquals("efgh", blockOf(service, newBlock).text)
        assertTrue(!blockOf(service, newBlock).deleted, "the merged block is back")
        val order = service.readState { view, _ -> view.blocksOfPage(page).filter { !it.deleted }.sortedWith(io.hiki.core.model.blockOrder).map { it.id } }
        assertEquals(listOf(block, newBlock), order)
    }
}
