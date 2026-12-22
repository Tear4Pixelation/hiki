package io.hiki.core.export

import io.hiki.core.files.FileId
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.model.PageId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The PDF options (docs/pdf-export-options.md "As decided"), checked on the layout's display list. */
class PdfLayoutTest {
    private val fonts = appFonts()
    private val rootId = PageId("00000000-0000-4000-8000-000000000001")
    private val subId = PageId("00000000-0000-4000-8000-000000000002")
    private val linkedId = PageId("00000000-0000-4000-8000-000000000003")

    private fun render(page: ExportPage, options: PdfOptions = PdfOptions(), images: Map<FileId, ExportImage> = emptyMap()): List<PdfSheet> =
        PageExport.renderPdf(ExportInput(page, pdf = options, images = images), fonts).sheets

    private fun sheetOf(sheets: List<PdfSheet>, text: String): Int = sheets.indexOfFirst { sheet -> sheet.texts.any { it == text } }

    /** One-line filler paragraphs, then a heading and a three-line paragraph ending in "Omega". */
    private fun headingAfter(fillers: Int) = ExportPage(
        rootId, "Breaks",
        blocks = List(fillers) { ExportBlock.Text("Filler $it") } +
            ExportBlock.Text("## Target") +
            ExportBlock.Text("Alpha " + "word ".repeat(16) + "more ".repeat(16) + "Omega"),
    )

    @Test
    fun smartBreaksKeepAHeadingWithItsShortBlock() {
        var differed = false
        for (fillers in 20..80) {
            val smart = render(headingAfter(fillers))
            assertEquals(sheetOf(smart, "Target"), sheetOf(smart, "Omega"), "$fillers fillers: the heading and its short block share a sheet")
            assertEquals(sheetOf(smart, "Alpha"), sheetOf(smart, "Omega"), "$fillers fillers: a three-line block never splits")
            val plain = render(headingAfter(fillers), PdfOptions(smartBreaks = false))
            if (sheetOf(plain, "Target") != sheetOf(plain, "Omega")) differed = true
        }
        assertTrue(differed, "without smart breaks some heading ends a sheet apart from its block")
    }

    @Test
    fun aSplitBlockLeavesTwoLinesOnEachSide() {
        val words = (1..400).map { "w$it" }
        for (fillers in 30..50) {
            val page = ExportPage(rootId, "Split", blocks = List(fillers) { ExportBlock.Text("Filler $it") } + ExportBlock.Text(words.joinToString(" ")))
            val sheets = render(page)
            val linesPerSheet = sheets.map { sheet ->
                sheet.ops.filterIsInstance<PdfSheetOp.Text>().filter { it.text in words }.map { it.baseline }.distinct().size
            }.filter { it > 0 }
            assertTrue(linesPerSheet.all { it >= 2 }, "$fillers fillers: lines per sheet $linesPerSheet")
        }
    }

    @Test
    fun tableOfContentsFollowsTheDepthAndNumbersThePages() {
        val blocks = listOf("# One", "## One a", "### One a i") + List(60) { "Filler paragraph $it " + "text ".repeat(12) } + listOf("# Two", "## Two a", "### Two a i")
        val page = ExportPage(rootId, "Book", blocks = blocks.map { ExportBlock.Text(it) }, subpages = listOf(ExportPage(subId, "Appendix", blocks = listOf(ExportBlock.Text("# Sub heading")))))
        val sheets = render(page, PdfOptions(tableOfContents = TocDepth.H2))
        val contents = sheets[0].texts
        assertTrue("Contents" in contents)
        // H1 and H2 entries and the subpage title; no H3. The content starts on the next sheet.
        for (entry in listOf("One", "a", "Two", "Appendix", "Sub")) assertTrue(entry in contents, "$entry in $contents")
        assertFalse("i" in contents)
        assertEquals(1, sheets.drop(1).indexOfFirst { "One" in it.texts } + 1)
        // Each entry's number is the sheet its heading is on (1-based).
        val twoSheet = sheets.indexOfLast { sheet -> sheet.texts.windowed(2).any { it == listOf("Two", "a") } || "Two" in sheet.texts } + 1
        assertTrue("$twoSheet" in contents, "page number $twoSheet of “Two” in $contents")
        val appendixSheet = sheetOf(sheets.drop(1), "Appendix") + 2
        assertTrue("$appendixSheet" in contents)
        // Deeper: H3 too.
        assertTrue("i" in render(page, PdfOptions(tableOfContents = TocDepth.H3))[0].texts)
    }

