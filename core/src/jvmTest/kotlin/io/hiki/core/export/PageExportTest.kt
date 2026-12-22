package io.hiki.core.export

import io.hiki.core.export.codec.Deflate
import io.hiki.core.export.codec.PngWriter
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.markdown.Table
import io.hiki.core.model.PageId
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.Inflater
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PageExportTest {
    private val rootId = PageId("11111111-1111-4111-8111-111111111111")
    private val childId = PageId("22222222-2222-4222-8222-222222222222")
    private val outsideId = PageId("33333333-3333-4333-8333-333333333333")

    private val table = """
        | Item | Price | Notes |
        | --- | ---: | :---: |
        | Coffee | 3.50 | **strong** |
        | Pipe \| cell | 12 | - one<br>- two |
    """.trimIndent()

    private val child = ExportPage(
        id = childId,
        title = "Recipes / drinks",
        blocks = listOf(ExportBlock.Text("Back to [the start](hiki:page/${rootId.value})."), ExportBlock.Text("$\$E = mc^2$$")),
    )

    private val root = ExportPage(
        id = rootId,
        title = "Weekly notes",
        properties = listOf(
            ExportProperty("Status", "Done"),
            ExportProperty("Owner", "Ana \"A\" Smith"),
            ExportProperty("Address", "", listOf(ExportProperty("City", "Graz"))),
        ),
        blocks = listOf(
            ExportBlock.Text("# Overview"),
            ExportBlock.Text("Some **bold**, *italic*, ~~gone~~, `code` and \$x^2\$ with a [link](hiki:page/${childId.value}) and [outside](hiki:page/${outsideId.value})."),
            ExportBlock.Text("- first"),
            ExportBlock.Text("  - nested"),
            ExportBlock.Text("3. third"),
            ExportBlock.Text("4. fourth"),
            ExportBlock.Text("- [x] done task"),
            ExportBlock.Text("- [ ] open task"),
            ExportBlock.Text("> A quote <with> & markup"),
            ExportBlock.Text("```kotlin\nfun main() {\n    println(\"hi\")\n}\n```"),
            ExportBlock.Text("---"),
            ExportBlock.Text(table),
            ExportBlock.Database("Tasks", Table(listOf(ColumnAlignment.Start, ColumnAlignment.Start), listOf(listOf("Name", "Tags"), listOf("Write", "#work")))),
            ExportBlock.Database("Broken", null),
            ExportBlock.Text("> [!warning]- Careful *now*"),
            ExportBlock.Text("> Body with \$y^3\$."),
            ExportBlock.Text("> - item"),
            ExportBlock.Text("> > [!tip]+ Nested"),
            ExportBlock.Text("> > ```kotlin\nval x = 1\n```"),
            ExportBlock.Text("Ünïcödé — “quotes” 😀 漢字"),
        ),
        subpages = listOf(child),
    )

    @Test
    fun deflateRoundTripsThroughJavaInflater() {
        val random = Random(7)
        val inputs = listOf(
            ByteArray(0),
            "a".encodeToByteArray(),
            "hello hello hello hello hello".repeat(500).encodeToByteArray(),
            ByteArray(100_000) { random.nextInt(256).toByte() },
            ByteArray(70_000) { (it % 251).toByte() },
        )
        for (input in inputs) {
            val inflater = Inflater()
            inflater.setInput(Deflate.zlib(input))
            val output = ByteArray(input.size + 16)
            val length = inflater.inflate(output)
            assertTrue(inflater.finished())
            assertContentEquals(input, output.copyOf(length))
        }
    }

    @Test
    fun pngDecodes() {
        val image = RasterImage(3, 2, intArrayOf(0xFF000000.toInt(), 0x80FF0000.toInt(), 0x0000FF00, 0xFF0000FF.toInt(), -1, 0x7F123456))
        val decoded = ImageIO.read(ByteArrayInputStream(PngWriter.encode(image)))
        assertEquals(3, decoded.width)
        for (index in image.argb.indices) assertEquals(image.argb[index], decoded.getRGB(index % 3, index / 3))
    }

    @Test
    fun markdownOfOnePage() {
        val file = PageExport.export(ExportInput(root.copy(subpages = emptyList())), ExportFormat.Markdown)
        assertEquals("Weekly notes.md", file.name)
        val markdown = file.bytes.decodeToString()
        assertTrue(markdown.startsWith("---\n\"Status\": \"Done\"\n\"Owner\": \"Ana \\\"A\\\" Smith\"\n\"Address\":\n  \"City\": \"Graz\"\n---\n\n# Weekly notes\n"))
        assertContains(markdown, "- first\n  - nested\n3. third\n4. fourth\n- [x] done task\n- [ ] open task\n\n> A quote")
        // Links to pages outside the export keep only their label.
        assertContains(markdown, "with a link and outside.")
        assertContains(markdown, table)
        assertContains(markdown, "**Tasks**\n\n| Name  | Tags  |\n| ----- | ----- |\n| Write | #work |")
        assertContains(markdown, "*This database view could not be exported.*")
        // Callouts (docs/callouts.md §4): canonical headers, every line prefixed, the warning's fold marker dropped.
        assertContains(markdown, "> [!WARNING] Careful *now*\n> Body with \$y^3\$.\n>\n> - item\n>\n> > [!TIP]+ Nested\n> > ```kotlin\n> > val x = 1\n> > ```\n\nÜnïcödé")
    }

    @Test
    fun obsidianAliasesKeepTheirWordInMarkdownAndUseTheMappedTypeInHtml() {
        val page = ExportPage(rootId, "A", blocks = listOf(ExportBlock.Text("> [!bug]- "), ExportBlock.Text("> Broken"), ExportBlock.Text(""), ExportBlock.Text("> [!info]- Read me"), ExportBlock.Text("> Body")))
        val markdown = PageExport.export(ExportInput(page), ExportFormat.Markdown).bytes.decodeToString()
        assertContains(markdown, "> [!BUG]\n> Broken")
        assertContains(markdown, "> [!INFO]- Read me\n> Body")
        val html = PageExport.export(ExportInput(page), ExportFormat.Html).bytes.decodeToString()
        assertContains(html, "<div class=\"callout callout-caution\"><div class=\"callout-title\">Bug</div>")
        assertContains(html, "<details class=\"callout callout-note\"><summary class=\"callout-title\">Read me</summary>")
    }

    @Test
    fun markdownWithSubpagesIsAZipWithRelativeLinks() {
        val file = PageExport.export(ExportInput(root), ExportFormat.Markdown)
        assertEquals("Weekly notes.zip", file.name)
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(file.bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().decodeToString()
            }
        }
        assertEquals(listOf("Weekly notes.md", "Weekly notes/Recipes drinks.md"), entries.keys.toList())
        assertContains(entries.getValue("Weekly notes.md"), "[link](Weekly%20notes/Recipes%20drinks.md)")
        assertContains(entries.getValue("Weekly notes/Recipes drinks.md"), "Back to [the start](../Weekly%20notes.md).")
    }

    @Test
    fun htmlIsSelfContainedAndEscaped() {
        val math = mapOf(MathKey("x^2", false) to MathImage(RasterImage(2, 2, IntArray(4) { -0x1000000 }), 10f, 8f, 2f))
        val html = PageExport.export(ExportInput(root, math), ExportFormat.Html).bytes.decodeToString()
        assertContains(html, "<h1 class=\"title\">Weekly notes</h1>")
        assertContains(html, "<strong>bold</strong>, <em>italic</em>, <s>gone</s>, <code>code</code>")
        assertContains(html, "<img class=\"math\" alt=\"x^2\" src=\"data:image/png;base64,")
        assertContains(html, "<a href=\"#page-${childId.value}\">link</a>")
        assertContains(html, "and outside.")
        assertContains(html, "<ul><li>first<ul><li>nested</li></ul></li></ul><ol start=\"3\"><li>third</li><li>fourth</li></ol>")
        assertContains(html, "<input type=\"checkbox\" disabled checked>done task")
        assertContains(html, "<blockquote>\n<p>A quote &lt;with&gt; &amp; markup</p>\n</blockquote>")
        assertContains(html, "<div class=\"callout callout-warning\"><div class=\"callout-title\">Careful <em>now</em></div>\n<p>Body with")
        assertContains(html, "<ul><li>item</li></ul>\n<details class=\"callout callout-tip\" open><summary class=\"callout-title\">Nested</summary>\n<pre><code class=\"language-kotlin\">val x = 1</code></pre>\n</details>\n</div>")
        assertContains(html, "<th style=\"text-align:right\">Price</th>")
        assertContains(html, "<td>Pipe | cell</td>")
        assertContains(html, "<td style=\"text-align:center\"><ul><li>one</li><li>two</li></ul></td>")
        assertContains(html, "<code class=\"math\">E = mc^2</code>")
        assertContains(html, "<article id=\"page-${childId.value}\">")
        assertFalse(html.contains("<script"))
    }

    @Test
    fun headerCanBeRenamedOrLeftOut() {
        val single = root.copy(subpages = emptyList(), properties = emptyList())
        val renamed = PageExport.export(ExportInput(single, header = ExportHeader("Week 47")), ExportFormat.Markdown).bytes.decodeToString()
        assertTrue(renamed.startsWith("# Week 47\n\n# Overview\n"))
        val untitled = PageExport.export(ExportInput(single, header = null), ExportFormat.Markdown).bytes.decodeToString()
        assertTrue(untitled.startsWith("# Overview\n\nSome **bold**"))
        // Subpages keep their own titles; the file name stays the page's.
        val html = PageExport.export(ExportInput(root, header = null), ExportFormat.Html)
        assertEquals("Weekly notes.html", html.name)
        val text = html.bytes.decodeToString()
        assertFalse(text.contains("<h1 class=\"title\">Weekly notes</h1>"))
        assertContains(text, "<h1 class=\"title\">Recipes / drinks</h1>")
    }

    @Test
    fun pdfHeaderAndFooterAreOptional() {
        val long = root.copy(blocks = List(80) { ExportBlock.Text("Paragraph $it " + "lorem ipsum ".repeat(20)) }, subpages = emptyList())
        fun pdf(options: PdfOptions) =
            PageExport.export(ExportInput(long, pdf = options), ExportFormat.Pdf, appFonts()).bytes
        val plain = pdf(PdfOptions(footer = PdfBand()))
        val decorated = pdf(PdfOptions(header = PdfBand(start = PdfSlot.Text, end = PdfSlot.Date), text = "Weekly notes", date = "20 Nov 2026"))
        File("build/export-samples").apply { mkdirs() }.resolve("decorated.pdf").writeBytes(decorated)
        assertTrue(decorated.size > plain.size)
    }

    @Test
    fun mathSourcesCoverInlineBlocksAndCells() {
        val page = ExportPage(rootId, "M", blocks = listOf(ExportBlock.Text("a \$b\$"), ExportBlock.Text("$$\nc\n$$"), ExportBlock.Text("| \$d\$ |\n| --- |"), ExportBlock.Text("> [!NOTE] \$t\$"), ExportBlock.Text("> > \$e\$")))
        assertEquals(setOf(MathKey("b", false), MathKey("c", true), MathKey("d", false), MathKey("t", false), MathKey("e", false)), PageExport.mathSources(page))
    }

    /** Table cells take the same inline Markdown and math as text blocks (docs/ui-tables.md "Markdown in cells"). */
    @Test
    fun formattedAndMathCellsExport() {
        val cells = """
            | **Name** | Formula |
            | --- | --- |
            | *slanted* ~~old~~ `code` | ${'$'}\|x\| = 1${'$'} |
            | see [Child](hiki:page/${childId.value}) | - ${'$'}a^2${'$'} item<br>plain **end** |
        """.trimIndent()
        val page = ExportPage(rootId, "Cells", blocks = listOf(ExportBlock.Text(cells)), subpages = listOf(child.copy(subpages = emptyList())))
        assertEquals(setOf(MathKey("|x| = 1", false), MathKey("a^2", false), MathKey("E = mc^2", true)), PageExport.mathSources(page))

        // Markdown keeps the cell source, pipes in math still escaped so the row stays one GFM row.
        val single = page.copy(subpages = emptyList())
        assertContains(PageExport.export(ExportInput(single), ExportFormat.Markdown).bytes.decodeToString(), "| *slanted* ~~old~~ `code` | ${'$'}\\|x\\| = 1${'$'} |")

        val math = mapOf(MathKey("a^2", false) to MathImage(RasterImage(2, 2, IntArray(4) { -0x1000000 }), 10f, 8f, 2f))
        val html = PageExport.export(ExportInput(page, math), ExportFormat.Html).bytes.decodeToString()
        assertContains(html, "<th><strong>Name</strong></th>")
        assertContains(html, "<td><em>slanted</em> <s>old</s> <code>code</code></td>")
        // Without a rendered image the formula falls back to its source (as in text blocks), the pipes unescaped.
        assertContains(html, "<td><code class=\"math\">${'$'}|x| = 1${'$'}</code></td>")
        assertContains(html, "<td>see <a href=\"#page-${childId.value}\">Child</a></td>")
        assertContains(html, "<li><img class=\"math\" alt=\"a^2\" src=\"data:image/png;base64,")
        assertContains(html, "plain <strong>end</strong>")
    }

    @Test
    fun pdfIsWritten() {
        val fonts = appFonts()
        val longTable = Table(
            listOf(ColumnAlignment.Start, ColumnAlignment.End),
            listOf(listOf("Row", "Value")) + (1..80).map { listOf("Row number $it with some text to wrap a little", "$it") },
        )
        val long = root.copy(blocks = root.blocks + ExportBlock.Database("Long", longTable) + List(30) { ExportBlock.Text("Paragraph $it " + "lorem ipsum ".repeat(20)) } +
            ExportBlock.Text("> [!NOTE] A long callout across sheets") + List(40) { ExportBlock.Text("> Quoted $it " + "lorem ipsum ".repeat(20)) })
        val math = mapOf(MathKey("x^2", false) to MathImage(RasterImage(20, 16, IntArray(320) { -0x1000000 }), 10f, 8f, 2f))
        val file = PageExport.export(ExportInput(long, math), ExportFormat.Pdf, fonts)
        assertEquals("Weekly notes.pdf", file.name)
        val text = file.bytes.decodeToString(0, 9)
        assertEquals("%PDF-1.7\n", text)
        // Saved for external checks (qpdf --check, pdftotext); small: fonts are subsets.
        val samples = File("build/export-samples").apply { mkdirs() }
        File(samples, file.name).writeBytes(file.bytes)
        File(samples, "Weekly notes.html").writeBytes(PageExport.export(ExportInput(root, math), ExportFormat.Html).bytes)
        assertTrue(file.bytes.size < 400_000, "PDF is ${file.bytes.size} bytes")
    }

    private fun appFonts(): PdfFonts {
        // The app's ExportFonts: Inter's static PDF instances (hiki/tools/fonts) and JetBrains Mono.
        val resources = File("../app/src/commonMain/composeResources")
        fun read(path: String) = File(resources, path).readBytes()
        return PdfFonts(
            read("files/pdf/inter-400.ttf"), read("files/pdf/inter-600.ttf"), read("files/pdf/inter-700.ttf"),
            read("font/jetbrains_mono_regular.ttf"), read("font/jetbrains_mono_bold.ttf"),
        )
    }
}
