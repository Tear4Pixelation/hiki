package io.hiki.core.export

import io.hiki.core.export.codec.ZipWriter
import io.hiki.core.files.FileId
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.ImageTarget
import io.hiki.core.markdown.MarkdownBlocks
import io.hiki.core.markdown.TableMarkdown
import io.hiki.core.model.PageId

/**
 * Markdown export (VISION.md "no lock-in"). Blocks are Markdown already, so a page is its blocks' own text: list items
 * one line apart, everything else a blank line apart, the title as `# Title`, and the properties as YAML front matter.
 * A database block becomes the GFM table its view shows.
 *
 * Page links (`hiki:page/…`) mean nothing outside Hiki: a link to a page in the same export becomes a relative link to
 * its file, any other one its label as plain text. A custom link's `"custom"` title is dropped (docs/links.md §1.3);
 * default links already carry the current title (the caller refreshed them, `PageLinkSyntax.refreshSnapshots`). With
 * subpages the export is a ZIP: `Page.md` and a folder `Page/` holding the subpages, recursively (sibling names made
 * unique with " (2)"); linked pages are files next to `Page.md`.
 */
internal object MarkdownExport {
    private val pageLink = Regex("""\[((?:\\.|[^\[\]\\])*)]\(hiki:page/([0-9a-fA-F-]{36})(?: "custom")?\)""")
    private val mention = Regex("""\[((?:\\.|[^\[\]\\])+)]\(hiki:user/[0-9a-fA-F-]{36}\)""")
    private val fileChip = Regex("""(?<!!)\[((?:\\.|[^\[\]\\])*)]\(hiki:file/[0-9a-fA-F]{32}\)""")

    fun export(input: ExportInput): ExportFile {
        val page = input.page
        // Uploaded images go into the archive as `files/<id>.<ext>` (docs/images.md "Export"); a page with any is a zip.
        val filePaths = ExportDocument.imageSources(page).mapNotNull { id ->
            input.images[id]?.let { id to "$FILES_FOLDER/${id.value}.${it.info.format.extension}" }
        }.toMap()
        val fileEntries = filePaths.map { (id, path) -> ZipWriter.Entry(path, input.images.getValue(id).bytes) }
        val alone = page.subpages.isEmpty() && page.linkedPages.isEmpty()
        if (alone && filePaths.isEmpty()) {
            val markdown = pageMarkdown(page, ExportDocument.headerTitle(input, page), linkTo = { null })
            return ExportFile(PageExport.fileName(page.displayTitle, "md"), ExportFormat.Markdown.mimeType, markdown.encodeToByteArray())
        }
        if (alone) {
            val ownPath = PageExport.fileName(page.displayTitle, "md")
            val markdown = pageMarkdown(page, ExportDocument.headerTitle(input, page), { null }) { id -> filePaths[id]?.let { relativePath(ownPath, it) } }
            val entries = listOf(ZipWriter.Entry(ownPath, markdown.encodeToByteArray())) + fileEntries
            return ExportFile(PageExport.fileName(page.displayTitle, "zip"), "application/zip", ZipWriter.write(entries))
        }
        val paths = HashMap<PageId, String>()
        fun assign(pages: List<ExportPage>, folder: String) {
            val stems = ExportDocument.siblingStems(pages)
            for (child in pages) {
                val stem = stems.getValue(child.id)
                paths[child.id] = "$folder$stem.md"
                assign(child.subpages, "$folder$stem/")
            }
        }
        // Linked pages (docs/export.md "Linked pages") sit next to the page, each once.
        assign(listOf(page) + page.linkedPages, "")
        val entries = page.allPages().map { exported ->
            val ownPath = paths.getValue(exported.id)
            val markdown = pageMarkdown(
                exported,
                ExportDocument.headerTitle(input, exported),
                { target -> paths[target]?.let { relativePath(ownPath, it) } },
            ) { id -> filePaths[id]?.let { relativePath(ownPath, it) } }
            ZipWriter.Entry(ownPath, markdown.encodeToByteArray())
        }
        return ExportFile(PageExport.fileName(page.displayTitle, "zip"), "application/zip", ZipWriter.write(entries + fileEntries))
    }

    /** The archive folder of exported image files. */
    private const val FILES_FOLDER = "files"

