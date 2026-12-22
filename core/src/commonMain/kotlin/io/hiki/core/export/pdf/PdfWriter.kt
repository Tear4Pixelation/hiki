package io.hiki.core.export.pdf

import io.hiki.core.export.PdfSheetOp
import io.hiki.core.export.RasterImage
import io.hiki.core.export.codec.ByteBuilder
import io.hiki.core.export.codec.Deflate

/** A colour as three 0–1 components. */
internal data class PdfColor(val red: Float, val green: Float, val blue: Float) {
    /** As 0xAARRGGBB, opaque (the preview's display list). */
    val argb: Int
        get() = (0xFF shl 24) or ((red * 255f).toInt().coerceIn(0, 255) shl 16) or ((green * 255f).toInt().coerceIn(0, 255) shl 8) or (blue * 255f).toInt().coerceIn(0, 255)

    companion object {
        fun rgb(value: Int) = PdfColor(((value shr 16) and 0xFF) / 255f, ((value shr 8) and 0xFF) / 255f, (value and 0xFF) / 255f)
    }
}

/** A font embedded in a [PdfWriter]; records the glyphs used (and the text they stand for) for its subset. */
internal class PdfFont(val font: TrueTypeFont, val resourceName: String, val key: String = resourceName) {
    val usedGlyphs = LinkedHashMap<Int, String>()
}

internal class PdfImage(val image: RasterImage, val resourceName: String)

/**
 * One page's content stream (PDF coordinates: origin at the bottom left, y up, in points), and the same drawing as a
 * display list ([ops]) for previews. [bottom] crops the sheet from below (a long sheet ends under its content).
 */
internal class PdfPageContent(val width: Float, val height: Float) {
    val content = StringBuilder()
    val fonts = LinkedHashSet<PdfFont>()
    val images = LinkedHashSet<PdfImage>()
    val links = ArrayList<PdfLink>()
    val ops = ArrayList<PdfSheetOp>()
    var bottom: Float = 0f

    /**
     * Glyphs [glyphs] of [font] at baseline ([x], [y]); [text] holds the characters per glyph (for copy and search).
     * [skew] slants the text (synthetic italic: the fonts have no italic cut). [actualText] replaces the glyphs' text
     * for copy and search (characters the fonts lack, drawn as the missing-glyph box).
     */
    fun text(font: PdfFont, size: Float, x: Float, y: Float, glyphs: IntArray, text: List<String>, color: PdfColor, skew: Float = 0f, actualText: String? = null) {
        fonts += font
        if (actualText == null) glyphs.forEachIndexed { index, glyph -> font.usedGlyphs.getOrPut(glyph) { text[index] } } else font.usedGlyphs.getOrPut(0) { "" }
        if (actualText != null) content.append("/Span << /ActualText ").append(utf16Hex(actualText)).append(" >> BDC ")
        content.append("BT ").append(color(color, stroke = false)).append(' ')
            .append('/').append(font.resourceName).append(' ').append(number(size)).append(" Tf ")
            .append("1 0 ").append(number(skew)).append(" 1 ").append(number(x)).append(' ').append(number(y)).append(" Tm <")
        for (glyph in glyphs) content.append(glyph.toString(16).padStart(4, '0'))
        content.append("> Tj ET")
        content.append(if (actualText != null) " EMC\n" else "\n")
        ops += PdfSheetOp.Text(font.key, size, x, y, actualText ?: text.joinToString(""), color.argb, skew)
    }

    fun fillRect(x: Float, y: Float, width: Float, height: Float, color: PdfColor, radius: Float = 0f) {
        content.append(color(color, stroke = false)).append(' ')
        path(x, y, width, height, radius)
        content.append(" f\n")
        ops += PdfSheetOp.Rect(x, y, width, height, color.argb, radius, stroke = 0f)
    }

    fun strokeRect(x: Float, y: Float, width: Float, height: Float, color: PdfColor, lineWidth: Float, radius: Float = 0f) {
        content.append(color(color, stroke = true)).append(' ').append(number(lineWidth)).append(" w ")
        path(x, y, width, height, radius)
        content.append(" S\n")
        ops += PdfSheetOp.Rect(x, y, width, height, color.argb, radius, stroke = lineWidth)
    }

    fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: PdfColor, lineWidth: Float) {
        content.append(color(color, stroke = true)).append(' ').append(number(lineWidth)).append(" w ")
            .append(number(x1)).append(' ').append(number(y1)).append(" m ").append(number(x2)).append(' ').append(number(y2)).append(" l S\n")
        ops += PdfSheetOp.Line(x1, y1, x2, y2, color.argb, lineWidth)
    }

    /** A horizontal dotted line from [x1] to [x2] at [y] (a table of contents' leader). */
    fun dottedLine(x1: Float, y: Float, x2: Float, color: PdfColor) {
        content.append("q ").append(color(color, stroke = true)).append(" 0.9 w 1 J [0 3] 0 d ")
            .append(number(x1)).append(' ').append(number(y)).append(" m ").append(number(x2)).append(' ').append(number(y)).append(" l S Q\n")
        ops += PdfSheetOp.Line(x1, y, x2, y, color.argb, 0.9f, dotted = true)
    }

    /** A polyline through [points] (x, y pairs), stroked with round joins (the tick of a checked box). */
    fun polyline(points: List<Pair<Float, Float>>, color: PdfColor, lineWidth: Float) {
        content.append(color(color, stroke = true)).append(' ').append(number(lineWidth)).append(" w 1 J 1 j ")
        points.forEachIndexed { index, (x, y) -> content.append(number(x)).append(' ').append(number(y)).append(if (index == 0) " m " else " l ") }
        content.append("S 0 J 0 j\n")
        ops += PdfSheetOp.Polyline(points.flatMap { listOf(it.first, it.second) }.toFloatArray(), color.argb, lineWidth)
    }

    /** [image] in the box ([x], [y], [width], [height]), its corners rounded by [radius] (a clipping path). */
    fun image(image: PdfImage, x: Float, y: Float, width: Float, height: Float, radius: Float = 0f) {
        images += image
        content.append("q ")
        if (radius > 0f) {
            path(x, y, width, height, radius)
            content.append(" W n ")
        }
        content.append(number(width)).append(" 0 0 ").append(number(height)).append(' ')
            .append(number(x)).append(' ').append(number(y)).append(" cm /").append(image.resourceName).append(" Do Q\n")
        ops += PdfSheetOp.Image(image.image, x, y, width, height, minOf(radius, width / 2, height / 2))
    }

    private fun path(x: Float, y: Float, width: Float, height: Float, radius: Float) {
        if (radius <= 0f) {
            content.append(number(x)).append(' ').append(number(y)).append(' ').append(number(width)).append(' ').append(number(height)).append(" re")
            return
        }
        val r = minOf(radius, width / 2, height / 2)
        val k = r * 0.4477f // control point distance for a quarter circle (1 - 0.5523)
        val right = x + width
        val top = y + height
        content.append(number(x + r)).append(' ').append(number(y)).append(" m ")
            .append(number(right - r)).append(' ').append(number(y)).append(" l ")
            .append(number(right - k)).append(' ').append(number(y)).append(' ').append(number(right)).append(' ').append(number(y + k)).append(' ').append(number(right)).append(' ').append(number(y + r)).append(" c ")
            .append(number(right)).append(' ').append(number(top - r)).append(" l ")
            .append(number(right)).append(' ').append(number(top - k)).append(' ').append(number(right - k)).append(' ').append(number(top)).append(' ').append(number(right - r)).append(' ').append(number(top)).append(" c ")
            .append(number(x + r)).append(' ').append(number(top)).append(" l ")
            .append(number(x + k)).append(' ').append(number(top)).append(' ').append(number(x)).append(' ').append(number(top - k)).append(' ').append(number(x)).append(' ').append(number(top - r)).append(" c ")
            .append(number(x)).append(' ').append(number(y + r)).append(" l ")
            .append(number(x)).append(' ').append(number(y + k)).append(' ').append(number(x + k)).append(' ').append(number(y)).append(' ').append(number(x + r)).append(' ').append(number(y)).append(" c h")
    }

    private fun color(color: PdfColor, stroke: Boolean): String =
        "${number(color.red)} ${number(color.green)} ${number(color.blue)} ${if (stroke) "RG" else "rg"}"
}

