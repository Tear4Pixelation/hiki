package io.hiki.core.operations

import io.hiki.core.model.DeviceId
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.position
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Found by MultiEditorFuzzTest (docs/rtc.md §2.4): a device creates a block (Enter) and types into it before the create
 * is confirmed. Locally the block is at text version 0, on the server at 1; seeded by version, the delta named ids the
 * server didn't have and was refused as a stale seed: the typing was lost from the page.
 */
class PendingBlockSeedTest {
    private val alice = DeviceId(uuid(0xA1))
    private val fixtures = OperationFixtures(alice)
    private val pageOne = page(fixtures.pageId())
    private val blockId = fixtures.blockId()

    @Test
    fun typingIntoABlockBeforeItsCreateIsConfirmedIntegratesOnTheServer() = runTest {
        val create = fixtures.operation(Change.BlockCreate(blockId, pageOne.id, position("a1"), "new 😀 block"))
        val local = InMemoryStateView(listOf(pageOne))
        assertIs<ApplyResult.Applied>(applyOperation(local, create, ApplyContext.Local)).also { local.write(it.rowWrites) }
        assertEquals(0L, local.block(blockId)!!.textVersion, "not confirmed yet")
        val state = BlockTexts.stateOf(local.block(blockId)!!)!!
        val typing = fixtures.operation(Change.BlockTextDelta(blockId, state.delete(0, 4) + state.insert(alice, 0, "fresh ")))
        assertIs<ApplyResult.Applied>(applyOperation(local, typing, ApplyContext.Local)).also { local.write(it.rowWrites) }

        val server = InMemoryStateView(listOf(pageOne))
        for ((sequence, operation) in listOf(create, typing).withIndex()) {
            val applied = applyOperation(server, operation, ApplyContext.confirmed(sequence + 1L, RECEIVED_AT))
            assertIs<ApplyResult.Applied>(applied, "the server takes the typing: $applied").also { server.write(it.rowWrites) }
        }
        assertEquals("fresh 😀 block", server.block(blockId)!!.text)
        assertEquals(local.block(blockId)!!.textState, server.block(blockId)!!.textState, "the same ids on both")
    }
}
