package io.hiki.core.comments

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextCodec
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Text anchors (docs/comments.md §4): every case of §4.2 that is pure, plus property tests over random edits. */
class CommentAnchorsTest {
    private val alice = DeviceId(OperationFixtures.uuid(0xA1))
    private val bob = DeviceId(OperationFixtures.uuid(0xB0))
    private val blockId = BlockId(OperationFixtures.uuid(0xB1))

    private fun anchored(text: String, start: Int, end: Int): Pair<BlockText, TextAnchor> {
        val state = BlockText.seed(text, 1)
        return state to assertNotNull(CommentAnchors.anchorOf(state, blockId, TextRange(start, end)))
    }

    private fun rangeText(state: BlockText, anchor: TextAnchor): String {
        val range = assertIs<AnchorResolution.Range>(CommentAnchors.resolve(state, anchor))
        return state.text.substring(range.start, range.endExclusive)
    }

    @Test
    fun anAnchorNamesTheFirstAndLastCharacterWithQuoteAndContext() {
        val (state, anchor) = anchored("The quick brown fox", 4, 9)
        assertEquals("quick", anchor.quote)
        assertEquals("The ", anchor.before)
        assertEquals(" brown fox", anchor.after)
        assertEquals("seed@${1L shl 32 or 4L}", anchor.start.id)
        assertEquals(AnchorResolution.Range(4, 9), CommentAnchors.resolve(state, anchor))
    }

    @Test
    fun typingInsideGrowsTheRangeAndAtTheEdgesDoesNot() {
        val (state, anchor) = anchored("The quick brown fox", 4, 9)
        state.insert(alice, 6, "XX")
        assertEquals("quXXick", rangeText(state, anchor))
        state.insert(alice, 4, "<")
        state.insert(alice, 12, ">")
        assertEquals("The <quXXick> brown fox", state.text)
        assertEquals("quXXick", rangeText(state, anchor))
    }

    @Test
    fun deletingPartShrinksAndDeletingAllCollapses() {
        val (state, anchor) = anchored("The quick brown fox", 4, 9)
        state.delete(4, 2)
        assertEquals("ick", rangeText(state, anchor))
        state.delete(4, 3)
        assertEquals(AnchorResolution.Collapsed(4), CommentAnchors.resolve(state, anchor))
    }

    @Test
    fun boldAroundTheRangeStaysOutsideIt() {
        val (state, anchor) = anchored("The quick brown fox", 4, 9)
        state.insert(alice, 9, "**")
        state.insert(alice, 4, "**")
        assertEquals("The **quick** brown fox", state.text)
        assertEquals("quick", rangeText(state, anchor))
    }

    @Test
    fun undoOfADeleteHealsByQuote() {
        val (state, anchor) = anchored("The quick brown fox", 4, 9)
        state.delete(4, 5)
        state.insert(alice, 4, "quick")
        val healed = assertIs<AnchorResolution.Range>(CommentAnchors.resolve(state, anchor))
        assertTrue(healed.healed)
        assertEquals("quick", state.text.substring(healed.start, healed.endExclusive))
    }

    @Test
    fun undoOfAPartialDeleteHealsToTheQuoteTouchingTheOldRange() {
        val (state, anchor) = anchored("The quick brown fox", 4, 9)
        state.delete(6, 3)
        state.insert(alice, 6, "ick")
        assertEquals("quick", rangeText(state, anchor))
    }

    @Test
    fun anAnchorNeverSplitsAnEmoji() {
        val text = "ab🐢cd😀ef"
        // Inside both pairs: the range widens to whole code points; the context loses its half pairs.
        val (state, anchor) = anchored(text, 3, 7)
        assertEquals("🐢cd😀", anchor.quote)
        assertEquals("ab", anchor.before)
        assertEquals("ef", anchor.after)
        assertEquals(AnchorResolution.Range(2, 8), CommentAnchors.resolve(state, anchor))
        val tight = assertNotNull(CommentAnchors.anchorOf(BlockText.seed(text, 1), blockId, TextRange(4, 5)))
        assertEquals("c", tight.quote)
        assertEquals("ab🐢", tight.before)
    }