/** A link area on a page to a destination key (resolved with [PdfWriter.destination] once every page is laid out). */
internal class PdfLink(val x: Float, val y: Float, val width: Float, val height: Float, val target: String)

/** A bookmark: [title] jumps to destination [target]; [children] nest under it. */
internal class PdfOutline(val title: String, val target: String, val children: MutableList<PdfOutline> = ArrayList())

/**
 * A minimal PDF 1.7 writer: pages, embedded subset TrueType fonts (Type0, Identity-H, with a ToUnicode map so text
 * can be copied and searched), RGBA images (an SMask for the alpha), internal links and bookmarks. Streams are
 * Flate-compressed with [Deflate].
 */
internal class PdfWriter(private val title: String) {
    val pages = ArrayList<PdfPageContent>()
    private val fonts = ArrayList<PdfFont>()
    private val images = ArrayList<PdfImage>()
    private val destinations = HashMap<String, Pair<Int, Float>>()
    val outlines = ArrayList<PdfOutline>()

    fun font(font: TrueTypeFont, key: String = ""): PdfFont = "F${fonts.size + 1}".let { name -> PdfFont(font, name, key.ifEmpty { name }).also { fonts += it } }

    fun image(image: RasterImage): PdfImage = PdfImage(image, "Im${images.size + 1}").also { images += it }

    fun newPage(width: Float, height: Float): PdfPageContent = PdfPageContent(width, height).also { pages += it }

    /** Marks [key] as pointing at [y] on page [pageIndex] (link and bookmark targets). The first mark wins. */
    fun destination(key: String, pageIndex: Int, y: Float) {
        destinations.getOrPut(key) { pageIndex to y }
    }

    /** The page index [key] points at, once marked. */
    fun destinationPage(key: String): Int? = destinations[key]?.first

    fun toByteArray(): ByteArray {
        val objects = ArrayList<ByteArray?>()
        fun reserve(): Int { objects += null; return objects.size }
        fun set(number: Int, body: String) { objects[number - 1] = body.encodeToByteArray() }
        fun setStream(number: Int, dictionary: String, data: ByteArray, compress: Boolean = true) {
            val stored = if (compress) Deflate.zlib(data) else data
            val filter = if (compress) " /Filter /FlateDecode" else ""
            objects[number - 1] = ByteBuilder(stored.size + 128).append("<< $dictionary$filter /Length ${stored.size} >>\nstream\n").append(stored).append("\nendstream").toByteArray()
        }

        val catalog = reserve()
        val pageTree = reserve()
        val pageNumbers = pages.map { reserve() }
        val fontNumbers = HashMap<PdfFont, Int>()
        for (font in fonts) if (font.usedGlyphs.isNotEmpty()) fontNumbers[font] = writeFont(font, ::reserve, ::set, ::setStream)
        val imageNumbers = HashMap<PdfImage, Int>()
        for (image in images) imageNumbers[image] = writeImage(image.image, ::reserve, ::setStream)

        fun destinationArray(key: String): String? = destinations[key]?.let { (pageIndex, y) -> "[${pageNumbers[pageIndex]} 0 R /XYZ 0 ${number(y)} null]" }

        pages.forEachIndexed { index, page ->
            val contents = reserve()
            setStream(contents, "", page.content.toString().encodeToByteArray())
            val fontResources = page.fonts.filter { it in fontNumbers }.joinToString(" ") { "/${it.resourceName} ${fontNumbers.getValue(it)} 0 R" }
            val imageResources = page.images.joinToString(" ") { "/${it.resourceName} ${imageNumbers.getValue(it)} 0 R" }
            val annotations = page.links.mapNotNull { link ->
                val destination = destinationArray(link.target) ?: return@mapNotNull null
                "<< /Type /Annot /Subtype /Link /Rect [${number(link.x)} ${number(link.y)} ${number(link.x + link.width)} ${number(link.y + link.height)}] /Border [0 0 0] /Dest $destination >>"
            }
            set(
                pageNumbers[index],
                "<< /Type /Page /Parent $pageTree 0 R /MediaBox [0 ${number(page.bottom)} ${number(page.width)} ${number(page.height)}] " +
                    "/Resources << /Font << $fontResources >> /XObject << $imageResources >> >> /Contents $contents 0 R" +
                    (if (annotations.isEmpty()) "" else " /Annots [${annotations.joinToString(" ")}]") + " >>",
            )
        }
        set(pageTree, "<< /Type /Pages /Kids [${pageNumbers.joinToString(" ") { "$it 0 R" }}] /Count ${pages.size} >>")

        val outlineRoot = writeOutlines(::reserve, ::set, ::destinationArray)
        val outlinePart = if (outlineRoot != null) " /Outlines $outlineRoot 0 R /PageMode /UseOutlines" else ""
        set(catalog, "<< /Type /Catalog /Pages $pageTree 0 R$outlinePart >>")
        val info = reserve()
        set(info, "<< /Title ${textString(title)} /Producer (Hiki) >>")

        val output = ByteBuilder()
        output.append("%PDF-1.7\n%").append(byteArrayOf(0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte())).append("\n")
        val offsets = IntArray(objects.size)
        objects.forEachIndexed { index, body ->
            offsets[index] = output.size
            output.append("${index + 1} 0 obj\n").append(body ?: "null".encodeToByteArray()).append("\nendobj\n")
        }
        val xref = output.size
        output.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        for (offset in offsets) output.append("${offset.toString().padStart(10, '0')} 00000 n \n")
        output.append("trailer\n<< /Size ${objects.size + 1} /Root $catalog 0 R /Info $info 0 R >>\nstartxref\n$xref\n%%EOF\n")
        return output.toByteArray()
    }

