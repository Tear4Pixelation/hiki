package io.hiki.core.export

import io.hiki.core.files.FileId
import io.hiki.core.markdown.CodeHighlighting
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.markdown.ImageTarget
import io.hiki.core.model.PageId
import io.hiki.core.publish.PublishBundle
import io.hiki.core.publish.PublishBundles
import io.hiki.core.publish.SiteHead
import io.hiki.core.publish.SiteScript
import io.hiki.core.publish.SiteSlugs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The published site's generator (docs/publish.md §2–§4): a [PublishBundle] → one static HTML file per page plus the
 * search index. Pure and platform-free: the native server runs it once per version at publish time and stores the
 * result; serving is then a file lookup.
 *
 * What the files hold, and why (the crawlability checklist, §3):
 * - **The whole page is in the HTML**: title, text, tables, images, MathML, highlighted code and the navigation; no
 *   script is needed to read it ([SiteScript] only adds the instant search and Copy buttons).
 * - **Real links**: links between published pages are `<a href>` with paths relative to the page (`installation`,
 *   `./` for the root), so one stored file serves the live address and `/v/<label>/` alike and survives a slug change
 *   of the site. Links to pages outside the site are `<span class="unpublished">` without `href`: no id, no address.
 * - **One `<h1>`** (the title), block headings h2–h4, `<header>`, `<nav>`, `<main><article>`, `<footer>`.
 * - What depends on how and when a file is served (canonical link, robots, `og:url`, absolute image URLs, JSON-LD, the
 *   stylesheet, the version switcher) is left to the server through two markers ([SiteHead.HEAD_MARKER],
 *   [SiteHead.VERSIONS_MARKER]), so a stored file never goes stale.
 */
object SiteExport {
    /** An uploaded image as served with the version: [path] relative to the site (`_f/<hash>.png`). */
    data class SiteImage(
        val path: String,
        val width: Int,
        val height: Int,
        val mimeType: String,
        /** Smaller copies for `srcset`: path and width. */
        val variants: List<Pair<String, Int>> = emptyList(),
    )

    /** A formula's fallback image as served with the version. */
    data class SiteMathImage(val path: String, val widthPt: Float, val heightPt: Float, val depthPt: Float = 0f)

    class Input(
        val bundle: PublishBundle,
        /** Every page's slug ([io.hiki.core.publish.SiteSlugs.assign]); the root's is `""`. */
        val pageSlugs: Map<String, String>,
        val versionLabel: String,
        val images: Map<FileId, SiteImage> = emptyMap(),
        val mathImages: Map<MathKey, SiteMathImage> = emptyMap(),
        /**
         * LaTeX → `<math>…</math>` with the source in an `x-tex` annotation, or null when it can't be expressed (then
         * [mathImages] or the source as code). The server passes its MathML converter (the vendored parser is
         * server-only, so the app never bundles it).
         */
        val mathMl: (latex: String, display: Boolean) -> String? = { _, _ -> null },
    )

    /** A generated file: [path] relative to the version (`index.html`, `installation.html`, `search-index.json`). */
    class SiteFile(val path: String, val contentType: String, val bytes: ByteArray)

    /** What the server needs to know about a generated page (sitemap, head, redirects, lastmod). */
    data class SitePage(
        val pageId: String,
        val slug: String,
        val title: String,
        val parentId: String?,
        val description: String?,
        /** The generated file's path. */
        val file: String,
        /** The page's own content (title, properties, body), whose hash says whether the page changed. */
        val contentKey: String,
        /** The first image's path (for `og:image`), relative to the site. */
        val firstImage: String?,
        val hasMath: Boolean,
    )

    class Output(val files: List<SiteFile>, val pages: List<SitePage>)

    const val HTML_TYPE: String = "text/html; charset=utf-8"
    const val JSON_TYPE: String = "application/json; charset=utf-8"

    /** One page of the search index: slug, title, text. */
    @Serializable
    data class SearchEntry(val s: String, val t: String, val x: String)

    /** The most text per page the search index keeps. */
    const val SEARCH_TEXT_LIMIT: Int = 20_000

    private val json = Json { encodeDefaults = true }

