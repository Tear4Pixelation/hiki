package io.hiki.app.export

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.hiki.app.data.HikiSession
import io.hiki.core.export.ExportFile
import io.hiki.core.export.ExportFormat
import io.hiki.core.export.ExportInput
import io.hiki.core.export.ExportPage
import io.hiki.core.export.MathImage
import io.hiki.core.export.MathKey
import io.hiki.core.export.PageExport
import io.hiki.core.export.PdfFonts
import io.hiki.core.export.PdfOrganization
import io.hiki.core.export.PdfRendering
import io.hiki.core.export.PdfSlot
import io.hiki.core.model.PageId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The page export the app's Export UI calls (docs/export.md): one page, optionally with its subpages, as Markdown, HTML
 * or PDF, saved where the user chooses.
 *
 * Get one with [HikiSession.pageExporter] (or [rememberPageExporter] in a composition, which also renders math). Every
 * function suspends; call them from the UI's coroutine scope (math is rendered on the calling thread, the file is
 * encoded on `Dispatchers.Default`).
 *
 * @param builder resolves the page's store data (blocks, database views, properties, inline formulas, subpages).
 * @param math renders formulas for HTML and PDF; null exports every formula as its LaTeX source.
 * @param fonts the fonts a PDF embeds for a font theme's selection (null: the default set), read on first use.
 * @param beforeExport runs first: the session writes pending edits so the export holds what the editor shows.
 * @param images the workspace's uploaded images (docs/images.md "Export"): each image block's original, decoded for
 *   PDF; null exports every image as its alt text.
 * @param organization the server a PDF's Organization slot shows; null when the user isn't a full member (a guest, a
 *   local workspace).
 * @param today today's date in the user's date format (a PDF's Date slot).
 */
class PageExporter(
    private val builder: ExportPageBuilder,
    private val math: ExportMathRenderer? = null,
    private val fonts: suspend (io.hiki.app.fonts.FontSelection?) -> PdfFonts = { ExportFonts.pdfFonts(it) },
    private val beforeExport: suspend () -> Unit = {},
    private val images: io.hiki.app.images.PageImages? = null,
    private val organization: suspend () -> ExportOrganization? = { null },
    private val today: () -> String = { "" },
    private val decodedImages: DecodedImages? = null,
) {
    /**
     * The export model of [pageId] with [options], without laying it out: what the exporters will show (for a preview,
     * a page count or tests). Pending edits are written first.
     *
     * @throws IllegalArgumentException when the page doesn't exist or is in the trash.
     */
    suspend fun page(pageId: PageId, options: ExportOptions = ExportOptions()): ExportPage {
        beforeExport()
        return builder.build(pageId, options)
    }

    /**
     * Exports [pageId] as [format] with [options] and returns the file, ready to save:
     * - [ExportFormat.Markdown]: `<title>.md`; with subpages a `<title>.zip` of `.md` files (a folder per parent). Math
     *   stays LaTeX (`$…$`, `$$` blocks).
     * - [ExportFormat.Html]: one self-contained `<title>.html` (math as embedded images when a math renderer is set).
     * - [ExportFormat.Pdf]: `<title>.pdf` on [ExportOptions.paperSize], Inter and JetBrains Mono embedded.
     *
     * A database view that can't be evaluated, a property or a formula that fails degrade to a note or their source;
     * the export itself only fails for a missing page ([IllegalArgumentException]) or an exporter bug.
     */
    suspend fun export(pageId: PageId, format: ExportFormat, options: ExportOptions = ExportOptions()): ExportFile {
        if (format == ExportFormat.Pdf) return renderPdf(pageId, options).file
        val page = page(pageId, options)
        val images: Map<MathKey, MathImage> = if (format != ExportFormat.Markdown && math != null) math.renderAll(PageExport.mathSources(page)) else emptyMap()
        val files = exportImages(page, format)
        return withContext(Dispatchers.Default) {
            PageExport.export(ExportInput(page, images, options.paperSize, options.header, images = files), format)
        }
    }

    /**
     * The PDF of [pageId] with [options] and its sheets as a display list (the Export dialog's preview): the fonts of
     * `options.pdf.fonts`, the Date slot's date (today unless one was chosen) and the organization for the header and footer slots.
     */
    suspend fun renderPdf(pageId: PageId, options: ExportOptions = ExportOptions()): PdfRendering {
        val page = page(pageId, options)
        val images: Map<MathKey, MathImage> = if (math != null) math.renderAll(PageExport.mathSources(page)) else emptyMap()
        val pdfFonts = fonts(options.pdf.fonts)
        val files = exportImages(page, ExportFormat.Pdf)
        val usesOrganization = (options.pdf.header.slots + options.pdf.footer.slots).contains(PdfSlot.Organization)
        val organizationSlot = if (usesOrganization) organizationOf() else null
        val date = options.pdf.date?.let { chosen -> io.hiki.app.properties.formatDate(chosen) } ?: today()
        val pdf = options.pdf.options(date, organizationSlot)
        return withContext(Dispatchers.Default) {
            PageExport.renderPdf(ExportInput(page, images, options.paperSize, options.header, pdf, images = files), pdfFonts)
        }
    }

    /** The organization with its icon decoded (kept while the dialog asks again with the same icon). */
    private suspend fun organizationOf(): PdfOrganization? {
        val found = organization() ?: return null
        val png = found.iconPng ?: EMPTY
        val cached = organizationCache
        if (cached != null && cached.first.contentEquals(png) && cached.second.name == found.name) return cached.second
        val icon = found.iconPng?.let { bytes ->
            io.hiki.core.files.ImageSniffer.sniff(bytes)?.let { info -> runCatching { io.hiki.app.images.AppImageCodec().decode(bytes, info, ORGANIZATION_ICON_PIXELS) }.getOrNull() }
        }
        return PdfOrganization(found.name, icon).also { organizationCache = png to it }
    }

    private var organizationCache: Pair<ByteArray, PdfOrganization>? = null

    /**
     * The originals of the page's uploaded images ([PageExport.imageSources]), each asked for on the page that shows it
     * (a subpage's image on the subpage); decoded to pixels for PDF. An image that can't be had exports as its alt text.
     */
    private suspend fun exportImages(page: ExportPage, format: ExportFormat): Map<io.hiki.core.files.FileId, io.hiki.core.export.ExportImage> {
        val pageImages = images ?: return emptyMap()
        val pages = page.allPages()
        val found = LinkedHashMap<io.hiki.core.files.FileId, io.hiki.core.export.ExportImage>()
        for (fileId in PageExport.imageSources(page)) {
            val showing = pages.filter { candidate -> fileId in PageExport.imageSources(candidate.copy(subpages = emptyList(), linkedPages = emptyList())) }
            val ready = (showing.ifEmpty { listOf(page) }).firstNotNullOfOrNull { candidate ->
                pageImages.files.original(candidate.id, fileId) as? io.hiki.storage.files.ImageLoad.Ready
            } ?: continue
            val pixels = if (format == ExportFormat.Pdf) {
                val decode: suspend () -> io.hiki.core.export.RasterImage? = { pageImages.codec.decode(ready.bytes, ready.info, PDF_IMAGE_MAX_WIDTH) }
                if (decodedImages != null) decodedImages.pixels(fileId, ready.bytes, decode) else decode()
            } else {
                null
            }
            found[fileId] = io.hiki.core.export.ExportImage(ready.bytes, ready.info, pixels)
        }
        return found
    }

    /**
     * [export], then [saver] (the platform's save dialog or download, [LocalFileSaver]) with the file's suggested name
     * and type.
     *
     * @return true when the file was saved (web: the download started), false when the user cancelled or writing
     *   failed. Export failures throw as in [export].
     */
    suspend fun exportAndSave(pageId: PageId, format: ExportFormat, saver: FileSaver, options: ExportOptions = ExportOptions()): Boolean {
        val file = export(pageId, format, options)
        return saver.save(file.name, file.mimeType, file.bytes)
    }

    /**
     * This exporter with formulas rendered by [math] (the Export dialog adds it while it is open), and its own cache of
     * decoded images that lives as long as the dialog.
     */
    fun withMath(math: ExportMathRenderer): PageExporter = PageExporter(builder, math, fonts, beforeExport, images, organization, today, DecodedImages())

    /** This exporter with the Organization and Date slots' sources (the Export dialog sets them). */
    fun withSlots(organization: suspend () -> ExportOrganization?, today: () -> String): PageExporter =
        PageExporter(builder, math, fonts, beforeExport, images, organization, today, decodedImages)

    /**
     * Images already decoded for a PDF, by file and original bytes: the Export dialog lays the PDF out again on every
     * option change, and decoding each photo again is slow. The same pixels also
     * let the preview keep its bitmaps.
     */
    class DecodedImages {
        private val entries = HashMap<io.hiki.core.files.FileId, Pair<ByteArray, io.hiki.core.export.RasterImage?>>()

        suspend fun pixels(fileId: io.hiki.core.files.FileId, bytes: ByteArray, decode: suspend () -> io.hiki.core.export.RasterImage?): io.hiki.core.export.RasterImage? {
            entries[fileId]?.let { (original, pixels) -> if (original === bytes || original.contentEquals(bytes)) return pixels }
            return decode().also { entries[fileId] = bytes to it }
        }
    }

    private companion object {
        /** A PDF image's pixels are decoded at most this wide (sharp at A4 width, 300 dpi short of 8 inches). */
        const val PDF_IMAGE_MAX_WIDTH = 2400

        /** The organization's icon is decoded at most this wide (it is drawn 11 pt tall). */
        const val ORGANIZATION_ICON_PIXELS = 128

        val EMPTY = ByteArray(0)
    }
}

/**
 * The [PageExporter] of [session] for this composition, without a math renderer: the LaTeX renderer (and with it the
 * KaTeX fonts, about 300 KB on the web) is only set up while the Export dialog is open ([ExportOverlay] adds it with
 * [PageExporter.withMath]), never at app start. The Export UI saves its result with [LocalFileSaver].
 */
@Composable
fun rememberPageExporter(session: HikiSession): PageExporter = remember(session) { session.pageExporter() }