    private fun writeFont(
        font: PdfFont,
        reserve: () -> Int,
        set: (Int, String) -> Unit,
        setStream: (Int, String, ByteArray, Boolean) -> Unit,
    ): Int {
        val ttf = font.font
        val glyphs = font.usedGlyphs.keys.sorted()
        // A subset's name starts with a six-letter tag (PDF 32000 §9.6.4).
        val index = fonts.indexOf(font)
        val fontName = "HIKI${'A' + index / 26}${'A' + index % 26}+Hiki${font.resourceName}"
        val fontFile = reserve()
        val subset = ttf.subset(glyphs.toSet())
        setStream(fontFile, "/Length1 ${subset.size}", subset, true)
        val scale = 1000f / ttf.unitsPerEm
        val descriptor = reserve()
        set(
            descriptor,
            "<< /Type /FontDescriptor /FontName /$fontName /Flags 32 /FontBBox [-1000 ${(ttf.descender * scale).toInt()} 3000 ${(ttf.ascender * scale).toInt()}] " +
                "/ItalicAngle 0 /Ascent ${(ttf.ascender * scale).toInt()} /Descent ${(ttf.descender * scale).toInt()} /CapHeight ${(ttf.ascender * scale * 0.7f).toInt()} " +
                "/StemV 80 /FontFile2 $fontFile 0 R >>",
        )
        val widths = glyphs.joinToString(" ") { "$it [${ttf.advance1000(it)}]" }
        val cidFont = reserve()
        set(
            cidFont,
            "<< /Type /Font /Subtype /CIDFontType2 /BaseFont /$fontName /CIDSystemInfo << /Registry (Adobe) /Ordering (Identity) /Supplement 0 >> " +
                "/FontDescriptor $descriptor 0 R /CIDToGIDMap /Identity /DW 1000 /W [$widths] >>",
        )
        val toUnicode = reserve()
        setStream(toUnicode, "", toUnicodeMap(font.usedGlyphs).encodeToByteArray(), true)
        val type0 = reserve()
        set(type0, "<< /Type /Font /Subtype /Type0 /BaseFont /$fontName /Encoding /Identity-H /DescendantFonts [$cidFont 0 R] /ToUnicode $toUnicode 0 R >>")
        return type0
    }

