package io.hiki.app.export

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.fonts.FontRegistry
import io.hiki.app.fonts.FontSelection
import io.hiki.app.fonts.FontThemeSetting
import io.hiki.app.properties.CalendarDate
import io.hiki.app.settings.ExportPreferences
import io.hiki.core.export.ExportFile
import io.hiki.core.export.ExportFormat
import io.hiki.core.export.ExportHeader
import io.hiki.core.export.ExportPage
import io.hiki.core.export.PageExport
import io.hiki.core.export.PaperSize
import io.hiki.core.export.PdfBand
import io.hiki.core.export.PdfRendering
import io.hiki.core.export.PdfSlot
import io.hiki.core.export.TocDepth
import io.hiki.core.model.PageId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the Export dialog exports from: one page through the app's [PageExporter] ([pageExportSource]), or a fake in
 * tests.
 */
interface ExportSource {
    /** The export model with [options] (the preview draws it). */
    suspend fun page(options: ExportOptions): ExportPage

    /** The file as [format] with [options] (the size estimate). */
    suspend fun export(format: ExportFormat, options: ExportOptions): ExportFile

    /** The PDF with its sheets (the size estimate and the preview's real layout); null where there is none (fakes). */
    suspend fun renderPdf(options: ExportOptions): PdfRendering? = null

    /** Exports and saves with [saver]; false when the user cancelled the save dialog (or writing failed). */
    suspend fun exportAndSave(format: ExportFormat, options: ExportOptions, saver: FileSaver): Boolean
}

/** [pageId] exported with this exporter. */
fun PageExporter.pageExportSource(pageId: PageId): ExportSource = object : ExportSource {
    override suspend fun page(options: ExportOptions): ExportPage = this@pageExportSource.page(pageId, options)

    override suspend fun export(format: ExportFormat, options: ExportOptions): ExportFile = this@pageExportSource.export(pageId, format, options)

    override suspend fun renderPdf(options: ExportOptions): PdfRendering = this@pageExportSource.renderPdf(pageId, options)

    override suspend fun exportAndSave(format: ExportFormat, options: ExportOptions, saver: FileSaver): Boolean =
        this@pageExportSource.exportAndSave(pageId, format, saver, options)
}

/** The PDF's paper: A4, Letter, or one long page (A4 wide, docs/pdf-export-options.md "As decided" 7). */
enum class ExportPaper(val label: String) { A4("A4"), Letter("Letter"), OnePage("One long page") }

/** The Font menu: Default (Inter), the editor's theme, or Custom (a preset or own fonts, in the Custom font submenu). */
enum class ExportFontMode { Default, Editor, Custom }

/** The Custom font submenu's two halves: Choose theme (a preset) and Custom theme (own fonts and weights). */
enum class CustomFontMode { Theme, Custom }

/**
 * A level of the options pane: the main options, or a submenu that replaces them (sliding in from the right, back
 * reversing it). [title] heads a submenu.
 */
enum class ExportPanel(val title: String) {
    Main("Export"),
    CustomFont("Custom font"),
    HeadingFont("Headings font"),
    BodyFont("Body font"),
    CodeFont("Code font"),
    HeaderFooter("Header & footer"),
    Images("Images"),
}

/**
 * The Export dialog's state (docs/export.md "Export dialog"; the PDF options in docs/pdf-export-options.md "As
 * decided"): the format and options, the options pane's submenus, the preview's page model and PDF sheets, the size
 * estimate and the export in progress.
 *
 * [pageTitle] names the file and is the title text's default; [subpageCount] counts every subpage, all levels (the
 * Subpages row hides at 0). [preferences] keeps the last used format and switches on this device (null: none kept).
 * [editorTheme] is the editor's current font theme (the Font menu's "Editor theme"). [scope] runs the preview, estimate
 * and export jobs; [onExported] closes the dialog after a saved export, [onFailed] reports an export that threw.
 */