    @Test
    fun headerAndFooterSlots() {
        val long = ExportPage(rootId, "Slots", blocks = List(90) { ExportBlock.Text("Paragraph $it " + "lorem ipsum ".repeat(10)) })
        val options = PdfOptions(
            header = PdfBand(start = PdfSlot.Organization, end = PdfSlot.Text),
            footer = PdfBand(start = PdfSlot.Date, center = PdfSlot.None, end = PdfSlot.PageNumber),
            text = "Quarterly report", date = "2 Dec 2026", organization = PdfOrganization("Ontic Labs"),
        )
        val sheets = render(long, options)
        assertTrue(sheets.size > 2)
        sheets.forEachIndexed { index, sheet ->
            val texts = sheet.texts
            assertTrue("Ontic Labs" in texts && "OL" in texts, "the organization with its initials badge: $texts")
            assertTrue("Quarterly report" in texts && "2 Dec 2026" in texts)
            assertTrue("${index + 1} / ${sheets.size}" in texts)
        }
        val noFirst = render(long, options.copy(headerOnFirstSheet = false))
        assertFalse("Quarterly report" in noFirst[0].texts)
        assertTrue("Quarterly report" in noFirst[1].texts)
        // One sheet: no page number. No organization (a guest): the slot stays empty.
        val short = render(ExportPage(rootId, "Short"), options.copy(organization = null))
        assertFalse(short[0].texts.any { it.contains(" / ") })
        assertFalse("Ontic Labs" in short[0].texts)
    }

    @Test
    fun onePageIsOneLongCroppedSheetUpToTheLimit() {
        val medium = ExportPage(rootId, "Long", blocks = List(80) { ExportBlock.Text("Paragraph $it " + "lorem ipsum ".repeat(10)) })
        val paged = render(medium)
        val one = render(medium, PdfOptions(onePage = true))
        assertTrue(paged.size > 2)
        assertEquals(1, one.size)
        assertTrue(one[0].originY > 0f && one[0].height < PdfLimits.MAX_SHEET_HEIGHT, "cropped below the content: ${one[0].originY}")
        assertFalse(one[0].texts.any { it.contains(" / ") }, "no page numbers")
        // Taller than the limit: more long sheets, none taller than the limit.
        val huge = medium.copy(blocks = List(1500) { ExportBlock.Text("Paragraph $it " + "lorem ipsum ".repeat(10)) })
        val sheets = render(huge, PdfOptions(onePage = true))
        assertTrue(sheets.size > 1)
        assertTrue(sheets.all { it.height <= PdfLimits.MAX_SHEET_HEIGHT })
        assertEquals(PdfLimits.MAX_SHEET_HEIGHT, sheets[0].height)
    }

    /** Table cells render inline Markdown and math like paragraphs (docs/ui-tables.md "Markdown in cells"). */
    @Test
    fun cellsRenderInlineFormattingAndMath() {
        val table = "| Head |\n| --- |\n| plain **heavy** *slant* `mono` ${'$'}x^2${'$'} |"
        val math = mapOf(MathKey("x^2", false) to MathImage(RasterImage(20, 16, IntArray(320) { -0x1000000 }), 10f, 8f, 2f))
        val sheet = PageExport.renderPdf(ExportInput(ExportPage(rootId, "Cells", blocks = listOf(ExportBlock.Text(table))), math = math), fonts).sheets[0]
        val texts = sheet.ops.filterIsInstance<PdfSheetOp.Text>()
        fun run(text: String) = texts.first { it.text == text }
        val plain = run("plain")
        assertTrue(run("heavy").fontKey != plain.fontKey, "bold uses the bold face")
        assertTrue(run("slant").skew != 0f || run("slant").fontKey != plain.fontKey, "italic is slanted")
        assertTrue(run("mono").fontKey != plain.fontKey, "code uses the mono face")
        assertFalse("x^2" in sheet.texts, "rendered math is an image, not its source")
        assertEquals(1, sheet.ops.filterIsInstance<PdfSheetOp.Image>().size)
    }

    @Test
    fun imagesAreCentredRoundedAndCaptioned() {
        val file = FileId("0123456789abcdef0123456789abcdef")
        val image = ExportImage(ByteArray(4), ImageInfo(ImageFormat.Png, 200, 100), RasterImage(2, 1, intArrayOf(-1, -1)))
        val page = ExportPage(rootId, "Pictures", blocks = listOf(ExportBlock.Text("![The lake at dawn](hiki:file/${file.value})")))
        val sheet = render(page, images = mapOf(file to image))[0]
        val drawn = sheet.ops.filterIsInstance<PdfSheetOp.Image>().single()
        val columnLeft = 60f
        val column = sheet.width - 2 * columnLeft
        assertEquals(columnLeft + (column - drawn.width) / 2, drawn.x, 0.01f)
        assertEquals(9f, drawn.radius)
        assertTrue("lake" in sheet.texts)
        val caption = sheet.ops.filterIsInstance<PdfSheetOp.Text>().first { it.text == "The" }
        assertTrue(caption.baseline < drawn.y, "the caption is under the image")
        assertFalse("lake" in render(page, PdfOptions(imageCaptions = false), mapOf(file to image))[0].texts)
    }

