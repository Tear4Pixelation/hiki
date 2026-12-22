package io.hiki.core.find

import io.hiki.core.markdown.TextRange
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

/** Which part of the page a [FindUnit] is (docs/ui-find-replace.md §3: a match never crosses units). */
sealed interface FindUnitKey {
    /** The page title (unit 0). */
    data object Title : FindUnitKey

    /** A text block of the page (paragraphs, headings, items, quotes, callouts, code and math blocks). */
    data class Block(val blockId: BlockId) : FindUnitKey

    /** One cell of a table block. */
    data class TableCell(val blockId: BlockId, val row: Int, val column: Int) : FindUnitKey

    /** An image block's caption (its alt text). */
    data class ImageCaption(val blockId: BlockId) : FindUnitKey

    /** A block shown by the embed block [embedBlockId], stored in [sourcePageId] as [sourceBlockId]. */
    data class Embedded(val embedBlockId: BlockId, val sourcePageId: PageId, val sourceBlockId: BlockId) : FindUnitKey
}

/** How a unit's text is written, which decides escaping and what `\n` in a replacement does (§5.4). */
enum class FindUnitKind {
    /** Plain text: the title, an image caption. No Markdown, no line breaks. */
    PlainText,

    /** Inline Markdown in a block or table cell; [FindUnit.multiline] says whether `\n` stays a line break. */
    Markdown,

    /** A fenced code block's lines: literal, line breaks kept. */
    CodeBlock,

    /** A math block's LaTeX: literal, line breaks kept. */
    MathBlock,
}

/** Why a match is found but can't be replaced (§2.4 "Current match not replaceable"). */
enum class NotReplaceableReason {
    /** "Page links show the page's title". */
    PageLink,

    /** A formula, mention or date chip: computed or a snapshot of something else. */
    Chip,

    /** A bare URL shows its address; it changes with the link (edit the link instead). */
    LinkAddress,

    /** The match runs over the edge of a web link's text. */
    LinkEdge,

    /** An embedded block shown again (embedded twice, or embedded from this page): it is replaced at its other place. */
    Embedded,

    /** The page (or an embed's source) can only be viewed. */
    ReadOnly,
}

/** A searchable run of a unit (§3.1: a formula's LaTeX is its own run, so no match crosses into the text around it). */
data class FindSegment(val range: TextRange, val isMath: Boolean)

/**
 * A part of the unit's text that can be found but not replaced ([reason]); with [insideReplaceable], a match wholly
 * inside it can be (a web link's text), one crossing its edge can't ([NotReplaceableReason.LinkEdge]).
 */
data class FindAtom(val range: TextRange, val reason: NotReplaceableReason, val insideReplaceable: Boolean = false)

/**
 * One unit of the matching model (§3): [text] is what the user reads; every character maps back to [source] (the
 * block's stored text, a cell's Markdown, the title, the alt text) through [rawRangeOf], and for blocks to the editor's
 * display offsets (`DisplayProjection`) through [displayRangeOf] for the highlights.
 *
 * Only [segments] are searched; characters outside every segment (math delimiters, parts the scope leaves out) are
 * never part of a match.
 */
class FindUnit internal constructor(
    val key: FindUnitKey,
    val kind: FindUnitKind,
    /** The text the raw offsets index: what a replacement edits. */
    val source: String,
    val text: String,
    val segments: List<FindSegment>,
    val atoms: List<FindAtom>,
    /** Whether a `\n` in a replacement stays a line break (code and math blocks, quotes' soft breaks), else a space. */
    val multiline: Boolean,
    /** Set when nothing in this unit can be replaced (embedded, view-only). */
    val blockedReason: NotReplaceableReason?,
    /** The text version of the block [source] belongs to (the base of an embedded block's edit); 0 if not a block. */
    val sourceTextVersion: Long,
    private val rawStarts: IntArray,
    private val rawEnds: IntArray,
    /** Display offsets (of the block's `DisplayText`), or null where the unit has none (cells, title, caption). */
    private val displayStarts: IntArray?,
    private val displayEnds: IntArray?,
    /** Where a cursor at the start of an empty unit stands in [source]. */
    private val emptyRawOffset: Int,
) {
    /** The range of [source] the unit range [range] stands for; an empty range at a position for an empty match. */
    fun rawRangeOf(range: TextRange): TextRange {
        if (range.isEmpty) {
            val at = rawOffsetAt(range.start)
            return TextRange(at, at)
        }
        return TextRange(rawStarts[range.start], rawEnds[range.end - 1])
    }

    /** The display range (editor coordinates of an inactive block) of [range], or null where there are none. */
    fun displayRangeOf(range: TextRange): TextRange? {
        val starts = displayStarts ?: return null
        val ends = displayEnds ?: return null
        if (text.isEmpty()) return TextRange(0, 0)
        if (range.isEmpty) {
            val at = if (range.start < text.length) starts[range.start] else ends[text.length - 1]
            return TextRange(at, at)
        }
        return TextRange(starts[range.start], ends[range.end - 1])
    }

    private fun rawOffsetAt(offset: Int): Int = when {
        text.isEmpty() -> emptyRawOffset
        offset < text.length -> rawStarts[offset]
        else -> rawEnds[text.length - 1]
    }

    /** The segment holding [range] (a match lies within one), or null. */
    fun segmentOf(range: TextRange): FindSegment? =
        segments.firstOrNull { range.start >= it.range.start && range.end <= it.range.end }

    /** Why [range] can't be replaced, or null if it can. */
    fun notReplaceableReason(range: TextRange): NotReplaceableReason? {
        blockedReason?.let { return it }
        for (atom in atoms) {
            val overlaps = if (range.isEmpty) range.start > atom.range.start && range.start < atom.range.end else range.start < atom.range.end && atom.range.start < range.end
            if (!overlaps) continue
            val inside = range.start >= atom.range.start && range.end <= atom.range.end
            if (atom.insideReplaceable) {
                if (!inside) return NotReplaceableReason.LinkEdge
            } else {
                return atom.reason
            }
        }
        return null
    }

    /** This unit over [newSource]: valid while [newSource] differs from [source] only after the ranges still used. */
    internal fun withSource(newSource: String): FindUnit =
        FindUnit(key, kind, newSource, text, segments, atoms, multiline, blockedReason, sourceTextVersion, rawStarts, rawEnds, displayStarts, displayEnds, emptyRawOffset)

    override fun toString(): String = "FindUnit($key, \"$text\")"
}

