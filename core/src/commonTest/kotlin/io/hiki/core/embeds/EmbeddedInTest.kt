package io.hiki.core.embeds

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals

/** docs/embeds.md §6.2 "Embedded in" and the §3.3 gutter bracket. */
class EmbeddedInTest {
    private fun id(prefix: String, number: Int) = "00000000-0000-7000-$prefix-" + number.toString(16).padStart(12, '0')

    private val source = PageId(id("8000", 1))
    private val weekly = PageId(id("8000", 2))
    private val roadmap = PageId(id("8000", 3))
    private val elsewhere = PageId(id("8000", 4))

    private fun blockId(number: Int) = BlockId(id("b000", number))

    private fun block(number: Int, position: String, pageId: PageId = source, text: String = "block $number", deleted: Boolean = false) =
        Block(blockId(number), pageId, FractionalIndex(position), text, deleted = deleted)

    private val sourceBlocks = (0..6).map { block(it, "a$it") }

    private fun embedText(pageId: PageId, range: BlockRange) = EmbedConfigCodec.render(EmbedConfig(EmbedSource.of(pageId, range)))

    private val firstEmbed = BlockRange.ofSelection(sourceBlocks, 1, 3)
    private val secondEmbed = BlockRange.ofSelection(sourceBlocks, 2, 4)

    private val hosts = listOf(
        block(20, "a0", weekly, embedText(source, firstEmbed)),
        block(21, "a1", roadmap, embedText(source, secondEmbed)),
        block(22, "a2", roadmap, embedText(elsewhere, BlockRange.WHOLE_PAGE)),
        block(23, "a3", roadmap, embedText(source, BlockRange.WHOLE_PAGE), deleted = true),
        block(24, "a4", roadmap, "```hiki-embed\n{broken}\n```"),
        block(25, "a5", roadmap, "plain"),
    )

    @Test
    fun theIndexMapsSourcePagesToLiveEmbedBlocks() {
        val index = EmbeddedIn.index(sourceBlocks + hosts)
        assertEquals(setOf(source, elsewhere), index.keys)
        assertEquals(
            listOf(
                EmbedReference(weekly, blockId(20), EmbedSource.Range(source, firstEmbed)),
                EmbedReference(roadmap, blockId(21), EmbedSource.Range(source, secondEmbed)),
            ),
            index[source],
        )
        assertEquals(listOf(EmbedReference(roadmap, blockId(22), EmbedSource.WholePage(elsewhere))), index[elsewhere])
        assertEquals(index, EmbeddedIn.index((sourceBlocks + hosts).asSequence()))
    }

    @Test
    fun bracketsSplitWhereTheCoveringEmbedsChange() {
        val references = EmbeddedIn.index(hosts).getValue(source)
        val brackets = EmbeddedIn.bracketRanges(sourceBlocks, references)
        assertEquals(
            listOf(
                EmbedBracket(blockId(1), blockId(1), listOf(weekly)),
                EmbedBracket(blockId(2), blockId(3), listOf(weekly, roadmap)),
                EmbedBracket(blockId(4), blockId(4), listOf(roadmap)),
            ),
            brackets,
        )
    }

    @Test
    fun bracketsFollowTheLiveBlocksAndIgnoreOtherPages() {
        val references = listOf(EmbedReference(weekly, blockId(20), EmbedSource.Range(source, firstEmbed)))
        val withChanges = sourceBlocks.map { if (it.id == blockId(1)) it.copy(deleted = true) else it } + block(9, "a3V")
        assertEquals(listOf(EmbedBracket(blockId(2), blockId(9), listOf(weekly))), EmbeddedIn.bracketRanges(withChanges.shuffled(), references))
        val whole = listOf(EmbedReference(weekly, blockId(20), EmbedSource.WholePage(source)), EmbedReference(roadmap, blockId(22), EmbedSource.WholePage(elsewhere)))
        assertEquals(listOf(EmbedBracket(blockId(0), blockId(6), listOf(weekly))), EmbeddedIn.bracketRanges(sourceBlocks, whole))
        assertEquals(emptyList(), EmbeddedIn.bracketRanges(sourceBlocks, emptyList()))
        assertEquals(emptyList(), EmbeddedIn.bracketRanges(emptyList(), whole))
    }
}
