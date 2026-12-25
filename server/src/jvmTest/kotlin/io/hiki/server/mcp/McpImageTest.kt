package io.hiki.server.mcp

import io.hiki.core.sync.SyncApi
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `upload_image` and `read_image` (docs/mcp-v2.md §3.1): an agent with edit access adds an image block and reads the
 * bytes back; view access reads but can't upload; a file the page doesn't name, a hidden page, unsafe SVG and too-large
 * data are refused; `request_id` makes a retry add nothing.
 */
class McpImageTest {
    private fun png(width: Int, height: Int, color: Int = 0x336699): ByteArray {
        val picture = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until width) picture.setRGB(x, 0, color + x)
        return ByteArrayOutputStream().also { ImageIO.write(picture, "png", it) }.toByteArray()
    }

    private fun base64(bytes: ByteArray): String = Base64.Default.encode(bytes)

    @Test
    fun agentsUploadAndReadImagesWithinTheirAccess() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspace = fixture.workspaceA
        val pages = fixture.canaryWorkspace
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspace/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        val editor = fixture.maria.createAgent("Illustrator")
        val viewer = fixture.maria.createAgent("Looker")
        assertEquals(HttpStatusCode.OK, fixture.maria.shareWith(workspace, pages.open, "agent", editor.agentId, "edit"), fixture.maria.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.maria.shareWith(workspace, pages.open, "agent", viewer.agentId, "view"), fixture.maria.lastBody)
        val client = mcpClient(editor.secret)
        val looker = mcpClient(viewer.secret, address = "198.51.100.61")
        val page = pages.open.value
        val picture = png(40, 30)

        // Upload with alt: an image block at the end, readable in read_page.
        val uploaded = client.ok("upload_image", """{"page_id":"$page","data":"${base64(picture)}","alt":"A chart"}""")
        val fileId = uploaded.structured["file_id"]!!.jsonPrimitive.content
        assertEquals("![A chart](hiki:file/$fileId)", uploaded.structured["markdown"]!!.jsonPrimitive.content)
        assertEquals(40, uploaded.structured["width"]!!.jsonPrimitive.content.toInt())
        assertTrue("![A chart](hiki:file/$fileId)" in client.ok("read_page", """{"page_id":"$page"}""").toolText)

        // A chip of any file stays the Markdown it is (docs/files.md §9).
        val chip = "[Report \\[final\\].pdf](hiki:file/${"ab".repeat(16)})"
        client.ok("append_to_page", """{"page_id":"$page","markdown":${JsonPrimitive("See $chip")}}""")
        assertTrue("See $chip" in client.ok("read_page", """{"page_id":"$page"}""").toolText)

        // Read back: the same bytes as MCP image content; info_only gives the facts.
        val read = client.ok("read_image", """{"page_id":"$page","file_id":"hiki:file/$fileId"}""")
        val image = read.result["content"]!!.jsonArray[1].jsonObject
        assertEquals("image", image["type"]!!.jsonPrimitive.content)
        assertEquals("image/png", image["mimeType"]!!.jsonPrimitive.content)
        assertContentEquals(picture, Base64.Default.decode(image["data"]!!.jsonPrimitive.content))
        assertTrue("40 × 30 pixels" in client.ok("read_image", """{"page_id":"$page","file_id":"$fileId","info_only":true}""").toolText)

        // View access: reads the image, can't upload.
        looker.ok("read_image", """{"page_id":"$page","file_id":"$fileId"}""")
        assertTrue("view only" in looker.refused("upload_image", """{"page_id":"$page","data":"${base64(picture)}"}"""))

        // A hidden page reads as not found, for upload and read alike.
        assertTrue("not found" in client.refused("upload_image", """{"page_id":"${pages.hidden.value}","data":"${base64(picture)}"}"""))
        assertTrue("not found" in client.refused("read_image", """{"page_id":"${pages.hidden.value}","file_id":"$fileId"}"""))

        // Stored only (insert: false): the uploader may read it for a day; another agent can't, as no page names it.
        val stored = client.ok("upload_image", """{"page_id":"$page","data":"${base64(png(20, 20, 0x112233))}","insert":false}""")
        val storedId = stored.structured["file_id"]!!.jsonPrimitive.content
        assertTrue("block_id" !in stored.structured)
        client.ok("read_image", """{"page_id":"$page","file_id":"$storedId"}""")
        assertTrue("not found" in looker.refused("read_image", """{"page_id":"$page","file_id":"$storedId"}"""))
        // Once a block names it, everyone who sees the page may read it.
        client.ok("append_to_page", """{"page_id":"$page","markdown":"![](hiki:file/$storedId)"}""")
        looker.ok("read_image", """{"page_id":"$page","file_id":"$storedId"}""")

        // request_id: the retry adds no second block.
        val first = client.ok("upload_image", """{"page_id":"$page","data":"${base64(png(10, 10, 0x445566))}","request_id":"r-1"}""")
        val retry = client.ok("upload_image", """{"page_id":"$page","data":"${base64(png(10, 10, 0x445566))}","request_id":"r-1"}""")
        assertEquals(first.structured["file_id"], retry.structured["file_id"])
        assertEquals(first.structured["block_id"], retry.structured["block_id"])
        assertEquals("true", retry.structured["already_existed"]!!.jsonPrimitive.content)
        val retriedId = first.structured["file_id"]!!.jsonPrimitive.content
        assertEquals(1, Regex(Regex.escape("hiki:file/$retriedId")).findAll(client.ok("read_page", """{"page_id":"$page"}""").toolText).count())

        // Refusals the model can fix: not base64, not an image, unsafe SVG, too large.
        assertTrue("base64" in client.refused("upload_image", """{"page_id":"$page","data":"%%%"}"""))
        assertTrue("isn't an image" in client.refused("upload_image", """{"page_id":"$page","data":"${base64("hello".encodeToByteArray())}"}"""))
        val unsafe = """<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10" onload="alert(1)"><rect width="10" height="10"/></svg>"""
        assertTrue("active content" in client.refused("upload_image", """{"page_id":"$page","data":"${base64(unsafe.encodeToByteArray())}"}"""))
        val tooLarge = ByteArray(McpToolCatalog.IMAGE_INLINE_MAX_BYTES + 1).also { picture.copyInto(it) }
        assertTrue("at most" in client.refused("upload_image", """{"page_id":"$page","data":"${base64(tooLarge)}"}"""))

        // A safe SVG comes back as its source text.
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"><rect width="10" height="10" fill="#369"/></svg>"""
        val svgId = client.ok("upload_image", """{"page_id":"$page","data":"${base64(svg.encodeToByteArray())}"}""").structured["file_id"]!!.jsonPrimitive.content
        val svgRead = client.ok("read_image", """{"page_id":"$page","file_id":"$svgId"}""").result["content"]!!.jsonArray[1].jsonObject
        assertEquals("resource", svgRead["type"]!!.jsonPrimitive.content)
        assertTrue("<rect" in svgRead["resource"]!!.jsonObject["text"]!!.jsonPrimitive.content)
    }
}
