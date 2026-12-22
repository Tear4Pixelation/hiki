package io.hiki.core.export

import io.hiki.core.export.codec.PngWriter
import io.hiki.core.files.FileId
import io.hiki.core.markdown.ImageTarget
import io.hiki.core.model.PageId
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * HTML export: one self-contained file (inline CSS, no scripts, no external requests), readable in any browser and in
 * light or dark mode. Subpages follow the page as `<section>`s; links between exported pages are in-document anchors,
 * other page links their label as text. Rendered math is an embedded PNG (alt text: the LaTeX), unrendered math its
 * source in code style.
 */
internal object HtmlExport {
    fun export(input: ExportInput): ExportFile {
        val page = input.page
        val exported = page.allPages().map { it.id }.toSet()
        val html = buildString {
            append("<!DOCTYPE html>\n<html>\n<head>\n<meta charset=\"utf-8\">\n")
            append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
            append("<meta name=\"generator\" content=\"Hiki\">\n")
            append("<title>").append(escape(page.displayTitle)).append("</title>\n")
            append("<style>\n").append(STYLE).append("</style>\n</head>\n<body>\n")
            val writer = Writer(this, input.math, exported, input.images)
            page.allPages().forEachIndexed { index, current ->
                if (index > 0) append("<hr class=\"page-break\">\n")
                writer.page(current, ExportDocument.headerTitle(input, current))
            }
            append("</body>\n</html>\n")
        }
        return ExportFile(PageExport.fileName(page.displayTitle, "html"), "${ExportFormat.Html.mimeType}; charset=utf-8", html.encodeToByteArray())
    }

    private class Writer(
        out: StringBuilder,
        val math: Map<MathKey, MathImage>,
        val exported: Set<PageId>,
        val files: Map<FileId, ExportImage> = emptyMap(),
    ) : HtmlBlockWriter(out) {
        private val images = HashMap<MathKey, String>()

        fun page(page: ExportPage, title: String?) {
            out.append("<article id=\"").append(anchor(page.id)).append("\">\n")
            if (title != null) out.append("<h1 class=\"title\">").append(escape(title)).append("</h1>\n")
            if (page.properties.isNotEmpty()) {
                out.append("<dl class=\"properties\">\n")
                properties(page.properties)
                out.append("</dl>\n")
            }
            blocks(ExportDocument.nodes(page))
            out.append("</article>\n")
        }

        override fun linkTag(target: PageId): Pair<String, String>? =
            if (target in exported) "a" to " href=\"#${anchor(target)}\"" else null

        @OptIn(ExperimentalEncodingApi::class)
        override fun math(latex: String, display: Boolean) {
            val key = MathKey(latex, display)
            val image = math[key]
            if (image == null) {
                out.append("<code class=\"math\">").append(escape(if (display) latex else "$$latex$")).append("</code>")
                return
            }
            val source = images.getOrPut(key) { "data:image/png;base64," + Base64.encode(PngWriter.encode(image.image)) }
            out.append("<img class=\"math\" alt=\"").append(escape(latex)).append("\" src=\"").append(source).append("\" style=\"width:")
                .append(points(image.widthPt)).append(";height:").append(points(image.heightPt))
            if (!display) out.append(";vertical-align:").append(points(-image.depthPt))
            out.append("\">")
        }

        private fun points(value: Float): String = "${(value * 100).toInt() / 100.0}pt"

        /**
         * An image block: an uploaded file as an `<img>` with a `data:` URI of the original (an SVG too: inside `<img>`
         * it never runs a script, docs/images.md §9); an external image as a link (never loaded); anything else, or a
         * file the caller couldn't resolve, as a note with the alt text.
         */
        @OptIn(ExperimentalEncodingApi::class)
        override fun image(node: DocNode.Image) {
            val image = node.image
            val label = image.alt.ifBlank { image.title ?: "" }
            when (val target = image.target) {
                is ImageTarget.File -> {
                    val file = files[target.id]
                    if (file == null) {
                        out.append("<p class=\"note\">Image not available").append(if (label.isBlank()) "" else ": " + escape(label)).append("</p>\n")
                        return
                    }
                    out.append("<figure class=\"image\"><img alt=\"").append(escape(image.alt)).append('"')
                    image.title?.let { out.append(" title=\"").append(escape(it)).append('"') }
                    // The block's height sets the size; with the ratio known the width goes too, and the stylesheet's
                    // `max-width:100%; height:auto` scales a too-wide image down to the page, ratio kept.
                    image.height?.let { height ->
                        val info = file.info
                        if (info.width > 0 && info.height > 0) {
                            out.append(" width=\"").append(height.toLong() * info.width / info.height).append('"')
                        }
                        out.append(" height=\"").append(height).append('"')
                    }
                    out.append(" src=\"data:").append(file.info.format.mimeType).append(";base64,").append(Base64.encode(file.bytes)).append("\"></figure>\n")
                }
                is ImageTarget.External -> {
                    out.append("<p class=\"image-link\"><a href=\"").append(escape(target.url)).append("\">")
                        .append(escape(label.ifBlank { target.url })).append("</a></p>\n")
                }
                is ImageTarget.Other -> out.append("<p class=\"note\">Image not available").append(if (label.isBlank()) "" else ": " + escape(label)).append("</p>\n")
            }
        }
    }