    @Test
    fun deletedTextThatOccursElsewhereStaysDeleted() {
        val (state, anchor) = anchored("Alpha beta gamma, and gamma again", 11, 16)
        state.delete(11, 5)
        assertEquals(AnchorResolution.Collapsed(11), CommentAnchors.resolve(state, anchor))
    }

    @Test
    fun undoOfAWholeTailRetypedFurtherAwayHealsByContext() {
        val (state, anchor) = anchored("Alpha beta gamma", 11, 16)
        state.delete(6, 10)
        state.insert(alice, 6, "beta gamma")
        assertEquals("gamma", rangeText(state, anchor))
    }

    @Test
    fun unknownIdsShowAsABlockThread() {
        val (_, anchor) = anchored("The quick brown fox", 4, 9)
        val other = BlockText.seed("The quick brown fox", 2)
        assertEquals(AnchorResolution.Unknown, CommentAnchors.resolve(other, anchor))
    }

    @Test
    fun aDiffRewriteKeepsUnchangedCharactersAndTheirComments() {
        val block = Block(blockId, PageId(OperationFixtures.uuid(1)), FractionalIndex("a0"), "The quick brown fox", textVersion = 3)
        val anchor = assertNotNull(CommentAnchors.anchorOf(block, TextRange(10, 15)))
        val rewritten = assertNotNull(BlockTexts.diffOrPlain(block, "A quick brown fox jumps", DeviceId(OperationFixtures.uuid(0xC0))))
        assertEquals(AnchorResolution.Range(8, 13), CommentAnchors.resolve(rewritten, anchor))
    }

    @Test
    fun healingFindsTheQuoteAgainOrFallsBackToTheBlock() {
        val pageId = PageId(OperationFixtures.uuid(1))
        val original = Block(blockId, pageId, FractionalIndex("a0"), "Alpha beta gamma", textVersion = 2)
        val anchor = assertNotNull(CommentAnchors.anchorOf(original, TextRange(6, 10)))
        val thread = CommentThreadRow(
            ThreadId(OperationFixtures.uuid(0x71)), pageId, CommentLevel.Text, CommentId(OperationFixtures.uuid(0x72)),
            CommentAuthorRef.Person("ana"), 0, blockId = blockId, anchor = anchor,
        )
        // The block was deleted and recreated (a rewrite without ids): the quote is found in the created block.
        val created = Block(BlockId(OperationFixtures.uuid(0xB2)), pageId, FractionalIndex("a1"), "Gamma beta alpha", textVersion = 1)
        val healed = CommentAnchors.heal(listOf(thread), listOf(original.copy(deleted = true), created), setOf(blockId), setOf(created.id))
        assertEquals(1, healed.size)
        assertEquals(created.id, healed.single().blockId)
        assertEquals(TextRange(6, 10), healed.single().range)
        // Rewritten in place beyond recognition: the thread falls back to its block with "The commented text changed".
        val rewritten = assertNotNull(BlockTexts.diffOrPlain(original, "Something else entirely", DeviceId(OperationFixtures.uuid(0xC0))))
        val fallback = CommentAnchors.heal(listOf(thread), listOf(rewritten), setOf(blockId), emptySet()).single()
        assertEquals(CommentLevel.Block, fallback.level)
        assertEquals(ThreadNote.TextChanged, fallback.note)
        // A healthy thread needs nothing.
        assertEquals(emptyList(), CommentAnchors.heal(listOf(thread), listOf(original), setOf(blockId), emptySet()))
    }

    @Test
    fun aQuoteIsFoundByItsContextWhenItOccursSeveralTimes() {
        val text = "one two one three one"
        assertEquals(8, CommentAnchors.findQuote(text, "one", before = "two ", after = " three"))
        assertEquals(0, CommentAnchors.findQuote(text, "one", before = "", after = ""))
    }

