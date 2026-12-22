package io.hiki.app.embeds

import io.hiki.app.export.ExportOptions
import io.hiki.app.export.ExportPageBuilder
import io.hiki.app.publish.ExportPublishGatherer
import io.hiki.app.publish.PublishScope
import io.hiki.core.export.ExportBlock
import io.hiki.core.model.PageId
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Export and publish of a page with embeds (docs/embeds.md §6.3): inlined, marked on request, "Not published" on a site. */
class EmbedExportTest {
    private val fixture = EmbedFixture("embed-export")

    @AfterTest
    fun cleanUp() = fixture.close()

    private val hidden = PageId.generate()

    private fun openHost() {
        fixture.open { source -> listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3), "After", EmbedFixture.wholePageText(hidden)) }
    }

    private fun texts(options: ExportOptions = ExportOptions()): List<String> = runBlocking {
        ExportPageBuilder(fixture.store.stateView, null, null).build(fixture.hostId, options).blocks.map { (it as ExportBlock.Text).markdown }
    }

    @Test
    fun anExportInlinesTheEmbeddedBlocksWithoutAMarker() {
        openHost()
        // The hidden page's embed exports nothing (this device holds none of its rows: no access).
        assertEquals(listOf("Notes") + fixture.sourceTexts.subList(1, 4) + "After", texts())
    }

    @Test
    fun markEmbeddedContentAddsAFromLine() {
        openHost()
        val marked = texts(ExportOptions(markEmbeddedContent = true))
        assertEquals("> From [Release notes](hiki:page/${fixture.sourceId.value})", marked[1])
        assertEquals(fixture.sourceTexts.subList(1, 4), marked.subList(2, 5))
    }

    @Test
    fun publishingInlinesOnlySourcesOfTheSite() {
        openHost()
        val alone = texts(ExportOptions(publishedPages = setOf(fixture.hostId)))
        assertEquals(listOf("Notes", "[Not published](hiki:page/${fixture.sourceId.value} \"custom\")", "After", "[Not published](hiki:page/${hidden.value} \"custom\")"), alone)
        val withSource = texts(ExportOptions(publishedPages = setOf(fixture.hostId, fixture.sourceId)))
        assertEquals(listOf("Notes") + fixture.sourceTexts.subList(1, 4) + "After" + "[Not published](hiki:page/${hidden.value} \"custom\")", withSource)
    }

    @Test
    fun theGathererListsEmbeddedPagesOutsideTheSite() {
        openHost()
        val builder = ExportPageBuilder(fixture.store.stateView, null, null)
        val site = runBlocking { ExportPublishGatherer(builder, fixture.store.stateView, null, "Team").gather(fixture.hostId.value, PublishScope.Page, propertiesShown = false) }
        assertEquals(listOf(fixture.sourceId.value, hidden.value), site.unpublishedEmbeds.map { it.pageId })
        assertEquals("Release notes", site.unpublishedEmbeds[0].title)
        assertNull(site.unpublishedEmbeds[1].title, "a page this device can't open is counted, not named")
    }
}