    /**
     * One page's Markdown, starting with [title] as `# title` (null: no title line). [linkTo] gives the relative path of
     * an exported page, null for any other page; [fileTo] the relative path of an exported image file, null to keep
     * the block's `hiki:file/` target.
     */
    fun pageMarkdown(
        page: ExportPage,
        title: String?,
        linkTo: (PageId) -> String?,
        fileTo: (FileId) -> String? = { null },
    ): String = buildString {
        if (page.properties.isNotEmpty()) {
            append("---\n")
            frontMatter(page.properties, 0)
            append("---\n\n")
        }
        // Blocks in quotes and callouts become blockquotes (MarkdownBlocks.join, docs/callouts.md §4).
        val body = MarkdownBlocks.join(
            page.blocks.map { block ->
                when (block) {
                    is ExportBlock.Text -> rewriteImage(rewriteLinks(block.markdown, linkTo), fileTo)
                    is ExportBlock.Database -> databaseMarkdown(block)
                }
            },
        )
        if (title != null) {
            append("# ").append(title)
            if (body.isNotEmpty()) append("\n\n")
        }
        append(body)
        append('\n')
    }

    private fun StringBuilder.frontMatter(properties: List<ExportProperty>, depth: Int) {
        for (property in properties) {
            append("  ".repeat(depth)).append(yamlString(property.name)).append(':')
            if (property.children.isNotEmpty()) {
                append('\n')
                frontMatter(property.children, depth + 1)
            } else {
                append(' ').append(yamlString(property.value)).append('\n')
            }
        }
    }

    /** A double-quoted YAML scalar (always quoted: values like `yes`, `1.0` or `#tag` keep their text). */
    private fun yamlString(text: String): String = buildString {
        append('"')
        for (character in text) {
            when {
                character == '"' -> append("\\\"")
                character == '\\' -> append("\\\\")
                character == '\n' -> append("\\n")
                character == '\t' -> append("\\t")
                character.code < 32 -> append("\\x").append(character.code.toString(16).padStart(2, '0'))
                else -> append(character)
            }
        }
        append('"')
    }

    private fun databaseMarkdown(block: ExportBlock.Database): String = buildString {
        if (block.title.isNotBlank()) append("**").append(block.title.trim()).append("**\n\n")
        val table = block.table
        if (table == null) append("*This database view could not be exported.*") else append(TableMarkdown.render(table))
    }

    /** Page links outside code (fenced blocks are left alone) rewritten with [linkTo]. */
    private fun rewriteLinks(text: String, linkTo: (PageId) -> String?): String {
        if (BlockSyntax.of(text).kind.isFenced) return text
        // An @mention exports as its plain label, "@Anna Novak" (docs/comments.md §6): no `hiki:` URL leaves the app.
        val withoutDates = if (text.contains("hiki:date/")) io.hiki.core.reminders.DateLinks.plain(text) else text
        val withoutMentions = if (withoutDates.contains("hiki:user/")) mention.replace(withoutDates) { match -> match.groupValues[1] } else withoutDates
        // A file chip exports as its name (docs/files.md §9): the file isn't included.
        val withoutFiles = if (withoutMentions.contains("hiki:file/")) fileChip.replace(withoutMentions) { match -> match.groupValues[1] } else withoutMentions
        if (!withoutFiles.contains("hiki:page/")) return withoutFiles
        return pageLink.replace(withoutFiles) { match ->
            val label = match.groupValues[1]
            val path = linkTo(PageId(match.groupValues[2].lowercase()))
            if (path != null) "[$label](${encodePath(path)})" else label
        }
    }

    /** An image block of an exported file points at the file in the archive instead of `hiki:file/…`. */
    private fun rewriteImage(text: String, fileTo: (FileId) -> String?): String {
        if (BlockSyntax.of(text).kind != BlockKind.Image) return text
        val target = ImageMarkdown.parse(text)?.target as? ImageTarget.File ?: return text
        val path = fileTo(target.id) ?: return text
        return ImageMarkdown.withTarget(text, ImageTarget.Other(path)) ?: text
    }

    /** [target] relative to the folder of [from] (both paths inside the archive). */
    fun relativePath(from: String, target: String): String {
        val fromFolders = from.split('/').dropLast(1)
        val targetParts = target.split('/')
        var common = 0
        while (common < fromFolders.size && common < targetParts.size - 1 && fromFolders[common] == targetParts[common]) common++
        return (List(fromFolders.size - common) { ".." } + targetParts.drop(common)).joinToString("/")
    }

    /** A path as a Markdown link destination: spaces and the characters Markdown would misread percent-encoded. */
    private fun encodePath(path: String): String = buildString {
        for (byte in path.encodeToByteArray()) {
            val code = byte.toInt() and 0xFF
            val character = code.toChar()
            if (code < 128 && (character.isLetterOrDigit() || character in "/._-~")) append(character)
            else append('%').append(code.toString(16).uppercase().padStart(2, '0'))
        }
    }
}
