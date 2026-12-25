package io.hiki.app.editor.find

import io.hiki.app.editor.ChipContent
import io.hiki.app.editor.ChipPart
import io.hiki.app.editor.EditorLinkKind
import io.hiki.app.editor.EditorLinks
import io.hiki.app.editor.PageEditorState
import io.hiki.app.embeds.PageEmbeds
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedResolution
import io.hiki.core.find.FindContext
import io.hiki.core.find.FindEmbeddedBlocks
import io.hiki.core.find.FindWebLink
import io.hiki.core.markdown.TextRange

/**
 * The [FindContext] of an open page: what the editor shows that core can't compute (docs/ui-find-replace.md §3):
 * page titles, formula chips' values (only those evaluated, the others can't be found), web links read as their text
 * ([EditorLinks]), and the blocks the page's embeds show ([PageEmbeds], editable where the user may edit the source).
 */
object PageFindContext {
    /**
     * [embeds] null: the editor's own [PageEditorState.embeds], read at each search, so embeds attached after the bar
     * was made are searched too (and their sources once they resolve: the page editor refreshes then).
     */
    fun of(editor: PageEditorState, embeds: PageEmbeds? = null): FindContext = FindContext(
        pageTitle = editor::titleOf,
        formulaLabel = { code -> editor.formulaValues[code]?.let { result -> formulaLabel(code, result) } },
        fileLabel = { fileId, storedLabel -> editor.files?.nameOf(fileId, storedLabel) ?: storedLabel },
        webLinks = { displayText, excluded -> webLinks(displayText, excluded) },
        embedded = { embedBlock ->
            (embeds ?: editor.embeds)?.let { pageEmbeds ->
                val config = EmbedConfigCodec.parse(embedBlock.text)
                val resolved = config?.let { pageEmbeds.resolve(it) } as? EmbedResolution.Blocks
                resolved?.let { FindEmbeddedBlocks(it.pageId, it.blocks, editable = pageEmbeds.isEditable(it.pageId)) }
            }
        },
    )

    /** A formula chip's words as it shows them (its page and property or label, and its value). */
    private fun formulaLabel(code: String, result: io.hiki.core.query.InlineFormulaResult): String? {
        val shown = setOf(ChipPart.Title, ChipPart.Property, ChipPart.Label, ChipPart.Value)
        return ChipContent.of(code, result).segments.filter { it.part in shown }
            .joinToString(" ") { it.text.replace(' ', ' ').trim() }
            .trim().ifEmpty { null }
    }

    /** Web links (their text range) and bare URLs (their shown address) of an inline display text. */
    internal fun webLinks(displayText: String, excluded: List<TextRange>): List<FindWebLink> =
        EditorLinks.webLinksAndBareUrls(displayText, excluded).map { link ->
            when (link.kind) {
                EditorLinkKind.Web -> {
                    val labelEnd = displayText.indexOf("](", link.raw.start)
                    val label = if (labelEnd > link.raw.start) TextRange(link.raw.start + 1, labelEnd) else null
                    FindWebLink(link.raw, label?.takeIf { !it.isEmpty }, EditorLinks.shownText(link) { null })
                }
                else -> FindWebLink(link.raw, null, EditorLinks.shownText(link) { null })
            }
        }
}
