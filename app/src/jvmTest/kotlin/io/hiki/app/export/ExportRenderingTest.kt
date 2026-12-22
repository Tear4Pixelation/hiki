package io.hiki.app.export

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.core.export.ExportBlock
import io.hiki.core.export.ExportFormat
import io.hiki.core.export.ExportInput
import io.hiki.core.export.ExportPage
import io.hiki.core.export.MathKey
import io.hiki.core.export.PageExport
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.markdown.Table
import io.hiki.core.model.PageId
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Math rendered offscreen by [ExportMathRenderer], the PDF fonts from resources, and HTML / PDF smoke exports. */
@OptIn(ExperimentalTestApi::class)
class ExportRenderingTest {
    private val page = ExportPage(
        id = PageId.generate(),
        title = "Export",
        blocks = listOf(
            ExportBlock.Text("Inline \$x^2\$ math."),
            ExportBlock.Text("$$\n\\frac{a}{b}\n$$"),
            ExportBlock.Database("All", Table(listOf(ColumnAlignment.Start, ColumnAlignment.End), listOf(listOf("Title", "grade"), listOf("Algebra test", "1.7")))),
        ),
    )

    @Test
    fun mathRendersToInkWithPointSizesAndHtmlAndPdfExport() = runComposeUiTest {
        var renderer: ExportMathRenderer? = null
        setContent { renderer = rememberExportMathRenderer() }
        waitForIdle()
        val math = assertNotNull(renderer)
        lateinit var images: Map<MathKey, io.hiki.core.export.MathImage>
        runOnUiThread { images = runBlocking { math.renderAll(PageExport.mathSources(page)) } }
        assertEquals(PageExport.mathSources(page), images.keys)
        val inline = images.getValue(MathKey("x^2", display = false))
        // 12.1 pt math: a box of roughly text height, three pixels per point, some opaque ink and transparent paper.
        assertTrue(inline.heightPt in 8f..30f, "height ${inline.heightPt}")
        assertTrue(inline.widthPt in 5f..40f, "width ${inline.widthPt}")
        assertEquals(inline.image.width.toFloat() / ExportMathRenderer.PIXELS_PER_POINT, inline.widthPt)
        assertTrue(inline.depthPt in 0f..inline.heightPt / 2)
        assertTrue(inline.image.argb.any { (it ushr 24) > 200 && (it and 0xFFFFFF) == 0 }, "black ink")
        assertTrue(inline.image.argb.any { (it ushr 24) == 0 }, "transparent background")
        val display = images.getValue(MathKey("\\frac{a}{b}", display = true))
        assertEquals(0f, display.depthPt)
        assertTrue(display.heightPt > inline.heightPt)
        assertNull(math.render(MathKey("\\frac{", display = false)))

        val html = PageExport.export(ExportInput(page, images), ExportFormat.Html)
        assertEquals("Export.html", html.name)
        val text = html.bytes.decodeToString()
        assertTrue(text.contains("Algebra test") && text.contains("<table"), "table")
        assertTrue(text.contains("data:image/png;base64,"), "math as images")

        val fonts = runBlocking { ExportFonts.pdfFonts() }
        val pdf = PageExport.export(ExportInput(page, images), ExportFormat.Pdf, fonts)
        assertEquals("Export.pdf", pdf.name)
        assertEquals("%PDF", pdf.bytes.copyOfRange(0, 4).decodeToString())
    }
}
