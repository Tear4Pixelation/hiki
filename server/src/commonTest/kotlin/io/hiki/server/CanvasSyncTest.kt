package io.hiki.server

import io.hiki.core.canvas.CanvasAt
import io.hiki.core.canvas.CanvasField
import io.hiki.core.canvas.CanvasJson
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.canvas.CanvasSize
import io.hiki.core.canvas.ItemKind
import io.hiki.core.canvas.PageLayout
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.PushResult
import io.hiki.core.sync.LiveProtocol
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Canvases on the server (docs/canvas.md §2.4, §2.5, OPS 26): placements sync per field (the later write wins, other
 * fields survive), older apps keep syncing and get the whole state again after an update, `canvas.set` is relayed live
 * only to OPS-26 sockets.
 */
class CanvasSyncTest {
    private val pageId = PageId.generate()
    private val card = BlockId.generate()

    private fun place(at: CanvasAt) = Change.CanvasSet(
        card,
        CanvasField.Placement,
        CanvasJson.placementValue(CanvasPlacement.Item(ItemKind.Text, at, null, FractionalIndex("a0"))),
    )

    private fun createCanvas() = listOf(
        Change.PageCreate(pageId, null, FractionalIndex("a0"), "Board", layout = PageLayout.Canvas),
        Change.BlockCreate(card, pageId, FractionalIndex("a0"), "Idea"),
        place(CanvasAt(null, 0.0, 0.0)),
    )

    @Test
    fun concurrentMovesAndAResizeMergePerField() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val alice = TestDevice()
        val bob = TestDevice()
        client.push(alice.operation(*createCanvas().toTypedArray()))
        // Both drag the card at once; Bob also resizes it. The later drop wins, the resize survives.
        val aliceMove = Change.CanvasSet(card, CanvasField.At, CanvasJson.element(CanvasAt.serializer(), CanvasAt(null, 100.0, 100.0)))
        val bobMove = Change.CanvasSet(card, CanvasField.At, CanvasJson.element(CanvasAt.serializer(), CanvasAt(null, 300.0, 50.0)))
        val bobResize = Change.CanvasSet(card, CanvasField.Size, CanvasJson.element(CanvasSize.serializer(), CanvasSize(480.0)))
        assertEquals(listOf<PushResult>(PushResult.Accepted), client.push(alice.operation(aliceMove)).results)
        assertEquals(listOf<PushResult>(PushResult.Accepted), client.push(bob.operation(bobResize, bobMove)).results)
        val feed = client.feed()
        assertEquals(PageLayout.Canvas, feed.rows.filterIsInstance<Page>().single { it.id == pageId }.layout)
        val placement = CanvasJson.parse(feed.rows.filterIsInstance<Block>().single { it.id == card }.canvas) as CanvasPlacement.Item
        assertEquals(CanvasAt(null, 300.0, 50.0), placement.at)
        assertEquals(CanvasSize(480.0), placement.size)
    }

    @Test
    fun anOlderAppKeepsSyncingAndAnUpdateStartsOver() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(device.operation(*createCanvas().toTypedArray()))
        val service = application.attributes[SyncServiceKey]
        val reader = DeviceId.generate()
        suspend fun feed(cursor: String?, ops: Int): TestFeed {
            val bytes = ArrayList<ByteArray>()
            service.streamFeed(FeedRequest(cursor, reader, opsVersion = ops)) { bytes += it }
            return parseFeed(bytes.joinToString("") { it.decodeToString() })
        }
        val older = CoreProtocol.CANVAS_OPS_VERSION - 1
        val first = feed(null, ops = older)
        assertTrue(first.access.requiredOpsVersion <= older, "feedCompatibleSince stays below canvases")
        client.push(device.operation(Change.BlockTextDelta(card, io.hiki.core.operations.BlockTexts.stateOf(first.rows.filterIsInstance<Block>().single { it.id == card })!!.insert(device.deviceId, 4, "s"))))
        val next = feed(first.cursor, ops = older)
        assertTrue(!next.access.replace)
        // After an update the same device gets the whole state again, placements included.
        val upgraded = feed(next.cursor, ops = CoreProtocol.OPS_VERSION)
        assertTrue(upgraded.access.replace)
        assertNotNull(upgraded.rows.filterIsInstance<Block>().single { it.id == card }.canvas)
        assertTrue(!feed(upgraded.cursor, ops = CoreProtocol.OPS_VERSION).access.replace)
        assertNull(feed(upgraded.cursor, ops = CoreProtocol.OPS_VERSION).rows.firstOrNull())
    }

    @Test
    fun canvasSetIsRelayedOnlyToCanvasSockets() {
        val device = TestDevice()
        val operation = device.operation(Change.CanvasSet(card, CanvasField.Z, kotlinx.serialization.json.JsonPrimitive("a1")))
        assertTrue("canvas.set" in LiveProtocol.RELAYABLE_KINDS)
        assertEquals(CoreProtocol.CANVAS_OPS_VERSION, LiveProtocol.minOpsVersionOf(operation))
    }
}