    private fun toUnicodeMap(glyphs: Map<Int, String>): String = buildString {
        append("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n")
        append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n")
        append("1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n")
        for (chunk in glyphs.entries.filter { it.value.isNotEmpty() }.chunked(100)) {
            append(chunk.size).append(" beginbfchar\n")
            for ((glyph, text) in chunk) {
                append('<').append(glyph.toString(16).padStart(4, '0')).append("> <")
                for (character in text) append(character.code.toString(16).padStart(4, '0'))
                append(">\n")
            }
            append("endbfchar\n")
        }
        append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n")
    }

    private fun writeImage(image: RasterImage, reserve: () -> Int, setStream: (Int, String, ByteArray, Boolean) -> Unit): Int {
        val pixels = image.width * image.height
        val rgb = ByteArray(pixels * 3)
        val alpha = ByteArray(pixels)
        for (index in 0 until pixels) {
            val pixel = image.argb[index]
            rgb[3 * index] = (pixel ushr 16).toByte()
            rgb[3 * index + 1] = (pixel ushr 8).toByte()
            rgb[3 * index + 2] = pixel.toByte()
            alpha[index] = (pixel ushr 24).toByte()
        }
        val mask = reserve()
        setStream(mask, "/Type /XObject /Subtype /Image /Width ${image.width} /Height ${image.height} /ColorSpace /DeviceGray /BitsPerComponent 8", alpha, true)
        val number = reserve()
        setStream(number, "/Type /XObject /Subtype /Image /Width ${image.width} /Height ${image.height} /ColorSpace /DeviceRGB /BitsPerComponent 8 /SMask $mask 0 R", rgb, true)
        return number
    }

    /** The outline tree (PDF 32000 §12.3.3); null without bookmarks. */
    private fun writeOutlines(reserve: () -> Int, set: (Int, String) -> Unit, destinationOf: (String) -> String?): Int? {
        if (outlines.isEmpty()) return null
        val root = reserve()
        fun count(items: List<PdfOutline>): Int = items.sumOf { 1 + count(it.children) }
        fun writeLevel(items: List<PdfOutline>, parent: Int): Pair<Int, Int> {
            val numbers = items.map { reserve() }
            items.forEachIndexed { index, item ->
                val parts = StringBuilder("<< /Title ${textString(item.title)} /Parent $parent 0 R")
                if (index > 0) parts.append(" /Prev ${numbers[index - 1]} 0 R")
                if (index < items.lastIndex) parts.append(" /Next ${numbers[index + 1]} 0 R")
                destinationOf(item.target)?.let { parts.append(" /Dest $it") }
                if (item.children.isNotEmpty()) {
                    val (first, last) = writeLevel(item.children, numbers[index])
                    parts.append(" /First $first 0 R /Last $last 0 R /Count ${count(item.children)}")
                }
                parts.append(" >>")
                set(numbers[index], parts.toString())
            }
            return numbers.first() to numbers.last()
        }
        val (first, last) = writeLevel(outlines, root)
        set(root, "<< /Type /Outlines /First $first 0 R /Last $last 0 R /Count ${count(outlines)} >>")
        return root
    }

    private fun textString(text: String): String = utf16Hex(text)
}

/** A PDF text string in UTF-16BE (any language), as a hex string. */
internal fun utf16Hex(text: String): String = buildString {
    append("<FEFF")
    for (character in text) append(character.code.toString(16).padStart(4, '0'))
    append('>')
}

/** A number for a content stream: at most two decimals, no exponent. */
internal fun number(value: Float): String {
    val scaled = kotlin.math.round(value * 100).toLong()
    val negative = scaled < 0
    val absolute = if (negative) -scaled else scaled
    val whole = absolute / 100
    val fraction = absolute % 100
    val text = if (fraction == 0L) whole.toString() else "$whole." + fraction.toString().padStart(2, '0').trimEnd('0')
    return if (negative && absolute != 0L) "-$text" else text
}
