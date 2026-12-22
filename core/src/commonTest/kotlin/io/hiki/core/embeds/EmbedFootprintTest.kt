package io.hiki.core.embeds

import io.hiki.core.access.AccessFixtures
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.FixtureAccessTree
import io.hiki.core.access.FootprintVerdict
import io.hiki.core.access.Refusal
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.Footprint
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.Need
import io.hiki.core.operations.ReaderFootprintView
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.text.BlockText
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** docs/embeds.md §4.2: writing an embed needs View on its source; hidden, missing and foreign pages refuse alike. */
class EmbedFootprintTest {
    private val position = FractionalIndex("a0")
    private val typist = io.hiki.core.model.DeviceId("00000000-0000-7000-d000-000000000001")
    private val host = AccessFixtures.page(1)
    private val source = AccessFixtures.page(2)
    private val hidden = AccessFixtures.page(3)
    private val missing = AccessFixtures.page(99)
    private val hostBlock = BlockId("00000000-0000-7000-b000-000000000001")
    private val newBlock = BlockId("00000000-0000-7000-b000-000000000002")
    private val sourceBlock = BlockId("00000000-0000-7000-b000-000000000003")

    private fun embedOf(pageId: PageId, range: BlockRange = BlockRange.WHOLE_PAGE) =
        EmbedConfigCodec.render(EmbedConfig(EmbedSource.of(pageId, range)))

    private fun viewWith(hostText: String) = ReaderFootprintView(
        InMemoryStateView(
            pages = listOf(Page(host, null, position, "Host"), Page(source, null, position, "Source"), Page(hidden, null, position, "Hidden")),
            blocks = listOf(Block(hostBlock, host, position, hostText), Block(sourceBlock, source, position, "source text")),
        ),
    )

    private fun edit(pageId: PageId) = Need.Page(pageId, AccessLevel.Edit)

    private fun view(pageId: PageId) = Need.Page(pageId, AccessLevel.View)

    /** The plain block's implicit state at version 0 (as a typist's device holds it). */
    private fun seed(text: String): BlockText = BlockText.seed(text, BlockTexts.seedVersionOf(0))

    @Test
    fun createAndEditNeedViewOnTheSource() = runTest {
        val footprintView = viewWith("text")
        assertEquals(Footprint(edit(host), view(source)), Change.BlockCreate(newBlock, host, position, embedOf(source)).footprint(footprintView))
        assertEquals(Footprint(edit(host), view(source)), Change.BlockEditText(hostBlock, embedOf(source), 0).footprint(footprintView))
        assertEquals(Footprint(edit(host)), Change.BlockCreate(newBlock, host, position, "```kotlin\nx\n```").footprint(footprintView))
        // An unreadable config names nothing (the block is a code block; nothing resolves from it).
        assertEquals(Footprint(edit(host)), Change.BlockCreate(newBlock, host, position, "```hiki-embed\n{}\n```").footprint(footprintView))
    }

    @Test
    fun aTextDeltaNeedsViewOnlyWhenItAddsOrChangesTheSource() = runTest {
        val plain = viewWith("text")
        val toEmbed = seed("text").diffToDelta(embedOf(source), typist)
        assertEquals(Footprint(edit(host), view(source)), Change.BlockTextDelta(hostBlock, toEmbed).footprint(plain))

        val embedded = embedOf(source)
        val onEmbed = viewWith(embedded)
        val trailing = seed(embedded).insert(typist, embedded.length, "\n")
        assertEquals(Footprint(edit(host)), Change.BlockTextDelta(hostBlock, trailing).footprint(onEmbed), "the same source adds nothing")
        val range = BlockRange(RangeBound(position, sourceBlock), null)
        val narrowed = seed(embedded).diffToDelta(embedOf(source, range), typist)
        assertEquals(Footprint(edit(host), view(source)), Change.BlockTextDelta(hostBlock, narrowed).footprint(onEmbed), "a new range")
        val repointed = seed(embedded).diffToDelta(embedOf(hidden), typist)
        assertEquals(Footprint(edit(host), view(hidden)), Change.BlockTextDelta(hostBlock, repointed).footprint(onEmbed), "a new page")
    }

    @Test
    fun hiddenMissingAndForeignSourcesRefuseAlikeAsNotFound() = runTest {
        val tree = FixtureAccessTree(parents = mapOf(host to null, source to null, hidden to null))
            .withEntry(host, AccessFixtures.ben, AccessLevel.Edit)
            .withEntry(source, AccessFixtures.ben, AccessLevel.View)
        val guest = AccessPolicy(AccessFixtures.guest(AccessFixtures.ben), tree)
        val footprintView = viewWith("text")
        suspend fun verdict(pageId: PageId) = guest.check(Change.BlockCreate(newBlock, host, position, embedOf(pageId)).footprint(footprintView))

        assertEquals(FootprintVerdict.Allowed, verdict(source))
        val hiddenVerdict = assertIs<FootprintVerdict.Refused>(verdict(hidden))
        // A page of another workspace doesn't exist in this one: missing, like any unknown id.
        val missingVerdict = assertIs<FootprintVerdict.Refused>(verdict(missing))
        assertEquals(Refusal.NotFound, hiddenVerdict.refusal)
        assertEquals(hiddenVerdict.refusal, missingVerdict.refusal)
        // Even a workspace admin can't embed a page that isn't in the workspace.
        val admin = AccessPolicy(AccessFixtures.member(io.hiki.core.access.WorkspaceRole.Admin), tree)
        assertEquals(FootprintVerdict.Allowed, admin.check(Change.BlockCreate(newBlock, host, position, embedOf(hidden)).footprint(footprintView)))
        assertEquals(Refusal.NotFound, assertIs<FootprintVerdict.Refused>(admin.check(Change.BlockCreate(newBlock, host, position, embedOf(missing)).footprint(footprintView))).refusal)
    }

    @Test
    fun copyingBlocksNeedsNothingMoreForEmbeds() = runTest {
        assertEquals(Footprint(view(source), edit(host)), Change.PageCopyBlocks(source, host).footprint(viewWith("text")))
    }
}
