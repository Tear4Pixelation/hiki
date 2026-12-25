package io.hiki.app.comments

import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.roundToIntRect
import io.hiki.app.files.FileDetails
import io.hiki.app.files.LocalFiles
import io.hiki.core.files.FileNames
import io.hiki.core.markdown.FileLinkInfo
import io.hiki.core.markdown.FileLinkSyntax

/*
 * A comment's Markdown as shown (hiki/docs/comments.md §3): bold, italic, inline code, links and @mentions. Mentions
 * are atomic chips: "@Name" in `primary`, medium weight, with a 12 % `primary` tint for yourself (§6).
 */

/** Colours of the shown text: links and mentions, the own-mention tint, the code background, a "No access" link. */
internal data class CommentTextColors(val primary: Color, val mentionTint: Color, val codeBackground: Color, val muted: Color = Color.Unspecified)

@Composable
internal fun commentTextColors(): CommentTextColors {
    val colors = MaterialTheme.colorScheme
    return CommentTextColors(colors.primary, colors.primary.copy(alpha = 0.12f), colors.surfaceContainerHighest, colors.onSurfaceVariant)
}

/**
 * [markdown] as an annotated string; [me] marks your own mentions. A mention shows its person's current name from
 * [mentionNames] ("Name (deleted)" for a deleted account) and the typed label otherwise. A page link shows the target's
 * current title from [links] and opens it; to a page the viewer can't see it shows "No access" (muted, inert).
 */
internal fun commentAnnotated(
    markdown: String,
    me: String?,
    colors: CommentTextColors,
    mentionNames: Map<String, String> = emptyMap(),
    links: CommentLinkPages = CommentLinkPages.NONE,
    files: CommentFiles = CommentFiles.NONE,
): AnnotatedString = buildAnnotatedString {
    val mentions = MentionSyntax.mentionsIn(markdown)
    val pageLinks = CommentPageLinkSyntax.linksIn(markdown, links::titleOf)
    val fileLinks = FileLinkSyntax.linksIn(markdown)
    // All are atomic and never overlap (a mention's label can't hold a link): one pass in text order.
    val atoms = (mentions.map { it.raw.start to it } + pageLinks.map { it.raw.start to it } + fileLinks.map { it.raw.start to it }).sortedBy { it.first }.map { it.second }
    var index = 0
    fun plainRun(until: Int) {
        appendInline(markdown.substring(index, until), colors)
        index = until
    }
    for (atom in atoms) {
        when (atom) {
            is MentionSyntax.Mention -> {
                if (atom.raw.start < index) continue
                plainRun(atom.raw.start)
                val own = atom.userId.value == me
                withStyle(SpanStyle(color = colors.primary, fontWeight = FontWeight.Medium, background = if (own) colors.mentionTint else Color.Unspecified)) {
                    append("@" + (mentionNames[atom.userId.value] ?: atom.label))
                }
                index = atom.raw.end
            }
            is CommentPageLinkSyntax.ShownLink -> {
                if (atom.raw.start < index) continue
                plainRun(atom.raw.start)
                if (atom.visible) {
                    val target = atom.target
                    pushLink(LinkAnnotation.Clickable("page:${target.value}", TextLinkStyles(SpanStyle(color = colors.primary))) { links.openPage(target) })
                    append(atom.shown)
                    pop()
                } else {
                    withStyle(SpanStyle(color = colors.muted)) { append(atom.shown) }
                }
                index = atom.raw.end
            }
            // A file shows as its name, a click opens its details (docs/ui-files.md "Elsewhere").
            is FileLinkInfo -> {
                if (atom.raw.start < index) continue
                plainRun(atom.raw.start)
                val open = files.open
                if (open != null) pushLink(LinkAnnotation.Clickable("file:${atom.fileId.value}", TextLinkStyles(SpanStyle(color = colors.primary))) { open(atom) })
                append(files.nameOf(atom))
                if (open != null) pop()
                index = atom.raw.end
            }
        }
    }
    plainRun(markdown.length)
}

/** How the files a comment names show: their current names, and what a click does (null: nothing). */
internal class CommentFiles(val nameOf: (FileLinkInfo) -> String, val open: ((FileLinkInfo) -> Unit)?) {
    companion object {
        val NONE = CommentFiles({ it.name.ifBlank { FileNames.FALLBACK } }, null)
    }
}

