package io.hiki.core.export

import io.hiki.core.files.FileId
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.model.PageId
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Images in exports (docs/images.md "Export"): Markdown bundles them, HTML embeds them, PDF draws the given pixels. */
class ExportImagesTest {
    private val pageId = PageId("11111111-1111-4111-8111-111111111111")
    private val present = FileId("0123456789abcdef0123456789abcdef")
    private val missing = FileId("ffffffffffffffffffffffffffffffff")
    private val pngBytes = byteArrayOf(1, 2, 3, 4)
    private val image = ExportImage(pngBytes, ImageInfo(ImageFormat.Png, 2, 1), RasterImage(2, 1, intArrayOf(-1, -16777216)))

    private val page = ExportPage(
        id = pageId,
        title = "Trip",
        blocks = listOf(
            ExportBlock.Text("![The lake](hiki:file/${present.value}){height=160}"),
            ExportBlock.Text("![Gone](hiki:file/${missing.value})"),
            ExportBlock.Text("![Elsewhere](https://example.com/a.png)"),
        ),
    )

    @Test
    fun imageSourcesListsUploadedFilesOnly() {
        assertEquals(setOf(present, missing), PageExport.imageSources(page))
    }

    @Test
    fun markdownBecomesAZipWithTheFiles() {
        val file = PageExport.export(ExportInput(page, images = mapOf(present to image)), ExportFormat.Markdown)
        assertEquals("Trip.zip", file.name)
        val entries = unzip(file.bytes)
        assertEquals(pngBytes.toList(), entries.getValue("files/${present.value}.png").toList())
        val markdown = entries.getValue("Trip.md").decodeToString()
        assertContains(markdown, "![The lake](files/${present.value}.png){height=160}")
        assertContains(markdown, "![Gone](hiki:file/${missing.value})")
        assertContains(markdown, "![Elsewhere](https://example.com/a.png)")
    }

    /** docs/files.md §9: a chip is its name as plain text in every format, and the file isn't included. */
    @Test
    fun aFileChipExportsAsItsName() {
        val chip = io.hiki.core.markdown.FileLinkSyntax.write(present, "Hike [2].gpx")
        val withChip = ExportPage(id = pageId, title = "Trip", blocks = listOf(ExportBlock.Text("Take $chip along"), ExportBlock.Text("- $chip"), ExportBlock.Text("`$chip`")))
        assertEquals(emptySet(), PageExport.imageSources(withChip))
        val markdown = PageExport.export(ExportInput(withChip), ExportFormat.Markdown)
        assertEquals("Trip.md", markdown.name)
        val lines = markdown.bytes.decodeToString().lines().filter { it.isNotEmpty() }
        assertTrue("Take Hike \\[2\\].gpx along" in lines, "$lines")
        val html = PageExport.export(ExportInput(withChip), ExportFormat.Html).bytes.decodeToString()
        assertContains(html, "Take Hike [2].gpx along")
        assertFalse(html.substringBefore("<code").contains("hiki:file"), "no hiki: address in the text")
    }

    @Test
    fun markdownWithoutResolvedImagesStaysOneFile() {
        val file = PageExport.export(ExportInput(page), ExportFormat.Markdown)
        assertEquals("Trip.md", file.name)
    }

    @Test
    fun htmlEmbedsTheOriginalAndNeverLoadsExternalImages() {
        val html = PageExport.export(ExportInput(page, images = mapOf(present to image)), ExportFormat.Html).bytes.decodeToString()
        assertContains(html, "<img alt=\"The lake\" width=\"320\" height=\"160\" src=\"data:image/png;base64,AQIDBA==\">")
        assertContains(html, "Image not available: Gone")
        assertContains(html, "<a href=\"https://example.com/a.png\">Elsewhere</a>")
        assertFalse(html.contains("<img alt=\"Elsewhere\""))
    }

    @Test
    fun pdfDrawsThePixelsItIsGiven() {
        val resources = java.io.File("../app/src/commonMain/composeResources")
        fun read(path: String) = java.io.File(resources, path).readBytes()
        val fonts = PdfFonts(
            read("files/pdf/inter-400.ttf"), read("files/pdf/inter-600.ttf"), read("files/pdf/inter-700.ttf"),
            read("font/jetbrains_mono_regular.ttf"), read("font/jetbrains_mono_bold.ttf"),
        )
        val without = PageExport.export(ExportInput(page), ExportFormat.Pdf, fonts).bytes
        val with = PageExport.export(ExportInput(page, images = mapOf(present to image)), ExportFormat.Pdf, fonts).bytes
        assertTrue(with.decodeToString().contains("/Subtype /Image"))
        assertFalse(without.decodeToString().contains("/Subtype /Image"))
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
            }
        }
        return entries
    }
}
