package io.hiki.core.export

/**
 * The page export entry points (docs/export.md). Typical use (the app's Export menu):
 * ```
 * val page = exportPageBuilder.build(pageId, includeSubpages = true)       // the app resolves store data
 * val math = PageExport.mathSources(page).associateWith { renderLatex(it) } // optional; missing = LaTeX source
 * val file = PageExport.export(ExportInput(page, math), ExportFormat.Pdf, fonts)
 * fileSaver.save(file.name, file.mimeType, file.bytes)
 * ```
 */
object PageExport {
    /**
     * Exports [input] as [format]:
     * - Markdown: one `.md` file; with subpages a `.zip` of `.md` files, each subpage in a folder named after its parent,
     *   links between exported pages rewritten to relative paths.
     * - HTML: one self-contained `.html` file (inline CSS, math as embedded PNG), subpages as sections after the page.
     * - PDF: one `.pdf` file; each subpage starts on a new page. [fonts] is required for PDF.
     *
     * The page comes first and complete, then its subpages depth first, then its linked pages ([ExportPage.allPages]).
     */
    fun export(input: ExportInput, format: ExportFormat, fonts: PdfFonts? = null): ExportFile = when (format) {
        ExportFormat.Markdown -> MarkdownExport.export(input)
        ExportFormat.Html -> HtmlExport.export(input)
        ExportFormat.Pdf -> PdfExport.export(input, requireNotNull(fonts) { "a PDF export needs fonts" })
    }

    /** A PDF export with its sheets as a display list (the Export dialog's preview). */
    fun renderPdf(input: ExportInput, fonts: PdfFonts): PdfRendering = PdfExport.render(input, fonts)

    /** Every formula on [page] and its subpages (inline `$…$`, `$$` blocks, and both inside table cells). */
    fun mathSources(page: ExportPage): Set<MathKey> = ExportDocument.mathSources(page)

    /** Every uploaded image on [page] and its subpages: the ids to resolve into [ExportInput.images] (docs/images.md). */
    fun imageSources(page: ExportPage): Set<io.hiki.core.files.FileId> = ExportDocument.imageSources(page)

    /** A file name for [title]: characters no file system accepts are replaced, length capped, never empty. */
    fun fileName(title: String, extension: String): String = "${ExportDocument.safeFileStem(title)}.$extension"
}