    @Test
    fun remapToSeedKeepsTheRange() {
        // R5's hook (docs/comments.md §4.2 "Epoch reset"): a re-seeded block gets new ids; the anchor keeps its text.
        val (state, anchor) = anchored("The quick brown fox", 4, 9)
        state.insert(alice, 0, "Oh. ")
        val reseeded = BlockText.seed(state.text, 7)
        val remapped = assertNotNull(CommentAnchors.remapToSeed(anchor, state, reseeded))
        assertEquals("quick", rangeText(reseeded, remapped))
        assertEquals("quick", remapped.quote)
    }

    @Test
    fun remapToSeedKeepsACollapsedAnchorCollapsedAtItsPlace() {
        // docs/rtc-r5.md §3.5: "Text deleted" stays a zero-width anchor at the same offset, so quote healing still works.
        for ((start, end) in listOf(4 to 9, 0 to 4, 16 to 19)) {
            val (state, anchor) = anchored("The quick brown fox", start, end)
            state.delete(start, end - start)
            val collapsed = assertIs<AnchorResolution.Collapsed>(CommentAnchors.resolve(state, anchor))
            val reseeded = BlockText.seed(state.text, 7)
            val remapped = assertNotNull(CommentAnchors.remapToSeed(anchor, state, reseeded))
            assertEquals(collapsed, CommentAnchors.resolve(reseeded, remapped))
            assertEquals(anchor.quote, remapped.quote)
            // Undo of the delete re-types the quote at that place: the anchor heals onto it.
            reseeded.insert(alice, collapsed.at, anchor.quote)
            assertEquals(anchor.quote, rangeText(reseeded, remapped))
        }
    }

    @Test
    fun remapToSeedOfACollapsedAnchorInAnEmptyTextIsNull() {
        val (state, anchor) = anchored("gone", 0, 4)
        state.delete(0, 4)
        assertEquals(null, CommentAnchors.remapToSeed(anchor, state, BlockText.seed("", 3)))
    }

    @Test
    fun anAnchorMadeOnAnOlderEpochIsTranslated() {
        // docs/rtc-r5.md §3.5: a comment created offline on text that existed resolves as a text thread after the reset.
        val server = BlockText.seed("The quick brown fox", 2)
        val device = server.copy()
        val anchor = assertNotNull(CommentAnchors.anchorOf(device, blockId, TextRange(4, 9)))
        server.insert(bob, 0, "Oh. ")
        server.delete(14, 6) // " brown"
        val epoch = io.hiki.core.text.TextEpoch(server.copy(), 5)
        val current = BlockText.seed(server.text, 5)
        val translated = assertNotNull(CommentAnchors.translate(anchor, listOf(epoch)))
        assertEquals("quick", rangeText(current, translated))
        // Characters typed later aren't the chain's: nothing to translate.
        val later = assertNotNull(CommentAnchors.anchorOf(current, blockId, TextRange(0, 3)))
        assertEquals(null, CommentAnchors.translate(later, listOf(epoch)))
    }

    // ---------------------------------------------------------------- property tests (§4.2 over random edits)

