package io.hiki.core.markdown

import io.hiki.core.files.FileId
import io.hiki.core.files.HikiFileUrl

/** One file chip in a block's text; [name] is the stored snapshot, unescaped, [raw] the whole `[…](hiki:file/…)`. */
data class FileLinkInfo(val fileId: FileId, val name: String, val raw: TextRange)

/** File chips `[name](hiki:file/<id>)` (docs/files.md §3), over [InlineParser]'s syntax. */
object FileLinkSyntax {
    fun write(fileId: FileId, name: String): String = "[${InlineParser.escapeLinkLabel(name)}](${HikiFileUrl.of(fileId)})"

    /** Every file chip in [text], in order (none in code or math). */
    fun linksIn(text: String): List<FileLinkInfo> {
        if (!text.contains(HikiFileUrl.PREFIX)) return emptyList()
        return InlineParser.parse(text).spans.mapNotNull { span ->
            val fileId = span.fileTarget ?: return@mapNotNull null
            FileLinkInfo(fileId, unescape(text.substring(span.content.start, span.content.end)), span.raw)
        }
    }

    /** [text] with the snapshots of files whose current name is known and differs brought up to date. */
    fun refreshSnapshots(text: String, nameOf: (FileId) -> String?): String {
        var refreshed = text
        for (link in linksIn(text).asReversed()) {
            val current = nameOf(link.fileId)?.takeIf { it.isNotEmpty() && it != link.name } ?: continue
            refreshed = refreshed.replaceRange(link.raw.start, link.raw.end, write(link.fileId, current))
        }
        return refreshed
    }

    private fun unescape(label: String): String = buildString {
        var index = 0
        while (index < label.length) {
            if (label[index] == '\\' && index + 1 < label.length) index++
            append(label[index])
            index++
        }
    }
}