    @Test
    fun imagesKeepTheirEditorShareOfTheColumnTimesTheScale() {
        val file = FileId("0123456789abcdef0123456789abcdef")
        val image = ExportImage(ByteArray(4), ImageInfo(ImageFormat.Png, 360, 180), RasterImage(2, 1, intArrayOf(-1, -1)))
        val page = ExportPage(rootId, "Pictures", blocks = listOf(ExportBlock.Text("![](hiki:file/${file.value})")))
        fun drawn(options: PdfOptions) = render(page, options, mapOf(file to image))[0].let { sheet ->
            sheet.width to sheet.ops.filterIsInstance<PdfSheetOp.Image>().single()
        }
        val (sheetWidth, asInHiki) = drawn(PdfOptions())
        val column = sheetWidth - 120f
        // 360 dp of the editor's 720 dp column: half the PDF's column.
        assertEquals(column / 2, asInHiki.width, 0.01f)
        assertEquals(column / 4, asInHiki.height, 0.01f)
        assertEquals(column / 4, drawn(PdfOptions(imageScale = 0.5f)).second.width, 0.01f)
        // Never wider than the column, whatever the scale.
        assertEquals(column, drawn(PdfOptions(imageScale = 2f)).second.width, 0.01f)
    }

    @Test
    fun aTallImageIsAtMostHalfASheetAtFullScale() {
        val file = FileId("0123456789abcdef0123456789abcdef")
        val photo = ExportImage(ByteArray(4), ImageInfo(ImageFormat.Jpeg, 3000, 4000), RasterImage(3, 4, IntArray(12) { -1 }))
        val page = ExportPage(rootId, "Pictures", blocks = listOf(ExportBlock.Text("![](hiki:file/${file.value})")))
        val sheet = render(page, images = mapOf(file to photo))[0]
        val drawn = sheet.ops.filterIsInstance<PdfSheetOp.Image>().single()
        val textHeight = sheet.height - 60f - 64f
        assertEquals(textHeight / 2, drawn.height, 0.01f)
        assertEquals(drawn.height * 3 / 4, drawn.width, 0.01f)
    }

    @Test
    fun textWrapsBesideANarrowImageThenRunsUnderIt() {
        val file = FileId("0123456789abcdef0123456789abcdef")
        // 240 × 240 dp: a third of the editor's column, so it wraps.
        val image = ExportImage(ByteArray(4), ImageInfo(ImageFormat.Png, 240, 240), RasterImage(2, 2, IntArray(4) { -1 }))
        val words = (1..160).joinToString(" ") { "word$it" }
        val page = ExportPage(rootId, "Pictures", blocks = listOf(ExportBlock.Text("![](hiki:file/${file.value})"), ExportBlock.Text(words)))
        val sheet = render(page, PdfOptions(wrapText = true), mapOf(file to image))[0]
        val drawn = sheet.ops.filterIsInstance<PdfSheetOp.Image>().single()
        val columnLeft = 60f
        val columnRight = sheet.width - 60f
        assertEquals(columnRight, drawn.x + drawn.width, 0.01f, "the image sits at the column's end")
        val texts = sheet.ops.filterIsInstance<PdfSheetOp.Text>().filter { it.text.startsWith("word") }
        val beside = texts.filter { it.baseline > drawn.y }
        val under = texts.filter { it.baseline < drawn.y - 12f }
        assertTrue(beside.isNotEmpty() && under.isNotEmpty(), "text beside the image and under it")
        assertTrue(beside.all { it.x < drawn.x - 11f }, "no word beside the image reaches into it or its gap")
        assertTrue(under.any { it.x > drawn.x }, "under the image lines use the full width")
        assertTrue(texts.first().baseline > drawn.y + drawn.height - 20f, "the paragraph starts at the image's top")

        val unwrapped = render(page, PdfOptions(), mapOf(file to image))[0]
        val centred = unwrapped.ops.filterIsInstance<PdfSheetOp.Image>().single()
        assertEquals(columnLeft + (columnRight - columnLeft - centred.width) / 2, centred.x, 0.01f)
        assertTrue(unwrapped.ops.filterIsInstance<PdfSheetOp.Text>().filter { it.text.startsWith("word") }.all { it.baseline < centred.y })
    }

