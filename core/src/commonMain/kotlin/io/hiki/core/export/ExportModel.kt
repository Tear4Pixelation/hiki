package io.hiki.core.export

import io.hiki.core.files.FileId
import io.hiki.core.files.ImageInfo
import io.hiki.core.markdown.Table
import io.hiki.core.model.PageId

/**
 * Page export (docs/export.md): one page, optionally with its subpages, as Markdown, HTML or PDF. The exporters are
 * pure and platform-free (web, desktop, Android and the server run the same code) and use no libraries: Markdown and
 * HTML are text, PDF is written by [PdfExport] with the app's own fonts embedded as subsets.
 *
 * The caller resolves everything that needs the store or the UI into an [ExportPage] first: property values as display
 * text, database blocks as the table their active view shows, inline formulas replaced by their values (or left as
 * code), rendered math as pixels. The exporters only lay out what they are given.
 */
data class ExportPage(
    val id: PageId,
    /** The page title as shown (blank: "Untitled"). */
    val title: String,
    /** The page's properties in display order; empty to leave them out. */
    val properties: List<ExportProperty> = emptyList(),
    /** The page's blocks in order (deleted blocks already left out). */
    val blocks: List<ExportBlock> = emptyList(),
    /** Subpages in sidebar order; only filled when the export includes subpages. */
    val subpages: List<ExportPage> = emptyList(),
    /**
     * The exported page only: the pages it (or an exported subpage) links to, appended after everything else
     * (docs/export.md "Linked pages"); each appears once, without its own subpages or links. Empty unless asked for.
     */
    val linkedPages: List<ExportPage> = emptyList(),
) {
    val displayTitle: String get() = title.ifBlank { "Untitled" }

    /**
     * Every page of the export in reading order: this page, its subpages depth first (each complete before the next),
     * then the linked pages. Nothing is interleaved: a page's own content always comes before any page after it.
     */
    fun allPages(): List<ExportPage> = buildList {
        fun visit(page: ExportPage) {
            add(page)
            page.subpages.forEach(::visit)
        }
        visit(this@ExportPage)
        addAll(linkedPages)
    }
}

/** One property as display text: `Status: Done`. A group's [value] is empty and its subproperties are [children]. */
data class ExportProperty(val name: String, val value: String, val children: List<ExportProperty> = emptyList())

sealed interface ExportBlock {
    /**
     * A block's Markdown text as stored (`BlockSyntax` decides its kind: heading, list item, table, code, math, …).
     * Inline formulas `{= … }` the caller did not replace by a value are exported as their code.
     */
    data class Text(val markdown: String) : ExportBlock

    /**
     * A database block resolved to the view it shows: [title] (the view's name, may be blank) and its rows as a table
     * whose header row holds the column names. [table] is null when the view could not be evaluated (exported as a
     * one-line note).
     */
    data class Database(
        val title: String,
        val table: Table?,
        /** Per data row (the header excluded): the row's page, which a published site links when it is published. */
        val rowPageIds: List<PageId?> = emptyList(),
    ) : ExportBlock
}

/** A LaTeX formula: [display] for a `$$` block, false for inline `$…$`. The key of [ExportInput.math]. */
data class MathKey(val latex: String, val display: Boolean)

/**
 * A formula rendered to pixels by the caller (the app's LaTeX renderer). [image] is drawn [widthPt] × [heightPt]
 * points (1 pt = 1/72 in; the image may have a higher pixel density), and [depthPt] of that height lies below the
 * text baseline (0 for display math, which is centred on its own line).
 */
data class MathImage(val image: RasterImage, val widthPt: Float, val heightPt: Float, val depthPt: Float = 0f)

/** Non-premultiplied ARGB pixels, row by row from the top (Compose `ImageBitmap.readPixels` order). */
class RasterImage(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(width > 0 && height > 0 && argb.size == width * height) { "an image has width × height pixels" }
    }
}

/**
 * An uploaded image resolved by the caller: its original [bytes] (Markdown and HTML embed them as they are) and, for
 * PDF, [pixels] decoded by the app (any format; a PDF without them shows the alt text).
 */
class ExportImage(val bytes: ByteArray, val info: ImageInfo, val pixels: RasterImage? = null)

enum class ExportFormat(val extension: String, val mimeType: String) {
    Markdown("md", "text/markdown"),
    Html("html", "text/html"),
    Pdf("pdf", "application/pdf"),
}

enum class PaperSize(val widthPt: Float, val heightPt: Float) {
    A4(595.28f, 841.89f),
    Letter(612f, 792f),
}

/**
 * One TrueType font file a PDF embeds: [bytes], and for a variable font the [weight] (`wght`) to draw it at, instanced
 * at export time (docs/pdf-export-options.md §2). [sizeScale] enlarges text set in it (a family with a small x-height,
 * as the editor does). [key] names the font for the preview's display list ([PdfSheet]).
 */
class PdfFontFile(val bytes: ByteArray, val weight: Float? = null, val sizeScale: Float = 1f, val key: String = "") {
    /** The axis values to instance at: none for a static font. */
    internal val coordinates: Map<String, Float> get() = weight?.let { mapOf("wght" to it) } ?: emptyMap()
}

/**
 * The fonts a PDF embeds: body text ([regular], [semibold] for table headers and callout titles, [bold]), code ([mono],
 * [monoBold]), the title and headings ([heading]; [semibold] when not given) and a [fallback] for characters the body
 * font lacks (Inter when a theme's body font isn't Inter). The default set is Inter and JetBrains Mono.
 */
