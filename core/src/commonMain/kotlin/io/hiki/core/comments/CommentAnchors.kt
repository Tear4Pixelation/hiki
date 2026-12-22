package io.hiki.core.comments

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.text.BlockText
import io.hiki.core.text.CaretSide

/** Where a [TextAnchor] is in a block's current text ([CommentAnchors.resolve], docs/comments.md §4.1). */
sealed interface AnchorResolution {
    /** The commented characters, raw Markdown offsets `start until endExclusive`. [healed]: found by quote healing (rule 3). */
    data class Range(val start: Int, val endExclusive: Int, val healed: Boolean = false) : AnchorResolution

    /** Every commented character is deleted: a collapsed marker at [at] ("Text deleted"). */
    data class Collapsed(val at: Int) : AnchorResolution

    /**
     * The anchor's ids aren't in this state (the comment arrived before the text it names, §4.2 "offline", or the block
     * is unreadable): shown as a block thread until they arrive.
     */
    data object Unknown : AnchorResolution
}

/**
 * Text anchors (docs/comments.md §4): built from raw offsets, resolved against a block's text CRDT, healed by quote, and
 * re-found by the server's healing pass. Pure; every replica computes the same result from the same state.
 */
object CommentAnchors {
    /** The healthy share of a quote (§4.3 step 1): the resolved text's longest common subsequence with it. */
    private const val HEALTHY_SHARE = 0.6

    /** Longer resolved texts are compared by containment only (the LCS table stays small). */
    private const val MAX_LCS_TEXT = 4_000

    /** At most this many quote occurrences are scored per block (a one-letter quote in a long block). */
    private const val MAX_OCCURRENCES = 1_000

    /**
     * The anchor of [range] in [block]'s current text: the first character's id (Before), the last one's (After), the
     * quote and up to [TextAnchor.MAX_CONTEXT] characters of context on each side. Null for an empty or out-of-range
     * [range] or an unreadable state.
     */
    fun anchorOf(block: Block, range: TextRange): TextAnchor? {
        val state = BlockTexts.stateOf(block) ?: return null
        return anchorOf(state, block.id, range)
    }

    /** [anchorOf] on a state the caller holds (the editor's local replica, an apply's overlay). */
    fun anchorOf(state: BlockText, blockId: BlockId, range: TextRange): TextAnchor? {
        val text = state.text
        if (range.start < 0 || range.isEmpty || range.endExclusive > text.length) return null
        // Never half an emoji: a boundary inside a surrogate pair moves outward, so the quote and the context hold whole
        // code points (a lone surrogate can't be stored or sent, docs/rtc.md §2.3 "Surrogates").
        val start = if (splitsPair(text, range.start)) range.start - 1 else range.start
        val end = if (splitsPair(text, range.endExclusive)) range.endExclusive + 1 else range.endExclusive
        return TextAnchor(
            blockId = blockId,
            start = CharRef.of(state.idAt(start), CaretSide.Before),
            end = CharRef.of(state.idAt(end - 1), CaretSide.After),
            quote = wholePairs(text, start, minOf(end, start + TextAnchor.MAX_QUOTE)),
            before = wholePairs(text, maxOf(0, start - TextAnchor.MAX_CONTEXT), start),
            after = wholePairs(text, end, minOf(text.length, end + TextAnchor.MAX_CONTEXT)),
        )
    }

    /** True when offset [at] of [text] falls between the two halves of a surrogate pair. */
    private fun splitsPair(text: String, at: Int): Boolean =
        at in 1 until text.length && text[at].isLowSurrogate() && text[at - 1].isHighSurrogate()

    /** `text[from, to)` without a half pair at either end (the half is left out). */
    private fun wholePairs(text: String, from: Int, to: Int): String {
        val start = if (splitsPair(text, from)) from + 1 else from
        val end = if (splitsPair(text, to)) to - 1 else to
        return if (end <= start) "" else text.substring(start, end)
    }

    /** [resolve] against [block]'s state (stored, or the seed of a plain block). */
    fun resolve(block: Block, anchor: TextAnchor): AnchorResolution {
        val state = BlockTexts.stateOf(block) ?: return AnchorResolution.Unknown
        return resolve(state, anchor)
    }