    private fun anchor(pageId: PageId): String = "page-${pageId.value}"

    fun escape(text: String): String = HtmlBlockWriter.escape(text)

    private val STYLE = """
        :root { color-scheme: light dark; --text: #1c1b1f; --muted: #5f5d66; --line: #d9d6df; --surface: #f4f2f7; --accent: #4f4ab0; }
        @media (prefers-color-scheme: dark) { :root { --text: #e6e1e9; --muted: #a9a5b1; --line: #3d3a44; --surface: #24222a; --accent: #c3c0ff; } }
        body { margin: 0 auto; max-width: 760px; padding: 48px 24px; font: 16px/1.6 Inter, system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; color: var(--text); background: Canvas; }
        h1.title { font-size: 2.25em; line-height: 1.2; font-weight: 600; margin: 0 0 16px; }
        h2 { font-size: 1.6em; font-weight: 600; margin: 1.4em 0 .4em; } h3 { font-size: 1.3em; font-weight: 600; margin: 1.2em 0 .3em; } h4 { font-size: 1.1em; font-weight: 600; margin: 1em 0 .2em; }
        p { margin: .5em 0; } a { color: var(--accent); }
        dl.properties { display: grid; grid-template-columns: max-content 1fr; gap: 4px 24px; margin: 0 0 24px; font-size: .93em; }
        dl.properties dt { color: var(--muted); } dl.properties dd { margin: 0; } dl.properties dl { display: grid; grid-template-columns: max-content 1fr; gap: 2px 16px; margin: 0; }
        ul, ol { margin: .3em 0; padding-left: 1.6em; } ul.tasks { list-style: none; padding-left: 1.6em; } li.task > input { margin: 0 .5em 0 -1.4em; }
        blockquote { margin: .6em 0; padding: 2px 16px; border-left: 3px solid var(--text); }
        .callout { --callout: #0969da; margin: .8em 0; padding: 8px 16px; border-left: 4px solid var(--callout); border-radius: 4px; background: color-mix(in srgb, var(--callout) 8%, transparent); }
        .callout-title { font-weight: 600; color: var(--callout); } summary.callout-title { cursor: pointer; }
        .callout-tip { --callout: #1a7f37; } .callout-important { --callout: #8250df; } .callout-warning { --callout: #9a6700; } .callout-caution { --callout: #cf222e; }
        code { font-family: "JetBrains Mono", ui-monospace, Menlo, Consolas, monospace; font-size: .88em; background: var(--surface); padding: .1em .3em; border-radius: 4px; }
        pre { background: var(--surface); padding: 12px 16px; border-radius: 12px; overflow-x: auto; } pre code { background: none; padding: 0; font-size: .85em; }
        hr { border: none; border-top: 1px solid var(--line); margin: 1.5em 0; } hr.page-break { margin: 4em 0; border-top-width: 2px; }
        div.table { overflow-x: auto; margin: .8em 0; } table { border-collapse: collapse; font-size: .93em; }
        th, td { border: 1px solid var(--line); padding: 6px 10px; vertical-align: top; text-align: left; } th { background: var(--surface); font-weight: 600; }
        td ul, td ol, th ul, th ol { margin: 0; }
        figure.database { margin: 1em 0; } figure.database figcaption { font-weight: 600; margin-bottom: 4px; } p.note { color: var(--muted); font-style: italic; }
        .math-block { text-align: center; margin: .8em 0; } img.math { display: inline-block; }
        figure.image { margin: 1em 0; } figure.image img { max-width: 100%; height: auto; }
        @media (prefers-color-scheme: dark) { img.math { filter: invert(1); } }
        @media print { body { max-width: none; padding: 0; } hr.page-break { break-after: page; border: none; margin: 0; } }
    """.trimIndent() + "\n"
}
