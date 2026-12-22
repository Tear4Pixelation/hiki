package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.embeds.BlockRange
import io.hiki.core.embeds.EmbedConfig
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.embeds.RangeBound
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.PushResult
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.createBlock
import io.hiki.server.createPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * docs/embeds.md §4.2, §8: writing an embed of page B needs View on B. A guest without it is refused `notFound` exactly
 * as for a page that doesn't exist (no oracle, A23), whether it creates the block, rewrites one or types the config in
 * by text deltas; whoever can view B may. A page of another workspace doesn't exist here, so it is refused for everyone.
 */
class EmbedAccessTest {
    private val host = PageId.generate()
    private val source = PageId.generate()
    private val sourceBlock = BlockId.generate()
    private val plainOnHost = BlockId.generate()
    private val guest = "u:guest"
    private val viewer = "u:viewer"
    private val member = "u:member"

    private fun user(key: String) = Subject.User(UserId(key.removePrefix("u:")))

    private fun embedOf(pageId: PageId, range: BlockRange = BlockRange.WHOLE_PAGE) =
        EmbedConfigCodec.render(EmbedConfig(EmbedSource.of(pageId, range)))

    private suspend fun AccessTestServer.workspace() {
        ownerCommits(
            createPage(host, "Weekly sync"),
            createPage(source, "Release notes SECRET", key = "a1"),
            createBlock(sourceBlock, source, "SECRET-TEXT"),
            createBlock(plainOnHost, host, "plain"),
        )
        share(host, user(guest), AccessLevel.Edit)
        share(host, user(viewer), AccessLevel.Edit)
        share(source, user(viewer), AccessLevel.View)
        grant(AccessCommand.SetMember(UserId("member"), WorkspaceRole.Editor))
    }

    private suspend fun AccessTestServer.textOf(blockId: BlockId): String =
        assertNotNull(service.readState { view, _ -> view.block(blockId) }).text

    private suspend fun AccessTestServer.editTo(blockId: BlockId, newText: String): Change =
        Change.BlockEditText(blockId, newText, assertNotNull(service.readState { view, _ -> view.block(blockId) }).textVersion)

    /** A `block.textDelta` turning [blockId]'s current text into [newText], from [device]'s view of its state. */
    private suspend fun AccessTestServer.deltaTo(device: PrincipalDevice, blockId: BlockId, newText: String): Change {
        val block = assertNotNull(service.readState { view, _ -> view.block(blockId) })
        return Change.BlockTextDelta(blockId, assertNotNull(BlockTexts.stateOf(block)).diffToDelta(newText, device.deviceId))
    }

    private fun assertNotFound(result: PushResult, label: String) {
        val rejected = assertIs<PushResult.Rejected>(result, label)
        assertEquals(RejectionReason.NotFound to "", rejected.reason to rejected.detail, label)
    }

    @Test
    fun aGuestWithoutViewOnTheSourceCantCreateOrEditInAnEmbedOfIt() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            val device = PrincipalDevice(server, guest)
            assertNotFound(device.push(createBlock(BlockId.generate(), host, embedOf(source), key = "a5")), "block.create")
            val range = BlockRange(RangeBound(FractionalIndex("a0"), sourceBlock), null)
            assertNotFound(device.push(createBlock(BlockId.generate(), host, embedOf(source, range), key = "a5")), "block.create of a range")
            assertNotFound(device.push(server.editTo(plainOnHost, embedOf(source))), "block.editText")
            assertNotFound(device.push(server.deltaTo(device, plainOnHost, embedOf(source))), "block.textDelta")
            // Hidden and missing read the same.
            assertNotFound(device.push(createBlock(BlockId.generate(), host, embedOf(PageId.generate()), key = "a5")), "missing page")
            assertEquals("plain", server.textOf(plainOnHost))
            // Plain text on the page it edits is fine.
            assertEquals(PushResult.Accepted, device.push(createBlock(BlockId.generate(), host, "```kotlin\nval x = 1\n```", key = "a6")))
            assertEquals(false, "SECRET" in device.received)
        }
    }

    @Test
    fun whoeverCanViewTheSourceMayEmbedIt() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            val viewerDevice = PrincipalDevice(server, viewer)
            assertEquals(PushResult.Accepted, viewerDevice.push(createBlock(BlockId.generate(), host, embedOf(source), key = "a5")))
            val range = BlockRange(RangeBound(FractionalIndex("a0"), sourceBlock), null)
            assertEquals(PushResult.Accepted, viewerDevice.push(server.editTo(plainOnHost, embedOf(source, range))))
            assertEquals(embedOf(source, range), server.textOf(plainOnHost))

            val memberDevice = PrincipalDevice(server, member)
            assertEquals(PushResult.Accepted, memberDevice.push(server.deltaTo(memberDevice, plainOnHost, embedOf(source))))
            assertEquals(embedOf(source), server.textOf(plainOnHost))
        }
    }

    @Test
    fun anEmbedOfAPageOfAnotherWorkspaceIsRefused() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            // Another workspace's page id is unknown in this one (v1: same workspace only, embeds.md §6.4).
            val foreign = PageId.generate()
            for (principal in listOf(LOCAL_OWNER_PRINCIPAL, member, viewer)) {
                assertNotFound(PrincipalDevice(server, principal).push(createBlock(BlockId.generate(), host, embedOf(foreign), key = "a5")), principal)
            }
        }
    }
}