    /**
     * Resolves [anchor] in [state] (§4.1): the visible characters from `start` to `end` inclusive (a deleted start moves
     * to the next visible character, a deleted end to the previous one); none left: collapsed at the tombstones, unless
     * the visible text right there (or overlapping it within the quote's length) equals the quote (quote healing, rule 3:
     * undo of a delete re-types the text with new ids right after its tombstone). A range that lost part of its text is
     * healed the same way when a quote occurrence covers what is left (undo of a partial delete).
     */
    fun resolve(state: BlockText, anchor: TextAnchor): AnchorResolution {
        val startId = anchor.start.charId ?: return AnchorResolution.Unknown
        val endId = anchor.end.charId ?: return AnchorResolution.Unknown
        // The sides as written: [anchorOf] always writes Before / After; a zero-width anchor at the block's start or end
        // (an epoch reset of a collapsed anchor, [remapToSeed]) names one character with the same side twice.
        val start = state.indexOf(startId, anchor.start.side) ?: return AnchorResolution.Unknown
        val end = state.indexOf(endId, anchor.end.side) ?: return AnchorResolution.Unknown
        val text = state.text
        val quote = anchor.quote
        if (end <= start) {
            val at = minOf(start, text.length)
            if (quote.isEmpty()) return AnchorResolution.Collapsed(at)
            val healed = nearestOccurrence(text, quote, at) ?: occurrenceInContext(text, anchor, at)
            return if (healed != null) AnchorResolution.Range(healed, healed + quote.length, healed = true) else AnchorResolution.Collapsed(at)
        }
        if (quote.isNotEmpty() && end - start < quote.length && text.substring(start, end) != quote) {
            val covering = coveringOccurrence(text, quote, start, end)
            if (covering != null) return AnchorResolution.Range(covering, covering + quote.length, healed = true)
        }
        return AnchorResolution.Range(start, end)
    }

    /** An occurrence of [quote] starting at [at], or overlapping [at] within the quote's length; the nearest wins. */
    private fun nearestOccurrence(text: String, quote: String, at: Int): Int? {
        var best: Int? = null
        var from = maxOf(0, at - quote.length)
        while (from <= at && from <= text.length - quote.length) {
            val found = text.indexOf(quote, from)
            if (found < 0 || found > at) break
            if (best == null || kotlin.math.abs(found - at) < kotlin.math.abs(best - at)) best = found
            from = found + 1
        }
        return best
    }

    /**
     * An occurrence of the quote whose whole stored context matches exactly (the [TextAnchor.before] text right before
     * it, or the [TextAnchor.after] text right after it; a context shorter than [TextAnchor.MAX_CONTEXT] must reach the
     * block's start or end), nearest to [at]. This is the undo of a larger delete (an Enter's tail re-typed by undo puts
     * the quote further than its own length from the collapse point); a legitimately deleted text whose words occur again
     * elsewhere almost never has the same 32 characters around it.
     */
    private fun occurrenceInContext(text: String, anchor: TextAnchor, at: Int): Int? {
        val quote = anchor.quote
        var best: Int? = null
        var from = 0
        var count = 0
        while (count < MAX_OCCURRENCES) {
            val found = text.indexOf(quote, from)
            if (found < 0) break
            count++
            val end = found + quote.length
            val beforeMatches = if (anchor.before.length >= TextAnchor.MAX_CONTEXT) {
                text.startsWith(anchor.before, found - anchor.before.length) && found >= anchor.before.length
            } else {
                found == anchor.before.length && text.startsWith(anchor.before)
            }
            val afterMatches = if (anchor.after.length >= TextAnchor.MAX_CONTEXT) {
                text.startsWith(anchor.after, end)
            } else {
                text.length - end == anchor.after.length && text.endsWith(anchor.after)
            }
            if ((beforeMatches || afterMatches) && (best == null || kotlin.math.abs(found - at) < kotlin.math.abs(best - at))) best = found
            from = found + 1
        }
        return best
    }

