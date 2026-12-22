package io.hiki.server.mcp

import io.hiki.core.canvas.CanvasAt
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.canvas.CanvasPlanners
import io.hiki.core.canvas.CanvasSize
import io.hiki.core.canvas.ItemKind
import io.hiki.core.canvas.PageLayout
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.accounts.Browser
import io.hiki.server.createBlock
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Canvases in MCP (docs/canvas.md §7.4): `read_page` gives `layout: canvas` and the blocks in reading order, one
 * `<!-- item … -->` line per item with its kind, frame and position; `append_to_page` adds one new text card, at
 * `canvas` {x, y, frame} or right of the content.
 */
class McpCanvasTest {
    private val device = TestDevice()

    private suspend fun Browser.pushOk(workspace: String, vararg changes: Change) {
        val response = push(workspace, device, *changes)
        assertEquals(HttpStatusCode.OK, response.status, lastBody)
        assertFalse("rejected" in lastBody.lowercase(), lastBody)
    }

    @Test
    fun readPageGivesTheReadingOrderAndAppendAddsACard() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspace = fixture.workspaceA
        val pages = fixture.canaryWorkspace
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspace/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        val helper = fixture.maria.createAgent("Helper")
        assertEquals(HttpStatusCode.OK, fixture.maria.shareWith(workspace, pages.open, "agent", helper.agentId, "edit"), fixture.maria.lastBody)
        val client = mcpClient(helper.secret)

        val canvas = PageId.generate()
        val frame = BlockId.generate()
        val inFrame = BlockId.generate()
        val free = BlockId.generate()
        fun item(kind: ItemKind, at: CanvasAt, size: CanvasSize?) = CanvasPlacement.Item(kind, at, size, FractionalIndex("a0"))
        admin.pushOk(
            workspace,
            Change.PageCreate(canvas, pages.open, FractionalIndex("a8"), "Board", layout = PageLayout.Canvas),
            createBlock(free, canvas, "Free card", "a0"),
            createBlock(inFrame, canvas, "Card in the frame", "a1"),
            createBlock(frame, canvas, "Research", "a2"),
            CanvasPlanners.placementChange(free, item(ItemKind.Text, CanvasAt(null, 900.0, 0.0), CanvasSize(200.0, 100.0))),
            CanvasPlanners.placementChange(frame, item(ItemKind.Frame, CanvasAt(null, 0.0, 0.0), CanvasSize(600.0, 400.0))),
            CanvasPlanners.placementChange(inFrame, item(ItemKind.Text, CanvasAt(frame, 16.0, 48.0), CanvasSize(200.0, 100.0))),
        )

        val read = client.ok("read_page", """{"page_id":"${canvas.value}"}""").toolText
        assertTrue("- layout: canvas" in read, read)
        val frameAt = read.indexOf("<!-- item ${frame.value} kind=frame x=0 y=0 w=600 h=400 -->\nResearch")
        val inFrameAt = read.indexOf("<!-- item ${inFrame.value} kind=text frame=${frame.value} x=16 y=48 w=200 h=100 -->\nCard in the frame")
        val freeAt = read.indexOf("<!-- item ${free.value} kind=text x=900 y=0")
        assertTrue(frameAt in 0 until inFrameAt && inFrameAt < freeAt, "frame, its item, then the free item: $read")

        // C2: arrows are listed under Connections with their ends and labels.
        val arrow = BlockId.generate()
        admin.pushOk(
            workspace,
            createBlock(arrow, canvas, "feeds", "a3"),
            CanvasPlanners.placementChange(
                arrow,
                CanvasPlacement.Item(
                    ItemKind.Connector, CanvasAt(null, 0.0, 0.0), null, FractionalIndex("a1"),
                    connector = io.hiki.core.canvas.CanvasConnector(io.hiki.core.canvas.ConnectorEnd.OnItem(inFrame), io.hiki.core.canvas.ConnectorEnd.OnItem(free)),
                ),
            ),
        )
        val withArrow = client.ok("read_page", """{"page_id":"${canvas.value}"}""").toolText
        assertTrue(
            "## Connections\n\n- <!-- connector ${arrow.value} from=${inFrame.value} to=${free.value} route=elbow heads=end --> Card in the frame → Free card: feeds" in withArrow,
            withArrow,
        )
        assertTrue("<!-- item ${arrow.value}" !in withArrow, "an arrow is not an item line: $withArrow")

        // append_to_page: one card of two blocks, at the given place inside the frame.
        val appended = client.ok("append_to_page", """{"page_id":"${canvas.value}","markdown":"New idea\n\nwith a second line","canvas":{"x":300,"y":48,"frame":"${frame.value}"}}""").toolText
        assertTrue("Appended 2 blocks" in appended, appended)
        val after = client.ok("read_page", """{"page_id":"${canvas.value}"}""").toolText
        assertTrue(Regex("<!-- item [0-9a-f-]{36} kind=text frame=${frame.value} x=300 y=48 [^\n]*-->\nNew idea\n\nwith a second line").containsMatchIn(after), after)
        // Without canvas: right of the content (600 + 120 … the free card ends at 1100, so 1220).
        client.ok("append_to_page", """{"page_id":"${canvas.value}","markdown":"Loose"}""")
        assertTrue(Regex("<!-- item [0-9a-f-]{36} kind=text x=1220 y=0 [^\n]*-->\nLoose").containsMatchIn(client.ok("read_page", """{"page_id":"${canvas.value}"}""").toolText))
        // A bad frame is refused; canvas on a document is refused.
        client.refused("append_to_page", """{"page_id":"${canvas.value}","markdown":"x","canvas":{"x":1,"y":1,"frame":"${free.value}"}}""")
        client.refused("append_to_page", """{"page_id":"${pages.open.value}","markdown":"x","canvas":{"x":1,"y":1}}""")
    }
}