    @Test
    fun aWideImageNeverWraps() {
        val file = FileId("0123456789abcdef0123456789abcdef")
        val image = ExportImage(ByteArray(4), ImageInfo(ImageFormat.Png, 540, 300), RasterImage(2, 1, intArrayOf(-1, -1)))
        val page = ExportPage(rootId, "Pictures", blocks = listOf(ExportBlock.Text("![](hiki:file/${file.value})"), ExportBlock.Text("Some text after it.")))
        val sheet = render(page, PdfOptions(wrapText = true), mapOf(file to image))[0]
        val drawn = sheet.ops.filterIsInstance<PdfSheetOp.Image>().single()
        assertTrue(sheet.ops.filterIsInstance<PdfSheetOp.Text>().filter { it.text == "Some" }.all { it.baseline < drawn.y })
    }

    @Test
    fun aPreviewImageIsScaledDownByAveragingItsPixels() {
        val black = -0x1000000
        val white = -1
        val stripes = RasterImage(4, 2, intArrayOf(black, white, black, white, black, white, black, white))
        val scaled = stripes.scaledToFit(2)
        assertEquals(2, scaled.width)
        assertEquals(1, scaled.height)
        assertEquals(0xFF7F7F7F.toInt(), scaled.argb[0])
        assertTrue(stripes.scaledToFit(10) === stripes, "an image that fits is kept")
    }

    @Test
    fun subpagesThenLinkedPagesComeAfterThePageInOrder() {
        val grandchild = ExportPage(PageId("00000000-0000-4000-8000-000000000004"), "Grandchild", blocks = listOf(ExportBlock.Text("Deep text")))
        val page = ExportPage(
            rootId, "Main",
            blocks = listOf(ExportBlock.Text("Main start"), ExportBlock.Text("See [Elsewhere](hiki:page/${linkedId.value})"), ExportBlock.Text("Main end")),
            subpages = listOf(ExportPage(subId, "Child", blocks = listOf(ExportBlock.Text("Child text")), subpages = listOf(grandchild))),
            linkedPages = listOf(ExportPage(linkedId, "Elsewhere", blocks = listOf(ExportBlock.Text("Linked text")))),
        )
        val order = render(page).flatMap { it.texts }
        val positions = listOf("start", "end", "Child", "Deep", "Elsewhere", "Linked").map { word -> order.indexOfLast { it == word } }
        assertEquals(positions.sorted(), positions, "reading order: $positions")
        // The link to the linked page is internal; the Markdown and HTML exports keep the same order.
        val html = PageExport.export(ExportInput(page), ExportFormat.Html).bytes.decodeToString()
        assertTrue(html.indexOf("Main end") < html.indexOf("Child text") && html.indexOf("Deep text") < html.indexOf("Linked text"))
        assertTrue(html.contains("href=\"#"), "an anchor to the linked page")
        val zip = PageExport.export(ExportInput(page), ExportFormat.Markdown)
        assertEquals("Main.zip", zip.name)
    }

    @Test
    fun aSampleIsSaved() {
        val page = ExportPage(
            rootId, "Team offsite 2027",
            properties = listOf(ExportProperty("Status", "Planning")),
            blocks = (listOf("# Goals", "Three days away from the office to plan the next year.", "- Agree on the roadmap", "- Pick owners", "# Venue", "A lake, twelve rooms and a barn.") +
                List(30) { "Notes $it " + "lorem ipsum dolor ".repeat(8) } + listOf("## Budget", "The budget covers travel and food.", "# Next steps", "Book the trains.")).map { ExportBlock.Text(it) },
        )
        val options = PdfOptions(
            tableOfContents = TocDepth.H2, header = PdfBand(start = PdfSlot.Organization, end = PdfSlot.Text),
            footer = PdfBand(start = PdfSlot.Date, end = PdfSlot.PageNumber), text = "Team offsite 2027", date = "2 Dec 2026", organization = PdfOrganization("Ontic Labs"),
        )
        val file = PageExport.renderPdf(ExportInput(page, pdf = options), fonts).file
        File("build/export-samples").apply { mkdirs() }.resolve("options.pdf").writeBytes(file.bytes)
        assertTrue(file.bytes.size < 300_000)
    }

    private fun appFonts(): PdfFonts {
        val resources = File("../app/src/commonMain/composeResources")
        fun read(path: String) = File(resources, path).readBytes()
        return PdfFonts(
            read("files/pdf/inter-400.ttf"), read("files/pdf/inter-600.ttf"), read("files/pdf/inter-700.ttf"),
            read("font/jetbrains_mono_regular.ttf"), read("font/jetbrains_mono_bold.ttf"),
        )
    }
}
