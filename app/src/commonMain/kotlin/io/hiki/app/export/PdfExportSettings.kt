package io.hiki.app.export

import io.hiki.app.fonts.FontSelection
import io.hiki.app.properties.CalendarDate
import io.hiki.core.export.PdfBand
import io.hiki.core.export.PdfOptions
import io.hiki.core.export.PdfOrganization
import io.hiki.core.export.PdfSlot
import io.hiki.core.export.TocDepth

/**
 * The PDF choices of the Export dialog (docs/export.md "PDF options"), resolved to what the export needs: [fonts] null is
 * the default set (Inter and JetBrains Mono), else a font theme's selection; [slotText] is a Text slot's custom text (null:
 * empty); [date] is a Date slot's chosen date (null: the current date). The organization is filled in by [PageExporter].
 */
data class PdfExportSettings(
    val fonts: FontSelection? = null,
    val onePage: Boolean = false,
    val smartBreaks: Boolean = true,
    val tableOfContents: TocDepth? = null,
    val header: PdfBand = PdfBand(),
    val footer: PdfBand = PdfBand(center = PdfSlot.PageNumber),
    val headerOnFirstSheet: Boolean = true,
    val slotText: String? = null,
    val date: CalendarDate? = null,
    val imageCaptions: Boolean = true,
    /** Images' size in percent of the size in Hiki (100: as in Hiki; [PdfOptions.imageScale]). */
    val imagePercent: Int = 100,
    val wrapText: Boolean = false,
) {
    /** The core's options with the Date slot's [date] (formatted) and the [organization] (null: none, a guest). */
    fun options(date: String, organization: PdfOrganization?): PdfOptions = PdfOptions(
        smartBreaks = smartBreaks,
        onePage = onePage,
        tableOfContents = tableOfContents,
        header = header,
        footer = footer,
        headerOnFirstSheet = headerOnFirstSheet,
        text = slotText.orEmpty(),
        date = date,
        organization = organization,
        imageCaptions = imageCaptions,
        imageScale = imagePercent / 100f,
        wrapText = wrapText,
    )
}

/** The server a PDF's Organization slot shows: its name and icon (PNG bytes, null: initials). Members only, never guests. */
class ExportOrganization(val name: String, val iconPng: ByteArray?)
