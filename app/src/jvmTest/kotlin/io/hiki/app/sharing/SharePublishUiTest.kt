package io.hiki.app.sharing

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.publish.PublishAvailability
import io.hiki.app.publish.PublishRole
import io.hiki.app.publish.StubPublishBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Publish tab in the share dialog (docs/publish.md §1): where it lives on each layout, the Links zone's Published
 * row, the published state, the form, the versions menu and the confirmations, over the TEMPORARY StubPublishBackend.
 */
@OptIn(ExperimentalTestApi::class)
class SharePublishUiTest {
    private val now = StubShareBackend.NOW

    private fun publishDialogState(publishBackend: StubPublishBackend = StubPublishBackend(now = { now }), host: RecordingShareHost = RecordingShareHost()): ShareDialogState =
        ShareDialogState(
            backend = StubShareBackend(),
            page = budgetPage,
            host = host,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            titleOf = stubTitles::get,
            now = { now },
            publishBackend = publishBackend,
        ).also { it.load() }

    private fun ComposeUiTest.show(state: ShareDialogState) {
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
    }

    private fun ComposeUiTest.exists(tag: String): Boolean = onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun splitPutsPublishNextToThePageAndKeepsTheCardInPlace() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = publishDialogState()
        show(state)
        assertTrue(exists("share-tab-share") && exists("share-tab-publish"), "People and links | Publish beside the page")
        val cardBefore = boundsOf("share-card")
        val topBefore = boundsOf("share-top-zone")
        onNodeWithTag("share-tab-publish").performClick()
        waitForIdle()
        assertEquals(ShareTab.Publish, state.tab)
        assertTrue(exists("publish-zone") && exists("publish-side-zone"))
        assertTrue(!exists("share-people-zone"), "the people zone faded out")
        val cardAfter = boundsOf("share-card")
        assertEquals(cardBefore.top, cardAfter.top, "the card's top edge stays")
        assertEquals(cardBefore.width, cardAfter.width, "the card keeps its width")
        assertEquals(topBefore.height, boundsOf("share-top-zone").height, "the top zone doesn't change")
        onNodeWithTag("publish-live-row").assertTextContains("Published · v2.3", substring = true)
        onNodeWithTag("share-tab-share").performClick()
        waitForIdle()
        assertTrue(exists("share-people-zone") && exists("share-links-zone"))
    }

    @Test
    fun stackedAndPhoneShowPeopleLinksPublish() {
        for (width in listOf(760, 400)) runDesktopComposeUiTest(width = width, height = 900) {
            val state = publishDialogState()
            show(state)
            assertTrue(exists("share-tab-people") && exists("share-tab-links") && exists("share-tab-publish"), "three segments at $width")
            onNodeWithTag("share-tab-publish").performClick()
            waitForIdle()
            assertTrue(exists("publish-zone"), "the Publish view at $width")
            assertTrue(exists("publish-side-changes"), "Changes | Versions under the site at $width")
        }
    }

    @Test
    fun theLinksZoneLeadsToThePublishTab() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = publishDialogState()
        show(state)
        onNodeWithTag("share-published-row").assertTextContains("Published · v2.3", substring = true)
        onNodeWithTag("share-published-row").performClick()
        waitForIdle()
        assertEquals(ShareTab.Publish, state.tab)
    }

    @Test
    fun unpublishAsksFirst() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val host = RecordingShareHost()
        val state = publishDialogState(host = host)
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        onNodeWithTag("publish-unpublish").performClick()
        waitForIdle()
        assertTrue(exists("publish-unpublish-dialog"))
        onNodeWithText("Unpublish Budget?", useUnmergedTree = true).assertExists()
        onNodeWithTag("publish-unpublish-confirm").performClick()
        waitForIdle()
        assertTrue(exists("publish-not-published"))
        assertTrue(exists("publish-again"), "Publish again, the versions are kept")
    }

    @Test
    fun theVersionsMenuOffersMakeLiveAndDelete() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = publishDialogState()
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        onNodeWithTag("publish-side-versions").performClick()
        waitForIdle()
        onNodeWithTag("publish-version-ver-v2.2").performClick()
        waitForIdle()
        assertTrue(exists("publish-version-view") && exists("publish-version-copy") && exists("publish-version-make-live") && exists("publish-version-delete"))
        onNodeWithTag("publish-version-make-live").performClick()
        waitForIdle()
        assertTrue(exists("publish-make-live-dialog"))
        onNodeWithTag("publish-make-live-confirm").performClick()
        waitForIdle()
        assertEquals("v2.2", state.publish?.liveVersion?.label)
    }

    @Test
    fun theUpdateFormPublishesTheNextNumber() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val host = RecordingShareHost()
        val state = publishDialogState(host = host)
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        onNodeWithTag("publish-update").performClick()
        waitForIdle()
        assertTrue(exists("publish-form") && exists("publish-form-back"))
        assertTrue(exists("publish-check-links") && exists("publish-check-alt"), "Before you publish: links and alt text")
        onNodeWithTag("publish-submit").assertIsEnabled().assertTextContains("Publish v2.4", substring = true)
        onNodeWithTag("publish-submit").performClick()
        waitForIdle()
        assertTrue(exists("publish-status"))
        assertEquals("Published v2.4" to "View live", host.snackbars.last())
    }

    @Test
    fun aFirstPublishOpensOnTheForm() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = publishDialogState(StubPublishBackend(seedPublished = false, now = { now }))
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        assertTrue(exists("publish-form"))
        assertTrue(!exists("publish-form-back"), "no Back on a first publish")
        assertTrue(exists("publish-scope-Workspace"), "the whole workspace for Admins")
        assertTrue(exists("publish-pages"), "the pages of the scope beside the form")
        onNodeWithTag("publish-submit").assertTextContains("Publish v1.0", substring = true)
    }

    @Test
    fun canEditSeesTheSiteReadOnly() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = publishDialogState(StubPublishBackend(role = PublishRole.ReadOnly, now = { now }))
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        assertTrue(exists("publish-view-live"))
        assertTrue(!exists("publish-update") && !exists("publish-unpublish"))
        assertTrue(!exists("publish-scope-Workspace") && !exists("publish-listed"), "no switches, tags instead")
    }

    @Test
    fun theSiteRowEditsNameAndLanguage() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = publishDialogState()
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        onNodeWithTag("publish-site-row").assertTextContains("Hiki docs", substring = true).performClick()
        waitForIdle()
        assertTrue(exists("publish-site-dialog"))
        onNodeWithTag("publish-site-language").performClick()
        waitForIdle()
        onNodeWithTag("publish-language-de").performClick()
        waitForIdle()
        onNodeWithTag("publish-site-save").performClick()
        waitForIdle()
        assertEquals("de", state.publish?.siteLanguage)
        onNodeWithTag("publish-site-row").assertTextContains("Changes with the next update", substring = true)
    }

    @Test
    fun whatsNewGrowsAndTheDiffOpensThePage() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val opened = mutableListOf<String>()
        val host = object : ShareDialogHost by RecordingShareHost() {
            override val opensPages: Boolean get() = true
            override fun openPage(pageId: String) {
                opened += pageId
            }
        }
        val state = ShareDialogState(
            StubShareBackend(), budgetPage, host, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), stubTitles::get,
            now = { now }, publishBackend = StubPublishBackend(now = { now }),
        ).also { it.load() }
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        onNodeWithTag("publish-change-p-install").performClick()
        waitForIdle()
        onNodeWithTag("publish-diff-open").performClick()
        waitForIdle()
        assertEquals(listOf("p-install"), opened)
        assertTrue(!exists("publish-diff-dialog"))

        onNodeWithTag("publish-update").performClick()
        waitForIdle()
        assertTrue(exists("publish-site-fields"), "the form's Site group")
        val twoRows = boundsOf("publish-note").height
        state.publish!!.draft!!.note = "One\nTwo\nThree\nFour"
        waitForIdle()
        val fourRows = boundsOf("publish-note").height
        assertTrue(fourRows > twoRows, "What's new grows with its text ($twoRows → $fourRows)")
    }

    @Test
    fun publishingOffExplainsWhy() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = publishDialogState(StubPublishBackend(availability = PublishAvailability.Off("workspaceOff"), seedPublished = false, now = { now }))
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        assertTrue(exists("publish-off"))
        onNodeWithText("Publishing is off", useUnmergedTree = true).assertExists()
        assertTrue(!exists("publish-off-settings"), "no button without a host that opens Settings")
    }

    /**
     * Publishing off with a site already published: "List in search engines" shows, disabled with the reason while the
     * site is unlisted; a listed site can still be switched off (never back on).
     */
    @Test
    fun listingOnlyGoesOffWhilePublishingIsOff() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val backend = StubPublishBackend(availability = PublishAvailability.Off("workspaceOff"), now = { now })
        val state = publishDialogState(backend)
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        assertTrue(exists("publish-off"))
        onNodeWithText("Publishing is off here, so listing can't be turned on.", substring = true).assertExists()
        onNodeWithTag("publish-listed").performClick()
        waitForIdle()
        assertEquals(false, state.publish!!.tab?.publication?.listed, "a disabled switch doesn't list the site")
        assertTrue(!exists("publish-properties"), "Properties waits for an update: read-only while off")

        backend.availability = PublishAvailability.Available
        kotlinx.coroutines.runBlocking { state.publish!!.reload() }
        state.publish!!.toggleListed()
        backend.availability = PublishAvailability.Off("workspaceOff")
        kotlinx.coroutines.runBlocking { state.publish!!.reload() }
        waitForIdle()
        onNodeWithTag("publish-listed").assertIsEnabled().assertTextContains("Google and others list these pages", substring = true)
        onNodeWithTag("publish-listed").performClick()
        waitForIdle()
        assertEquals(false, state.publish!!.tab?.publication?.listed)
        onNodeWithText("Publishing is off here, so listing can't be turned on.", substring = true).assertExists()
    }

    /**
     * Taking things down is always possible: while publishing is off, Full access still unpublishes (with its confirm
     * dialog) and deletes versions (with Undo), but there's no Publish update, no Changes and no rollback.
     */
    @Test
    fun takingDownStaysPossibleWhilePublishingIsOff() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val host = RecordingShareHost()
        val backend = StubPublishBackend(role = PublishRole.Full, availability = PublishAvailability.Off("organizationOff"), now = { now })
        val state = publishDialogState(backend, host)
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        assertTrue(exists("publish-off") && exists("publish-unpublish") && exists("publish-view-live"))
        assertTrue(!exists("publish-update"), "no Publish update while off")
        assertTrue(exists("publish-side-versions-head") && !exists("publish-side-changes"), "versions only, no Changes")

        val before = state.publish!!.tab!!.versions.size
        onNodeWithTag("publish-version-ver-v2.2").performClick()
        waitForIdle()
        assertTrue(exists("publish-version-delete"))
        assertTrue(!exists("publish-version-make-live"), "no rollback while off")
        onNodeWithTag("publish-version-delete").performClick()
        waitForIdle()
        assertEquals(before - 1, state.publish!!.tab!!.versions.size)
        assertEquals("Deleted v2.2" to "Undo", host.snackbars.last())

        onNodeWithTag("publish-unpublish").performClick()
        waitForIdle()
        assertTrue(exists("publish-unpublish-dialog"))
        onNodeWithTag("publish-unpublish-confirm").performClick()
        waitForIdle()
        assertEquals(false, state.publish!!.published)
        assertEquals("Unpublished" to null, host.snackbars.last())
        assertTrue(exists("publish-off") && !exists("publish-unpublish") && !exists("publish-again"), "nothing to publish again while off")
    }

    /** Without Full access, publishing off leaves only View live: no Unpublish and no Delete version. */
    @Test
    fun readOnlyCantTakeDownWhilePublishingIsOff() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = publishDialogState(StubPublishBackend(role = PublishRole.ReadOnly, availability = PublishAvailability.Off("workspaceOff"), now = { now }))
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        assertTrue(exists("publish-view-live") && !exists("publish-unpublish"))
        onNodeWithTag("publish-version-ver-v2.2").performClick()
        waitForIdle()
        assertTrue(exists("publish-version-view") && !exists("publish-version-delete") && !exists("publish-version-make-live"))
    }

    /** The workspace's switch is off: "Open settings" points to Settings → General → Allow publishing. */
    @Test
    fun workspaceOffPointsToTheSetting() = runDesktopComposeUiTest(width = 1440, height = 900) {
        var opened = 0
        val state = publishDialogState(StubPublishBackend(availability = PublishAvailability.Off("workspaceOff"), seedPublished = false, now = { now }))
        state.onOpenPublishingSetting = { opened++ }
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        onNodeWithTag("publish-off-settings", useUnmergedTree = true).performClick()
        waitForIdle()
        assertEquals(1, opened)
    }

    /** Off at the organization: the switch in workspace settings can't help, so there's no button. */
    @Test
    fun organizationOffHasNoSettingsButton() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = publishDialogState(StubPublishBackend(availability = PublishAvailability.Off("organizationOff"), seedPublished = false, now = { now }))
        state.onOpenPublishingSetting = {}
        show(state)
        state.selectTab(ShareTab.Publish)
        waitForIdle()
        assertTrue(exists("publish-off"))
        assertTrue(!exists("publish-off-settings"))
    }
}
