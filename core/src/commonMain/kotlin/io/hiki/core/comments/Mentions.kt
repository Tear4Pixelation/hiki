package io.hiki.core.comments

import io.hiki.core.access.UserId
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.model.Block
import io.hiki.core.operations.BlockTexts

/** One @mention in Markdown text (docs/comments.md §6): the person, the label as stored, and its raw offsets. */
data class MentionSpan(val userId: UserId, val label: String, val start: Int, val endExclusive: Int)

/**
 * An @mention in a block's text with its stable identity (docs/comments.md §6, notifications-api.md §2): `mentionId` is
 * `<blockId>/<replica>@<clock>`, the character id of the mention's `[`, stable while the mention lives.
 */
data class PageMention(val userId: UserId, val mentionId: String, val label: String)

/** @mentions `[@Name](hiki:user/<id>)` in page text and comment bodies (docs/comments.md §6). */
object Mentions {
    private const val TARGET = "hiki:user/"

    /** The mentions in [markdown] (one block's text or a comment body), in text order; none inside code. */
    fun spansIn(markdown: String): List<MentionSpan> {
        if (!markdown.contains(TARGET)) return emptyList()
        // A comment body may hold several paragraphs: parse it line by line, so the block syntax of one line (a code
        // fence) never hides mentions of another; offsets stay relative to the whole text.
        val spans = ArrayList<MentionSpan>()
        var lineStart = 0
        var inFence = false
        for (line in markdown.split('\n')) {
            if (line.trimStart().startsWith("```")) inFence = !inFence
            if (!inFence && line.contains(TARGET)) {
                for (span in InlineParser.parse(line).spans) {
                    val target = span.mentionTarget ?: continue
                    if (span.style != InlineStyle.Mention) continue
                    spans += MentionSpan(target, line.substring(span.content.start, span.content.end), lineStart + span.raw.start, lineStart + span.raw.end)
                }
            }
            lineStart += line.length + 1
        }
        return spans
    }

    /** The people [markdown] mentions, each once, in order of first mention. */
    fun peopleIn(markdown: String): List<UserId> = spansIn(markdown).map { it.userId }.distinct()

    /**
     * The mentions in [block]'s text with their ids (the char id of each `[` in the block's text CRDT). Empty for a
     * deleted block, a fenced block, or an unreadable state.
     */
    fun inBlock(block: Block): List<PageMention> {
        if (block.deleted || !block.text.contains(TARGET) || BlockSyntax.of(block.text).kind.isFenced) return emptyList()
        val spans = InlineParser.parse(block.text).spans.filter { it.style == InlineStyle.Mention && it.mentionTarget != null }
        if (spans.isEmpty()) return emptyList()
        val state = BlockTexts.stateOf(block) ?: return emptyList()
        return spans.map { span ->
            PageMention(span.mentionTarget!!, "${block.id.value}/${state.idAt(span.raw.start)}", block.text.substring(span.content.start, span.content.end))
        }
    }

    /** [markdown] with every mention as its plain label ("@Anna Novak"), for excerpts. */
    fun plain(markdown: String): String {
        val spans = spansIn(markdown)
        if (spans.isEmpty()) return markdown
        return buildString {
            var index = 0
            for (span in spans) {
                append(markdown, index, span.start)
                append(span.label.replace("\\[", "[").replace("\\]", "]").replace("\\\\", "\\"))
                index = span.endExclusive
            }
            append(markdown, index, markdown.length)
        }
    }
}