    fun generate(input: Input): Output {
        val bundle = input.bundle
        val tree = PublishBundles.treeOf(bundle.pages, bundle.rootPageId, bundle.siteName)
        val bundlePages = bundle.pages.associateBy { it.id }
        val slugs = HashMap(input.pageSlugs)
        slugs[tree.id.value] = ""
        val published = slugs.keys
        val siteFiles = ArrayList<SiteFile>()
        val sitePages = ArrayList<SitePage>()
        val searchEntries = ArrayList<SearchEntry>()
        val parents = HashMap<String, String>()
        tree.allPages().forEach { page -> page.subpages.forEach { parents[it.id.value] = page.id.value } }
        for (page in tree.allPages()) {
            val pageId = page.id.value
            val slug = slugs[pageId] ?: continue
            val isRoot = pageId == tree.id.value
            val nodes = ExportDocument.nodes(page)
            val prefix = SiteSlugs.relativePrefix(slug)
            val writer = SiteWriter(StringBuilder(), slugs, published, input.images, input.mathImages, bundle.asOf, input.mathMl, prefix)
            val article = StringBuilder()
            writer.article(page, nodes, isRoot && bundle.rootPageId == null, tree)
            article.append(writer.result())
            val description = bundlePages[pageId]?.description?.trim()?.takeIf { it.isNotEmpty() }?.let { cut(it) }
                ?: firstParagraph(nodes)?.let { cut(it) }
            val title = if (isRoot) bundle.siteName.ifBlank { page.displayTitle } else page.displayTitle
            val html = document(
                bundle = bundle,
                tree = tree,
                page = page,
                slugs = slugs,
                title = if (isRoot) title else "${page.displayTitle} · ${bundle.siteName.ifBlank { tree.displayTitle }}",
                ogTitle = title,
                description = description,
                hasImage = writer.firstImage != null,
                breadcrumbs = breadcrumbs(pageId, parents, tree, slugs, prefix),
                article = article.toString(),
                versionLabel = input.versionLabel,
                prefix = prefix,
            )
            val file = if (isRoot) "index.html" else "$slug.html"
            siteFiles += SiteFile(file, HTML_TYPE, html.encodeToByteArray())
            sitePages += SitePage(
                pageId = pageId,
                slug = slug,
                title = title,
                parentId = parents[pageId],
                description = description,
                file = file,
                contentKey = page.displayTitle + "\u0000" + article,
                firstImage = writer.firstImage,
                hasMath = writer.hasMath,
            )
            searchEntries += SearchEntry(slug, title, plainText(page, nodes).take(SEARCH_TEXT_LIMIT))
        }
        siteFiles += SiteFile("search-index.json", JSON_TYPE, json.encodeToString(searchEntries).encodeToByteArray())
        return Output(siteFiles, sitePages)
    }