class PdfFonts(
    val regular: PdfFontFile,
    val semibold: PdfFontFile,
    val bold: PdfFontFile,
    val mono: PdfFontFile,
    val monoBold: PdfFontFile,
    val heading: PdfFontFile = semibold,
    val fallback: PdfFontFile? = null,
) {
    /** Static files (the app's Inter instances and JetBrains Mono). */
    constructor(regular: ByteArray, semibold: ByteArray, bold: ByteArray, mono: ByteArray, monoBold: ByteArray) :
        this(PdfFontFile(regular, key = "regular"), PdfFontFile(semibold, key = "semibold"), PdfFontFile(bold, key = "bold"), PdfFontFile(mono, key = "mono"), PdfFontFile(monoBold, key = "monoBold"))
}

/** Everything an export needs besides the page. */
data class ExportInput(
    val page: ExportPage,
    /** Rendered formulas (see [mathSources] for the keys to render); a formula missing here exports as its source. */
    val math: Map<MathKey, MathImage> = emptyMap(),
    /** PDF only. */
    val paperSize: PaperSize = PaperSize.A4,
    /** The header: the exported page's title at the top of the file, or null to leave it out. Subpages keep theirs. */
    val header: ExportHeader? = ExportHeader(),
    /** PDF only: page breaks, table of contents, header and footer, image captions ([PdfOptions]). */
    val pdf: PdfOptions = PdfOptions(),
    /**
     * The uploaded images the page shows (see [PageExport.imageSources] for the ids to resolve); an image missing here
     * exports as its alt text ("Image not available"). docs/images.md "Export".
     */
    val images: Map<FileId, ExportImage> = emptyMap(),
)

/** The title at the top of an export; [text] null means the page's own title ([ExportPage.displayTitle]). */
data class ExportHeader(val text: String? = null)

/**
 * How a PDF is laid out (docs/export.md "PDF options", decided in docs/pdf-export-options.md).
 *
 * @property smartBreaks headings move to the next sheet with the start of what follows, short blocks don't split, and
 *   a block that does split leaves at least two lines on each side. Off: sheets fill to the bottom margin (headings keep
 *   only two lines after them).
 * @property onePage one long sheet as wide as [ExportInput.paperSize] and as tall as the content (no page breaks, no page
 *   numbers; subpages and linked pages follow after a rule). Content taller than [PdfLimits.MAX_SHEET_HEIGHT] continues
 *   on another such sheet.
 * @property tableOfContents a "Contents" list after the exported page's title and properties, the content starting on
 *   the next sheet: headings down to this depth plus subpage and linked page titles, each with its page number (none
 *   with [onePage]) and a link. Null: none.
 * @property header the slots at the top of every sheet ([headerOnFirstSheet]: the first one too).
 * @property footer the slots at the bottom of every sheet.
 * @property text what a [PdfSlot.Text] slot shows (the caller passes the page title by default).
 * @property date what a [PdfSlot.Date] slot shows, formatted by the caller (the user's date format).
 * @property organization what a [PdfSlot.Organization] slot shows (the server's name and icon); null leaves the slot empty
 *   (guests, local workspaces).
 * @property imageCaptions an image's alt text as a caption under it.
 * @property imageScale images' size: 1 is as in Hiki (the same share of the column as in the editor, at most half a
 *   sheet tall); 0.5 half that. Kept within [MIN_IMAGE_SCALE] … [MAX_IMAGE_SCALE]; never wider than the column.
 * @property wrapText an image at most half the column wide that a paragraph follows sits at the column's end, and the
 *   paragraphs after it flow beside it, then under it.
 */
data class PdfOptions(
    val smartBreaks: Boolean = true,
    val onePage: Boolean = false,
    val tableOfContents: TocDepth? = null,
    val header: PdfBand = PdfBand(),
    val footer: PdfBand = PdfBand(center = PdfSlot.PageNumber),
    val headerOnFirstSheet: Boolean = true,
    val text: String = "",
    val date: String = "",
    val organization: PdfOrganization? = null,
    val imageCaptions: Boolean = true,
    val imageScale: Float = 1f,
    val wrapText: Boolean = false,
) {
    companion object {
        const val MIN_IMAGE_SCALE: Float = 0.25f
        const val MAX_IMAGE_SCALE: Float = 2f
    }
}

/** The three slots of a header or footer line. */
data class PdfBand(val start: PdfSlot = PdfSlot.None, val center: PdfSlot = PdfSlot.None, val end: PdfSlot = PdfSlot.None) {
    val slots: List<PdfSlot> get() = listOf(start, center, end)
    val isEmpty: Boolean get() = slots.all { it == PdfSlot.None }
}

/** What a header or footer slot shows. [PageNumber] is "2 / 5", only with more than one sheet. */
enum class PdfSlot { None, Date, Text, Organization, PageNumber }

/** The server a PDF's organization slot names: its [name] and [icon] (null: a badge with its initials). */
class PdfOrganization(val name: String, val icon: RasterImage? = null)

/** How deep a table of contents goes: headings of level 1 … [maxLevel]. */
enum class TocDepth(val maxLevel: Int) { H1(1), H2(2), H3(3), All(6) }

object PdfLimits {
    /** The largest sheet side viewers accept (PDF 32000 Annex C: 14,400 user units, 200 in). */
    const val MAX_SHEET_HEIGHT: Float = 14_400f
}

/** An export's result, ready to save: the file name already carries the extension (`.md`, `.zip`, `.html`, `.pdf`). */
class ExportFile(val name: String, val mimeType: String, val bytes: ByteArray)