    /** An occurrence of [quote] that contains `start until end` (the rest of a partly deleted range); the first wins. */
    private fun coveringOccurrence(text: String, quote: String, start: Int, end: Int): Int? {
        var from = maxOf(0, end - quote.length)
        while (from <= start) {
            val found = text.indexOf(quote, from)
            if (found < 0 || found > start) return null
            if (found + quote.length >= end) return found
            from = found + 1
        }
        return null
    }

    /**
     * True when the text of [resolution] in [text] still resembles [quote] (§4.3 step 1): equal, containing it, or a
     * longest common subsequence of at least 60 % of the quote.
     */
    fun isHealthy(text: String, resolution: AnchorResolution, quote: String): Boolean {
        val range = resolution as? AnchorResolution.Range ?: return false
        if (quote.isEmpty()) return true
        val current = text.substring(range.start, range.endExclusive)
        if (current == quote || current.contains(quote)) return true
        if (current.length > MAX_LCS_TEXT) return false
        return longestCommonSubsequence(current, quote) >= HEALTHY_SHARE * quote.length
    }

    internal fun longestCommonSubsequence(first: String, second: String): Int {
        if (first.isEmpty() || second.isEmpty()) return 0
        var previous = IntArray(second.length + 1)
        var current = IntArray(second.length + 1)
        for (i in 1..first.length) {
            for (column in 1..second.length) {
                current[column] = if (first[i - 1] == second[column - 1]) previous[column - 1] + 1 else maxOf(previous[column], current[column - 1])
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[second.length]
    }

    /**
     * Where [quote] occurs in [text] with the best context (§4.3 step 2): the most characters of [before] right before it
     * plus of [after] right after it; ties: the first. Null when it doesn't occur.
     */
    fun findQuote(text: String, quote: String, before: String, after: String): Int? = bestOccurrence(text, quote, before, after)?.first

    /** The best occurrence and its context score. */
    private fun bestOccurrence(text: String, quote: String, before: String, after: String): Pair<Int, Int>? {
        if (quote.isEmpty()) return null
        var best: Pair<Int, Int>? = null
        var from = 0
        var count = 0
        while (count < MAX_OCCURRENCES) {
            val found = text.indexOf(quote, from)
            if (found < 0) break
            count++
            val score = commonSuffix(text.substring(0, found), before) + commonPrefix(text.substring(found + quote.length), after)
            if (best == null || score > best.second) best = found to score
            from = found + 1
        }
        return best
    }

    private fun commonSuffix(text: String, context: String): Int {
        var length = 0
        while (length < text.length && length < context.length && text[text.length - 1 - length] == context[context.length - 1 - length]) length++
        return length
    }

    private fun commonPrefix(text: String, context: String): Int {
        var length = 0
        while (length < text.length && length < context.length && text[length] == context[length]) length++
        return length
    }

    /**
     * The server's healing pass (§4.3), pure: after a commit that deleted blocks, created blocks next to deleted ones, or
     * rewrote text through the `~diff` replica, every open text thread on a [touched] block (or on a block the commit
     * deleted) is checked. Healthy ones stay; the others are re-found by quote in their own block first, then in
     * [created] blocks in document order ([blocks] is the page's blocks now, in document order, deleted ones included),
     * and moved there by a `comment.reanchor` with a range (resolved to ids where it applies); not found: a text thread
     * on a live block becomes a block thread with [ThreadNote.TextChanged]; on a deleted block it stays orphaned.
     */
    fun heal(
        threads: List<CommentThreadRow>,
        blocks: List<Block>,
        touched: Set<BlockId>,
        created: Set<BlockId>,
    ): List<Change.CommentReanchor> {
        val blocksById = blocks.associateBy { it.id }
        val createdInOrder = blocks.filter { it.id in created && !it.deleted }
        val result = ArrayList<Change.CommentReanchor>()
        for (thread in threads) {
            if (thread.deleted || thread.isResolved || thread.level != CommentLevel.Text) continue
            val anchor = thread.anchor ?: continue
            if (anchor.blockId !in touched) continue
            val own = blocksById[anchor.blockId]
            if (own != null && !own.deleted) {
                val state = BlockTexts.stateOf(own)
                if (state != null && isHealthy(state.text, resolve(state, anchor), anchor.quote)) continue
            }
            val candidates = listOfNotNull(own?.takeIf { !it.deleted }) + createdInOrder.filter { it.id != anchor.blockId }
            val match = candidates.firstNotNullOfOrNull { block ->
                bestOccurrence(block.text, anchor.quote, anchor.before, anchor.after)?.let { (start, _) -> block to start }
            }
            result += when {
                match != null -> Change.CommentReanchor(
                    threadId = thread.id,
                    level = CommentLevel.Text,
                    blockId = match.first.id,
                    range = TextRange(match.second, match.second + anchor.quote.length),
                )
                own != null && !own.deleted -> Change.CommentReanchor(thread.id, CommentLevel.Block, blockId = own.id, note = ThreadNote.TextChanged)
                else -> continue
            }
        }
        return result
    }

    /**
     * The epoch reset (docs/rtc-r5.md §3.5; docs/comments.md §4.2 "Epoch reset"): the server re-seeds a block, so every
     * id changes, and its writer calls this for every text anchor on the block **in the same commit**: the anchor's range
     * in [oldState] becomes the same offsets in [newState] (the reset keeps the text). A collapsed anchor ("Text
     * deleted") becomes a zero-width anchor at the same offset ([zeroWidthAnchor]), so quote healing keeps working. Null
     * when the anchor's ids aren't in [oldState], the texts differ, or a collapsed anchor sits in an empty text (the
     * caller keeps it as it is or makes it a block thread).
     */
    fun remapToSeed(anchor: TextAnchor, oldState: BlockText, newState: BlockText): TextAnchor? {
        if (oldState.text != newState.text) return null
        return when (val resolution = resolve(oldState, anchor)) {
            is AnchorResolution.Range -> {
                val remapped = anchorOf(newState, anchor.blockId, TextRange(resolution.start, resolution.endExclusive)) ?: return null
                remapped.copy(quote = anchor.quote, before = anchor.before, after = anchor.after)
            }
            is AnchorResolution.Collapsed -> zeroWidthAnchor(newState, anchor, resolution.at)
            AnchorResolution.Unknown -> null
        }
    }

    /**
     * [anchor] (its quote and context kept) as a zero-width anchor at offset [at] of [state]'s text: start before the
     * character at [at], end after the one before it (an older app resolves that as collapsed too); at the block's start
     * or end, one character named twice with the same side. Null for an empty text.
     */
    fun zeroWidthAnchor(state: BlockText, anchor: TextAnchor, at: Int): TextAnchor? {
        val length = state.length
        val (start, end) = when {
            length == 0 -> return null
            at in 1 until length -> CharRef.of(state.idAt(at), CaretSide.Before) to CharRef.of(state.idAt(at - 1), CaretSide.After)
            at <= 0 -> CharRef.of(state.idAt(0), CaretSide.Before).let { it to it }
            else -> CharRef.of(state.idAt(length - 1), CaretSide.After).let { it to it }
        }
        return anchor.copy(start = start, end = end)
    }

    /**
     * [anchor] made on an older epoch of its block, carried through the resets of [chain] (docs/rtc-r5.md §3.4, §3.5):
     * each end that names a character of an epoch becomes the seed character at the same place after the reset (a
     * deleted character: where it was). Null when neither end names a character of the chain (nothing to translate).
     */
    fun translate(anchor: TextAnchor, chain: List<io.hiki.core.text.TextEpoch>): TextAnchor? {
        val startId = anchor.start.charId ?: return null
        val endId = anchor.end.charId ?: return null
        val start = io.hiki.core.text.EpochTranslation.translatePosition(startId, anchor.start.side, chain)
        val end = io.hiki.core.text.EpochTranslation.translatePosition(endId, anchor.end.side, chain)
        if (start == null && end == null) return null
        return anchor.copy(
            start = start?.let { CharRef.of(it.first, it.second) } ?: anchor.start,
            end = end?.let { CharRef.of(it.first, it.second) } ?: anchor.end,
        )
    }
}