    private fun document(
        bundle: PublishBundle,
        tree: ExportPage,
        page: ExportPage,
        slugs: Map<String, String>,
        title: String,
        ogTitle: String,
        description: String?,
        hasImage: Boolean,
        breadcrumbs: List<Pair<String, String>>,
        article: String,
        versionLabel: String,
        prefix: String,
    ): String = buildString {
        val escape = HtmlBlockWriter::escape
        append("<!DOCTYPE html>\n<html lang=\"").append(escape(bundle.language.ifBlank { "en" })).append("\">\n<head>\n")
        append("<meta charset=\"utf-8\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
        append("<title>").append(escape(title)).append("</title>\n")
        if (description != null) append("<meta name=\"description\" content=\"").append(escape(description)).append("\">\n")
        append("<meta name=\"generator\" content=\"Hiki\">\n")
        append("<meta property=\"og:title\" content=\"").append(escape(ogTitle)).append("\">\n")
        if (description != null) append("<meta property=\"og:description\" content=\"").append(escape(description)).append("\">\n")
        append("<meta property=\"og:type\" content=\"article\">\n")
        append("<meta property=\"og:site_name\" content=\"").append(escape(bundle.siteName.ifBlank { tree.displayTitle })).append("\">\n")
        append("<meta name=\"twitter:card\" content=\"").append(if (hasImage) "summary_large_image" else "summary").append("\">\n")
        append(SiteHead.HEAD_MARKER).append('\n')
        append("</head>\n<body>\n")
        append("<a class=\"skip-link\" href=\"#content\">Skip to content</a>\n")
        append("<header class=\"site-header\">\n")
        append("<a class=\"site-name\" href=\"").append(escape(href("", prefix))).append("\">").append(escape(bundle.siteName.ifBlank { tree.displayTitle })).append("</a>\n")
        append("<form class=\"site-search\" action=\"").append(escape(prefix)).append("search\" method=\"get\" role=\"search\">")
        append("<input type=\"search\" name=\"q\" aria-label=\"Search this site\" placeholder=\"Search\" autocomplete=\"off\">")
        append("<button type=\"submit\">Search</button></form>\n")
        append("<span class=\"site-version\">").append(escape(versionLabel)).append("</span>")
        append(SiteHead.VERSIONS_MARKER).append('\n')
        append("</header>\n<div class=\"site-layout\">\n")
        append("<nav class=\"site-tree\" aria-label=\"Pages\">\n")
        tree(this, tree, page.id.value, slugs, isRoot = true, prefix = prefix)
        append("</nav>\n")
        append("<main id=\"content\">\n<article>\n")
        if (breadcrumbs.isNotEmpty()) {
            append("<nav class=\"breadcrumbs\" aria-label=\"Breadcrumbs\"><ol>")
            for ((href, label) in breadcrumbs) {
                append("<li><a href=\"").append(escape(href)).append("\">").append(escape(label)).append("</a></li>")
            }
            append("<li aria-current=\"page\">").append(escape(page.displayTitle)).append("</li></ol></nav>\n")
        }
        append(article)
        append("</article>\n</main>\n</div>\n")
        append("<footer class=\"site-footer\"><p>Published with Hiki</p></footer>\n")
        append("<script>").append(SiteScript.SOURCE).append("</script>\n")
        append("</body>\n</html>\n")
    }

    private fun tree(out: StringBuilder, page: ExportPage, currentId: String, slugs: Map<String, String>, isRoot: Boolean, prefix: String) {
        if (isRoot) {
            out.append("<ul>")
            out.append("<li>")
            link(out, page, currentId, slugs, prefix)
            if (page.subpages.isNotEmpty()) {
                out.append("<ul>")
                page.subpages.forEach { tree(out, it, currentId, slugs, isRoot = false, prefix = prefix) }
                out.append("</ul>")
            }
            out.append("</li></ul>\n")
            return
        }
        out.append("<li>")
        link(out, page, currentId, slugs, prefix)
        if (page.subpages.isNotEmpty()) {
            out.append("<ul>")
            page.subpages.forEach { tree(out, it, currentId, slugs, isRoot = false, prefix = prefix) }
            out.append("</ul>")
        }
        out.append("</li>")
    }

    private fun link(out: StringBuilder, page: ExportPage, currentId: String, slugs: Map<String, String>, prefix: String) {
        val slug = slugs[page.id.value] ?: return
        out.append("<a href=\"").append(HtmlBlockWriter.escape(href(slug, prefix))).append('"')
        if (page.id.value == currentId) out.append(" aria-current=\"page\"")
        out.append('>').append(HtmlBlockWriter.escape(page.displayTitle)).append("</a>")
    }

    /**
     * A page's address relative to a page of the site at depth [prefix] ([SiteSlugs.relativePrefix]; the root is `./`
     * from a top-level page, `../` from a nested one).
     */
    fun href(slug: String, prefix: String = ""): String = if (slug.isEmpty()) prefix.ifEmpty { "./" } else prefix + slug

    private fun breadcrumbs(pageId: String, parents: Map<String, String>, tree: ExportPage, slugs: Map<String, String>, prefix: String): List<Pair<String, String>> {
        if (pageId == tree.id.value) return emptyList()
        val titles = tree.allPages().associate { it.id.value to it.displayTitle }
        val chain = ArrayList<Pair<String, String>>()
        var current = parents[pageId]
        while (current != null) {
            val slug = slugs[current] ?: break
            chain.add(0, href(slug, prefix) to (titles[current] ?: ""))
            current = parents[current]
        }
        return chain
    }

    /** The first paragraph's text, for the meta description. */
    private fun firstParagraph(nodes: List<DocNode>): String? {
        for (node in nodes) {
            val runs = when (node) {
                is DocNode.Paragraph -> node.runs
                is DocNode.Container -> return firstParagraph(node.children)
                else -> continue
            }
            val text = runs.joinToString("") { it.math ?: it.text }.replace('\n', ' ').trim()
            if (text.isNotEmpty()) return text
        }
        return null
    }

    /** [text] cut at a word boundary before 160 characters, with "…" when cut. */
    fun cut(text: String, limit: Int = 160): String {
        val single = text.replace(Regex("\\s+"), " ").trim()
        if (single.length < limit) return single
        val room = single.take(limit - 1)
        val boundary = room.lastIndexOf(' ').takeIf { it > limit / 2 } ?: room.length
        return room.take(boundary).trimEnd(',', ';', ':', '.', ' ') + "…"
    }

    /** The page's text as a reader sees it (title, properties, blocks), for the search index. */
    private fun plainText(page: ExportPage, nodes: List<DocNode>): String = buildString {
        for (property in page.properties) append(property.name).append(' ').append(property.value).append('\n')
        fun runs(runs: List<InlineRun>) = runs.forEach { append(it.math ?: it.text) }
        fun table(table: TableNode?) = table?.rows?.forEach { row ->
            row.forEach { cell -> cell.lines.forEach { runs(it.runs); append(' ') } }
            append('\n')
        }
        fun visit(nodes: List<DocNode>) {
            for (node in nodes) {
                when (node) {
                    is DocNode.Heading -> runs(node.runs)
                    is DocNode.Paragraph -> runs(node.runs)
                    is DocNode.ListItem -> runs(node.runs)
                    is DocNode.Container -> {
                        node.callout?.let { runs(it.title); append('\n') }
                        visit(node.children)
                    }
                    is DocNode.Code -> append(node.text)
                    is DocNode.Math -> append(node.latex)
                    DocNode.Divider -> Unit
                    is DocNode.TableBlock -> table(node.table)
                    is DocNode.Database -> {
                        append(node.title).append('\n')
                        table(node.table)
                    }
                    is DocNode.Image -> append(node.image.alt)
                }
                append('\n')
            }
        }
        visit(nodes)
    }.replace(Regex("\n{2,}"), "\n").trim()

    /** Writes one page's `<h1>`, properties and blocks for the site. */
    private class SiteWriter(
        out: StringBuilder,
        val slugs: Map<String, String>,
        val published: Set<String>,
        val images: Map<FileId, SiteImage>,
        val mathImages: Map<MathKey, SiteMathImage>,
        val asOf: Long,
        val mathMl: (String, Boolean) -> String?,
        /** [SiteSlugs.relativePrefix] of the page written: site-relative paths start with it. */
        val prefix: String,
    ) : HtmlBlockWriter(out) {
        var firstImage: String? = null
        var hasMath: Boolean = false
        private var imageCount = 0

        fun result(): String = out.toString()

        fun article(page: ExportPage, nodes: List<DocNode>, syntheticRoot: Boolean, tree: ExportPage) {
            out.append("<h1>").append(escape(page.displayTitle)).append("</h1>\n")
            if (page.properties.isNotEmpty()) {
                out.append("<dl class=\"properties\">\n")
                properties(page.properties)
                out.append("</dl>\n")
            }
            blocks(nodes)
            if (syntheticRoot) {
                out.append("<ul class=\"site-index\">")
                for (child in tree.subpages) {
                    val slug = slugs[child.id.value] ?: continue
                    out.append("<li><a href=\"").append(escape(href(slug, prefix))).append("\">").append(escape(child.displayTitle)).append("</a></li>")
                }
                out.append("</ul>\n")
            }
        }

        override fun linkTag(target: PageId): Pair<String, String> {
            val slug = slugs[target.value]
            return if (slug != null && target.value in published) {
                "a" to " href=\"${escape(href(slug, prefix))}\""
            } else {
                // Not a link: the label only, marked "Not published" by the stylesheet (no id, no address).
                "span" to " class=\"unpublished\" tabindex=\"0\" data-tip=\"Not published\" aria-description=\"Not published\""
            }
        }

        override fun alignment(alignment: ColumnAlignment): String = when (alignment) {
            ColumnAlignment.Center -> " class=\"align-center\""
            ColumnAlignment.End -> " class=\"align-end\""
            ColumnAlignment.Start -> ""
        }

        override fun math(latex: String, display: Boolean) {
            hasMath = true
            val markup = mathMl(latex, display)
            if (markup != null) {
                out.append(markup)
                return
            }
            val image = mathImages[MathKey(latex, display)]
            if (image == null || image.path.isEmpty()) {
                out.append("<code class=\"math\">").append(escape(if (display) latex else "$$latex$")).append("</code>")
                return
            }
            val width = (image.widthPt * 4 / 3).toInt().coerceAtLeast(1)
            val height = (image.heightPt * 4 / 3).toInt().coerceAtLeast(1)
            out.append("<img class=\"math").append(if (display) " math-display" else "").append("\" src=\"").append(escape(prefix + image.path))
                .append("\" alt=\"").append(escape(latex)).append("\" width=\"").append(width).append("\" height=\"").append(height)
                .append("\" decoding=\"async\"><span class=\"visually-hidden\">").append(escape(latex)).append("</span>")
        }

        override fun code(node: DocNode.Code) {
            out.append("<pre><code")
            if (node.language.isNotEmpty()) out.append(" class=\"language-").append(escape(node.language)).append('"')
            out.append('>')
            val tokens = CodeHighlighting.tokens(node.language, node.text)
            var position = 0
            for (token in tokens) {
                if (token.start < position || token.end > node.text.length) continue
                out.append(escape(node.text.substring(position, token.start)))
                out.append("<span class=\"tok-").append(token.kind.name.lowercase()).append("\">")
                    .append(escape(node.text.substring(token.start, token.end))).append("</span>")
                position = token.end
            }
            out.append(escape(node.text.substring(position)))
            out.append("</code></pre>\n")
        }

        override fun database(node: DocNode.Database) {
            out.append("<figure class=\"database\">")
            val table = node.table
            if (node.title.isNotBlank()) out.append("<figcaption>").append(escape(node.title.trim())).append("</figcaption>")
            val rows = (table?.rows?.size ?: 1) - 1
            val date = isoDate(asOf)
            out.append("<p class=\"as-of\">As of <time datetime=\"").append(date).append("\">").append(date).append("</time> · ")
                .append(rows).append(if (rows == 1) " row" else " rows").append("</p>")
            if (table == null) out.append("<p class=\"note\">This database view could not be shown.</p>") else table(table, node.rowPageIds)
            out.append("</figure>\n")
        }

        override fun image(node: DocNode.Image) {
            val image = node.image
            val label = image.alt.ifBlank { image.title ?: "" }
            when (val target = image.target) {
                is ImageTarget.File -> {
                    val file = images[target.id]
                    if (file == null) {
                        out.append("<p class=\"note\">Image not available").append(if (label.isBlank()) "" else ": " + escape(label)).append("</p>\n")
                        return
                    }
                    if (firstImage == null) firstImage = file.variants.firstOrNull { it.second >= 1200 }?.first ?: file.path
                    val shownHeight = image.height ?: file.height
                    val shownWidth = if (file.height > 0) (shownHeight.toLong() * file.width / file.height).toInt() else file.width
                    out.append("<figure class=\"image\"><img src=\"").append(escape(prefix + file.path)).append("\" alt=\"").append(escape(image.alt)).append('"')
                    image.title?.let { out.append(" title=\"").append(escape(it)).append('"') }
                    out.append(" width=\"").append(shownWidth).append("\" height=\"").append(shownHeight).append('"')
                    if (file.variants.isNotEmpty()) {
                        out.append(" srcset=\"")
                        (file.variants + (file.path to file.width)).sortedBy { it.second }.forEachIndexed { index, (path, width) ->
                            if (index > 0) out.append(", ")
                            out.append(escape(prefix + path)).append(' ').append(width).append('w')
                        }
                        out.append("\" sizes=\"(max-width: 880px) 100vw, 800px\"")
                    }
                    if (imageCount > 0) out.append(" loading=\"lazy\"")
                    out.append(" decoding=\"async\">")
                    if (image.alt.isNotBlank()) out.append("<figcaption>").append(escape(image.alt)).append("</figcaption>")
                    out.append("</figure>\n")
                    imageCount++
                }
                is ImageTarget.External -> {
                    out.append("<p class=\"image-link\"><a href=\"").append(escape(target.url)).append("\" rel=\"noopener nofollow\">")
                        .append(escape(label.ifBlank { target.url })).append("</a></p>\n")
                }
                is ImageTarget.Other -> out.append("<p class=\"note\">Image not available").append(if (label.isBlank()) "" else ": " + escape(label)).append("</p>\n")
            }
        }
    }

    /** `yyyy-mm-dd` (UTC) of epoch milliseconds. */
    fun isoDate(epochMillis: Long): String {
        val days = CalendarMath.floorDiv(epochMillis, 86_400_000L)
        // Civil from days (Howard Hinnant's algorithm).
        val shifted = days + 719_468
        val era = CalendarMath.floorDiv(shifted, 146_097L)
        val dayOfEra = shifted - era * 146_097
        val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val monthIndex = (5 * dayOfYear + 2) / 153
        val day = dayOfYear - (153 * monthIndex + 2) / 5 + 1
        val month = if (monthIndex < 10) monthIndex + 3 else monthIndex - 9
        val year = yearOfEra + era * 400 + if (month <= 2) 1 else 0
        return "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
    }

}

private object CalendarMath {
    fun floorDiv(dividend: Long, divisor: Long): Long {
        val quotient = dividend / divisor
        return if ((dividend % divisor != 0L) && ((dividend xor divisor) < 0)) quotient - 1 else quotient
    }
}