/** Collects a unit's characters with their raw and display offsets. */
internal class FindUnitBuilder(
    private val key: FindUnitKey,
    private val kind: FindUnitKind,
    private val source: String,
    private val withDisplay: Boolean,
) {
    private val text = StringBuilder()
    private var rawStarts = IntArray(16)
    private var rawEnds = IntArray(16)
    private var displayStarts = IntArray(16)
    private var displayEnds = IntArray(16)
    private val segments = ArrayList<FindSegment>()
    private val atoms = ArrayList<FindAtom>()
    private var openSegmentStart = -1
    private var openSegmentMath = false

    val length: Int get() = text.length

    /** Appends one character inside a segment of kind [math] (opening one, or closing a segment of the other kind). */
    fun searchable(character: Char, rawStart: Int, rawEnd: Int, displayStart: Int = 0, displayEnd: Int = 0, math: Boolean = false) {
        if (openSegmentStart >= 0 && openSegmentMath != math) closeSegment()
        if (openSegmentStart < 0) {
            openSegmentStart = text.length
            openSegmentMath = math
        }
        append(character, rawStart, rawEnd, displayStart, displayEnd)
    }

    /** Appends one character outside every segment (it ends the open one). */
    fun unsearchable(character: Char, rawStart: Int, rawEnd: Int, displayStart: Int = 0, displayEnd: Int = 0) {
        closeSegment()
        append(character, rawStart, rawEnd, displayStart, displayEnd)
    }

    fun closeSegment() {
        if (openSegmentStart >= 0 && text.length > openSegmentStart) {
            segments.add(FindSegment(TextRange(openSegmentStart, text.length), openSegmentMath))
        }
        openSegmentStart = -1
    }

    fun atom(range: TextRange, reason: NotReplaceableReason, insideReplaceable: Boolean = false) {
        if (!range.isEmpty) atoms.add(FindAtom(range, reason, insideReplaceable))
    }

    private fun append(character: Char, rawStart: Int, rawEnd: Int, displayStart: Int, displayEnd: Int) {
        val index = text.length
        if (index == rawStarts.size) {
            val size = index * 2
            rawStarts = rawStarts.copyOf(size)
            rawEnds = rawEnds.copyOf(size)
            displayStarts = displayStarts.copyOf(size)
            displayEnds = displayEnds.copyOf(size)
        }
        text.append(character)
        rawStarts[index] = rawStart
        rawEnds[index] = rawEnd
        displayStarts[index] = displayStart
        displayEnds[index] = displayEnd
    }

    fun build(multiline: Boolean, blockedReason: NotReplaceableReason?, sourceTextVersion: Long, emptyRawOffset: Int): FindUnit {
        closeSegment()
        val size = text.length
        return FindUnit(
            key = key,
            kind = kind,
            source = source,
            text = text.toString(),
            segments = segments.toList(),
            atoms = atoms.toList(),
            multiline = multiline,
            blockedReason = blockedReason,
            sourceTextVersion = sourceTextVersion,
            rawStarts = rawStarts.copyOf(size),
            rawEnds = rawEnds.copyOf(size),
            displayStarts = if (withDisplay) displayStarts.copyOf(size) else null,
            displayEnds = if (withDisplay) displayEnds.copyOf(size) else null,
            emptyRawOffset = emptyRawOffset,
        )
    }
}