// No lookbehind: the web targets' regex engines differ there.
private val INLINE = Regex("""\*\*([^*\n]+?)\*\*|\*([^*\s][^*\n]*?)\*|\b_([^_\s][^_\n]*?)_\b|`([^`\n]+)`|\[([^\]\n]+)]\((https?://[^)\s]+)\)""")

private fun AnnotatedString.Builder.appendInline(text: String, colors: CommentTextColors) {
    var index = 0
    for (match in INLINE.findAll(text)) {
        append(text.substring(index, match.range.first))
        val groups = match.groupValues
        when {
            groups[1].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendInline(groups[1], colors) }
            groups[2].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInline(groups[2], colors) }
            groups[3].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInline(groups[3], colors) }
            groups[4].isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = colors.codeBackground)) { append(groups[4]) }
            else -> {
                pushLink(LinkAnnotation.Url(groups[6], TextLinkStyles(SpanStyle(color = colors.primary))))
                append(groups[5])
                pop()
            }
        }
        index = match.range.last + 1
    }
    append(text.substring(index))
}

/** A comment's body: Body Medium, `onSurface`; [maxLines] 3 while the card is collapsed. */
@Composable
internal fun CommentBody(
    markdown: String,
    me: String?,
    maxLines: Int,
    modifier: Modifier = Modifier,
    mentionNames: Map<String, String> = emptyMap(),
    links: CommentLinkPages = CommentLinkPages.NONE,
) {
    val colors = commentTextColors()
    val controller = LocalFiles.current
    val bounds = remember { arrayOfNulls<LayoutCoordinates>(1) }
    // The names as they are now: a rename shows here too.
    val fileNames = FileLinkSyntax.linksIn(markdown).associate { link -> link.fileId to (controller?.nameOf(link.fileId, link.name) ?: CommentFiles.NONE.nameOf(link)) }
    val annotated = remember(markdown, me, colors, mentionNames, links, controller, fileNames) {
        val files = CommentFiles(
            nameOf = { fileNames[it.fileId] ?: it.name },
            open = controller?.let { filesController ->
                { link ->
                    val box = bounds[0]?.takeIf { it.isAttached }?.boundsInWindow()
                    filesController.details = FileDetails(link.fileId, link.name, pageId = null, box?.roundToIntRect() ?: IntRect.Zero)
                }
            },
        )
        commentAnnotated(markdown, me, colors, mentionNames, links, files)
    }
    Text(
        annotated,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = if (fileNames.isEmpty()) modifier else modifier.onGloballyPositioned { bounds[0] = it },
    )
}

/**
 * A comment field shows each mention's Markdown as its "@Name" chip and each page link as its shown title ("No access"
 * for a page the writer can't see); the caret steps over either whole.
 */
internal fun mentionOutputTransformation(colors: CommentTextColors, me: String?, links: () -> CommentLinkPages = { CommentLinkPages.NONE }): OutputTransformation = OutputTransformation {
    val raw = asCharSequence().toString()
    val mentions = MentionSyntax.mentionsIn(raw).map { mention ->
        val own = mention.userId.value == me
        Triple(mention.raw, "@" + mention.label, SpanStyle(color = colors.primary, fontWeight = FontWeight.Medium, background = if (own) colors.mentionTint else Color.Unspecified))
    }
    val pageLinks = CommentPageLinkSyntax.linksIn(raw, links()::titleOf).map { link ->
        Triple(link.raw, link.shown, SpanStyle(color = if (link.visible) colors.primary else colors.muted))
    }
    // From the last back, so the earlier ranges stay valid.
    val fileLinks = FileLinkSyntax.linksIn(raw).map { link -> Triple(TextRange(link.raw.start, link.raw.end), CommentFiles.NONE.nameOf(link), SpanStyle(color = colors.primary)) }
    for ((range, shown, style) in (mentions + pageLinks + fileLinks).sortedByDescending { it.first.start }) {
        replace(range.start, range.end, shown)
        addStyle(style, range.start, range.start + shown.length)
    }
}