@Stable
class ExportDialogState(
    val pageTitle: String,
    val subpageCount: Int,
    private val source: ExportSource,
    private val scope: CoroutineScope,
    private val saver: FileSaver?,
    private val preferences: ExportPreferences? = null,
    private val onExported: () -> Unit = {},
    private val onFailed: (String) -> Unit = {},
    /** How long option changes settle before the size is estimated again. */
    private val estimateDelayMillis: Long = ESTIMATE_DELAY_MILLIS,
    private val editorTheme: () -> FontThemeSetting = { FontThemeSetting.Default },
) {
    /** Whether the Organization slot can show anything (a full member of a server; never a guest). */
    var organizationAvailable: Boolean by mutableStateOf(false)

    var format: ExportFormat by mutableStateOf(formatOf(preferences?.format))
        private set
    var titleShown: Boolean by mutableStateOf(preferences?.title ?: true)
        private set
    var titleText: String by mutableStateOf(pageTitle)
        private set
    var includeProperties: Boolean by mutableStateOf(preferences?.properties ?: false)
        private set
    var includeSubpages: Boolean by mutableStateOf(subpageCount > 0 && preferences?.subpages == true)
        private set
    var includeLinkedPages: Boolean by mutableStateOf(preferences?.linkedPages ?: false)
        private set
    var formulaValues: Boolean by mutableStateOf(preferences?.formulaValues ?: true)
        private set
    var paper: ExportPaper by mutableStateOf(paperOf(preferences?.paper))
        private set

    // ---- PDF ----

    var smartBreaks: Boolean by mutableStateOf(preferences?.smartBreaks ?: true)
        private set
    var imageCaptions: Boolean by mutableStateOf(preferences?.imageCaptions ?: true)
        private set

    /** Images' size in percent of their size in Hiki (25–200). */
    var imagePercent: Int by mutableStateOf(preferences?.imagePercent ?: 100)
        private set
    var wrapText: Boolean by mutableStateOf(preferences?.wrapText ?: false)
        private set
    var contents: Boolean by mutableStateOf(preferences?.contents.let { it != null && it != OFF })
        private set
    var contentsDepth: TocDepth by mutableStateOf(depthOf(preferences?.contentsDepth ?: preferences?.contents))
        private set
    var header: PdfBand by mutableStateOf(bandOf(preferences?.header) ?: PdfBand())
        private set
    var footer: PdfBand by mutableStateOf(bandOf(preferences?.footer) ?: PdfBand(center = PdfSlot.PageNumber))
        private set
    var headerOnFirstPage: Boolean by mutableStateOf(preferences?.headerOnFirstPage ?: true)
        private set

    /** The Text slot's custom text (kept per device). */
    var slotText: String by mutableStateOf(preferences?.slotText.orEmpty())
        private set

    /** The Date slot's chosen date; null: the current date (the day of the export). Not kept: a fixed date is per export. */
    var slotDate: CalendarDate? by mutableStateOf(null)
        private set
    var fontMode: ExportFontMode by mutableStateOf(ExportFontMode.entries.firstOrNull { it.name.lowercase() == preferences?.font } ?: ExportFontMode.Default)
        private set
    var customFontMode: CustomFontMode by mutableStateOf(if (preferences?.customFontMode == "custom") CustomFontMode.Custom else CustomFontMode.Theme)
        private set
    var customPreset: String by mutableStateOf(preferences?.customPreset?.let { FontRegistry.preset(it)?.id } ?: FontRegistry.CLASSIC)
        private set
    var customSelection: FontSelection by mutableStateOf(FontThemeSetting.decode(preferences?.customSelection)?.selection ?: editorTheme().selection)
        private set

    /** The options pane's levels, the main options first; the last is shown. */
    var panels: List<ExportPanel> by mutableStateOf(listOf(ExportPanel.Main))
        private set

    val panel: ExportPanel get() = panels.last()

    /** The page model the preview draws (always with properties: the Properties row names them); null until loaded. */
    var page: ExportPage? by mutableStateOf(null)
        private set

    /** The preview could not be built (the page is gone, or the builder failed). */
    var pageFailed: Boolean by mutableStateOf(false)
        private set

    /** The estimated file size in bytes; null while it is being computed (or it failed). */
    var sizeBytes: Long? by mutableStateOf(null)
        private set

    /** The PDF's sheet count from the latest estimate (the preview's "1 / N"); 1 until known. */
    var sheets: Int by mutableStateOf(1)
        private set

    /** The latest PDF layout (the preview draws its sheets); kept while a newer one is computed. */
    var rendering: PdfRendering? by mutableStateOf(null)
        private set

    var exporting: Boolean by mutableStateOf(false)
        private set

    private var pageJob: Job? = null
    private var estimateJob: Job? = null
    private var loadedKey: Pair<Boolean, Boolean>? = null

    /** Title text differs from the page title: the undo button shows. */
    val titleEdited: Boolean get() = titleText != pageTitle

    /** The suggested file name: `<page title>.md|zip|html|pdf` (the header never renames the file). */
    val fileName: String
        get() = PageExport.fileName(pageTitle, if (format == ExportFormat.Markdown && (includeSubpages || includeLinkedPages)) "zip" else format.extension)

    /** The editor's theme now (the Font menu names it). */
    val editorThemeSetting: FontThemeSetting get() = editorTheme()

    /** The fonts the PDF uses: null for Default (Inter), else the editor's theme, a preset or the custom selection. */
    val fontSelection: FontSelection?
        get() = when (fontMode) {
            ExportFontMode.Default -> null
            ExportFontMode.Editor -> editorTheme().selection
            ExportFontMode.Custom -> when (customFontMode) {
                CustomFontMode.Theme -> FontThemeSetting.preset(customPreset).selection
                CustomFontMode.Custom -> customSelection
            }
        }

    /** True when any header or footer slot is the Text slot (its text field shows). */
    val usesTextSlot: Boolean get() = PdfSlot.Text in header.slots + footer.slots

    /** True when any header or footer slot is the Date slot (its Date row shows). */
    val usesDateSlot: Boolean get() = PdfSlot.Date in header.slots + footer.slots

    /** The options of an export now. */
    fun options(): ExportOptions = ExportOptions(
        includeSubpages = includeSubpages,
        includeProperties = includeProperties,
        inlineFormulaValues = formulaValues,
        includeLinkedPages = includeLinkedPages,
        paperSize = if (paper == ExportPaper.Letter) PaperSize.Letter else PaperSize.A4,
        header = header(),
        pdf = PdfExportSettings(
            fonts = fontSelection,
            onePage = paper == ExportPaper.OnePage,
            smartBreaks = smartBreaks,
            tableOfContents = if (contents) contentsDepth else null,
            header = header,
            footer = footer,
            headerOnFirstSheet = headerOnFirstPage,
            slotText = slotText.takeIf { it.isNotBlank() },
            date = slotDate,
            imageCaptions = imageCaptions,
            imagePercent = imagePercent,
            wrapText = wrapText,
        ),
    )

    /** The header option: null without a title, the page title by default, else the edited text. */
    fun header(): ExportHeader? = when {
        !titleShown -> null
        titleText.isBlank() || !titleEdited -> ExportHeader()
        else -> ExportHeader(titleText)
    }

    /** Starts the preview and the estimate. */
    fun start() {
        reloadPage()
        estimate()
    }

    // ---- Submenus ----

    /** Opens [target] over the current level (it slides in from the right). */
    fun open(target: ExportPanel) {
        if (panel == target) return
        panels = panels + target
    }

    /** Back to the level below (the submenu slides out to the right); false on the main options. */
    fun back(): Boolean {
        if (panels.size < 2) return false
        panels = panels.dropLast(1)
        return true
    }

    // ---- Options ----

    fun selectFormat(value: ExportFormat) {
        if (value == format) return
        format = value
        preferences?.format = value.extension
        // The submenus are PDF options: another format shows the main options.
        if (value != ExportFormat.Pdf) panels = listOf(ExportPanel.Main)
        estimate()
    }

    fun showTitle(value: Boolean) {
        titleShown = value
        preferences?.title = value
        estimate()
    }

    fun editTitle(value: String) {
        titleText = value
        estimate()
    }

    fun resetTitle() = editTitle(pageTitle)

    fun setProperties(value: Boolean) {
        includeProperties = value
        preferences?.properties = value
        estimate()
    }

    fun setSubpages(value: Boolean) {
        includeSubpages = value
        preferences?.subpages = value
        reloadPage()
        estimate()
    }

    fun setLinkedPages(value: Boolean) {
        includeLinkedPages = value
        preferences?.linkedPages = value
        estimate()
    }

    fun useFormulaValues(value: Boolean) {
        formulaValues = value
        preferences?.formulaValues = value
        reloadPage()
        estimate()
    }

    fun selectPaper(value: ExportPaper) {
        if (value == paper) return
        paper = value
        preferences?.paper = when (value) {
            ExportPaper.A4 -> "a4"
            ExportPaper.Letter -> "letter"
            ExportPaper.OnePage -> LONG
        }
        estimate()
    }

    /** Kept for callers that pick a paper size. */
    fun selectPaper(value: PaperSize) = selectPaper(if (value == PaperSize.Letter) ExportPaper.Letter else ExportPaper.A4)

    fun useSmartBreaks(value: Boolean) {
        smartBreaks = value
        preferences?.smartBreaks = value
        estimate()
    }

    fun showImageCaptions(value: Boolean) {
        imageCaptions = value
        preferences?.imageCaptions = value
        estimate()
    }

    /** The image size slider: [value] percent, kept within 25–200 (the preview follows once the slider rests). */
    fun changeImagePercent(value: Int) {
        val clamped = value.coerceIn(MIN_IMAGE_PERCENT, MAX_IMAGE_PERCENT)
        if (clamped == imagePercent) return
        imagePercent = clamped
        preferences?.imagePercent = clamped
        estimate()
    }

    fun useWrapText(value: Boolean) {
        wrapText = value
        preferences?.wrapText = value
        estimate()
    }

    fun showContents(value: Boolean) {
        contents = value
        preferences?.contents = if (value) contentsDepth.name else OFF
        estimate()
    }

    fun selectContentsDepth(value: TocDepth) {
        if (value == contentsDepth) return
        contentsDepth = value
        preferences?.contentsDepth = value.name
        if (contents) preferences?.contents = value.name
        estimate()
    }

    /** Sets the header's slot at [position] (0 start, 1 centre, 2 end). */
    fun setHeaderSlot(position: Int, slot: PdfSlot) {
        header = header.with(position, slot)
        preferences?.header = encode(header)
        estimate()
    }

    fun setFooterSlot(position: Int, slot: PdfSlot) {
        footer = footer.with(position, slot)
        preferences?.footer = encode(footer)
        estimate()
    }

    fun showHeaderOnFirstPage(value: Boolean) {
        headerOnFirstPage = value
        preferences?.headerOnFirstPage = value
        estimate()
    }

    fun editSlotText(value: String) {
        slotText = value
        preferences?.slotText = value
        estimate()
    }

    /** The Date slot shows [value]; null: the current date. */
    fun chooseSlotDate(value: CalendarDate?) {
        if (value == slotDate) return
        slotDate = value
        estimate()
    }

    /** The Font menu's choice; Custom opens the Custom font submenu. */
    fun selectFontMode(value: ExportFontMode) {
        fontMode = value
        preferences?.font = value.name.lowercase()
        if (value == ExportFontMode.Custom) open(ExportPanel.CustomFont)
        estimate()
    }

    fun selectCustomFontMode(value: CustomFontMode) {
        if (value == customFontMode) return
        customFontMode = value
        preferences?.customFontMode = value.name.lowercase()
        estimate()
    }

    fun selectCustomPreset(presetId: String) {
        customPreset = presetId
        preferences?.customPreset = presetId
        estimate()
    }

    fun changeCustomSelection(value: FontSelection) {
        if (value == customSelection) return
        customSelection = value
        preferences?.customSelection = FontThemeSetting.encode(FontThemeSetting(null, value))
        estimate()
    }

    /**
     * Exports with the current options and saves the file: closes on success, stays open when the save dialog was
     * cancelled, reports a failure with [onFailed].
     */
    fun export() {
        val fileSaver = saver ?: return
        if (exporting) return
        exporting = true
        scope.launch {
            try {
                if (source.exportAndSave(format, options(), fileSaver)) onExported()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                onFailed("Couldn’t export “${pageTitle.ifBlank { "Untitled" }}”")
            } finally {
                exporting = false
            }
        }
    }

    /** Rebuilds the preview's page when Subpages or Formulas changed; the old preview stays until the new one is in. */
    private fun reloadPage() {
        val key = includeSubpages to formulaValues
        if (key == loadedKey && page != null) return
        pageJob?.cancel()
        pageJob = scope.launch {
            try {
                val built = source.page(ExportOptions(includeSubpages = key.first, includeProperties = true, inlineFormulaValues = key.second))
                page = built
                pageFailed = false
                loadedKey = key
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                pageFailed = true
            }
        }
    }

    /**
     * Estimates the file's size with the current options, after they settled; a newer change cancels it. A PDF is laid
     * out for real: its sheets are the preview.
     */
    private fun estimate() {
        estimateJob?.cancel()
        sizeBytes = null
        val estimateFormat = format
        val options = options()
        estimateJob = scope.launch {
            delay(estimateDelayMillis)
            try {
                if (estimateFormat == ExportFormat.Pdf) {
                    val rendered = source.renderPdf(options)
                    if (rendered != null) {
                        rendering = rendered
                        sizeBytes = rendered.file.bytes.size.toLong()
                        sheets = rendered.sheets.size
                        return@launch
                    }
                }
                val file = source.export(estimateFormat, options)
                sizeBytes = file.bytes.size.toLong()
                if (estimateFormat == ExportFormat.Pdf) sheets = pdfSheetCount(file.bytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                sizeBytes = null
            }
        }
    }

    companion object {
        const val ESTIMATE_DELAY_MILLIS: Long = 300
        const val MIN_IMAGE_PERCENT = 25
        const val MAX_IMAGE_PERCENT = 200
        private const val OFF = "off"
        private const val LONG = "long"

        private fun formatOf(extension: String?): ExportFormat = ExportFormat.entries.firstOrNull { it.extension == extension } ?: ExportFormat.Pdf

        private fun paperOf(stored: String?): ExportPaper = when (stored) {
            "letter" -> ExportPaper.Letter
            LONG -> ExportPaper.OnePage
            else -> ExportPaper.A4
        }

        private fun depthOf(stored: String?): TocDepth = TocDepth.entries.firstOrNull { it.name == stored } ?: TocDepth.H2

        /** `start,center,end` slot names; null for anything else. */
        internal fun bandOf(stored: String?): PdfBand? {
            val slots = stored?.split(',')?.map { name -> PdfSlot.entries.firstOrNull { it.name == name } ?: return null } ?: return null
            if (slots.size != 3) return null
            return PdfBand(slots[0], slots[1], slots[2])
        }

        internal fun encode(band: PdfBand): String = band.slots.joinToString(",") { it.name }

        private fun PdfBand.with(position: Int, slot: PdfSlot): PdfBand = when (position) {
            0 -> copy(start = slot)
            1 -> copy(center = slot)
            else -> copy(end = slot)
        }
    }
}

/** "about 60 KB" (at least 1 KB), "about 1.2 MB". */
fun exportSizeText(bytes: Long): String = when {
    bytes < 1024L * 1024L -> "about ${maxOf(1L, (bytes + 512) / 1024)} KB"
    else -> {
        val tenths = (bytes * 10 + 512 * 1024) / (1024L * 1024L)
        "about ${tenths / 10}.${tenths % 10} MB"
    }
}

/** The sheets of a PDF: its `/Type /Page` objects (page objects are never in compressed streams in Hiki's writer). */
internal fun pdfSheetCount(bytes: ByteArray): Int {
    val text = bytes.decodeToString()
    return Regex("/Type\\s*/Page(?![a-zA-Z])").findAll(text).count().coerceAtLeast(1)
}