    /** Edits outside the range never change its text; edits inside keep the quote's surviving characters in order. */
    @Test
    fun randomEditsKeepTheRangeFaithful() {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val text = randomText(random, 4, 40)
            val start = random.nextInt(text.length)
            val end = random.nextInt(start + 1, text.length + 1)
            val (state, anchor) = anchored(text, start, end)
            var touchedInside = false
            repeat(random.nextInt(1, 12)) {
                val resolved = CommentAnchors.resolve(state, anchor)
                val (rangeStart, rangeEnd) = when (resolved) {
                    is AnchorResolution.Range -> resolved.start to resolved.endExclusive
                    is AnchorResolution.Collapsed -> resolved.at to resolved.at
                    AnchorResolution.Unknown -> error("seed $seed: ids lost")
                }
                if (random.nextBoolean() || state.length == 0) {
                    val at = random.nextInt(state.length + 1)
                    if (at in (rangeStart + 1) until rangeEnd) touchedInside = true
                    state.insert(if (random.nextBoolean()) alice else bob, at, randomText(random, 1, 4))
                } else {
                    val at = random.nextInt(state.length)
                    val length = random.nextInt(1, minOf(4, state.length - at) + 1)
                    if (at < rangeEnd && at + length > rangeStart) touchedInside = true
                    state.delete(at, length)
                }
            }
            when (val resolved = CommentAnchors.resolve(state, anchor)) {
                is AnchorResolution.Range -> {
                    assertTrue(resolved.start in 0..resolved.endExclusive && resolved.endExclusive <= state.length, "seed $seed: $resolved in ${state.length}")
                    val current = state.text.substring(resolved.start, resolved.endExclusive)
                    if (!touchedInside) assertEquals(anchor.quote, current, "seed $seed")
                }
                is AnchorResolution.Collapsed -> {
                    assertTrue(touchedInside, "seed $seed: collapsed without a delete inside")
                    assertTrue(resolved.at in 0..state.length, "seed $seed")
                }
                AnchorResolution.Unknown -> error("seed $seed: ids lost")
            }
        }
    }

    /** Deleting the whole range and typing the quote back where it was (undo) re-attaches the thread (rule 3). */
    @Test
    fun retypingADeletedRangeAlwaysHeals() {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val text = randomText(random, 4, 40)
            val start = random.nextInt(text.length)
            val end = random.nextInt(start + 1, minOf(text.length, start + 12) + 1)
            val (state, anchor) = anchored(text, start, end)
            state.delete(start, end - start)
            state.insert(bob, start, anchor.quote)
            assertEquals(anchor.quote, rangeText(state, anchor), "seed $seed")
        }
    }

    /** Every replica that integrates the same deltas, in any order, resolves an anchor to the same range. */
    @Test
    fun replicasAgreeOnTheRange() {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val text = randomText(random, 4, 30)
            val start = random.nextInt(text.length)
            val end = random.nextInt(start + 1, text.length + 1)
            val (base, anchor) = anchored(text, start, end)
            val aliceState = BlockText.seed(text, 1)
            val bobState = BlockText.seed(text, 1)
            val aliceDeltas = List(random.nextInt(1, 5)) { randomEdit(random, aliceState, alice) }
            val bobDeltas = List(random.nextInt(1, 5)) { randomEdit(random, bobState, bob) }
            for (delta in bobDeltas) aliceState.applyDelta(delta)
            for (delta in aliceDeltas) bobState.applyDelta(delta)
            assertEquals(aliceState.text, bobState.text, "seed $seed")
            assertEquals(CommentAnchors.resolve(aliceState, anchor), CommentAnchors.resolve(bobState, anchor), "seed $seed")
            // An encoded round trip (what a feed row carries) resolves alike.
            val decoded = (TextCodec.decode(TextCodec.encode(aliceState)) as io.hiki.core.text.TextDecodeResult.Ok).value
            assertEquals(CommentAnchors.resolve(aliceState, anchor), CommentAnchors.resolve(decoded, anchor), "seed $seed")
            assertTrue(base.text == text)
        }
    }

    private fun randomEdit(random: Random, state: BlockText, replica: DeviceId): io.hiki.core.text.TextDelta =
        if (random.nextBoolean() || state.length == 0) {
            state.insert(replica, random.nextInt(state.length + 1), randomText(random, 1, 3))
        } else {
            val at = random.nextInt(state.length)
            state.delete(at, random.nextInt(1, minOf(3, state.length - at) + 1))
        }

    private fun randomText(random: Random, minLength: Int, maxLength: Int): String {
        val alphabet = "abcab de*_[]"
        return CharArray(random.nextInt(minLength, maxLength + 1)) { alphabet[random.nextInt(alphabet.length)] }.concatToString()
    }

    private companion object {
        const val SEEDS = 500
    }
}
