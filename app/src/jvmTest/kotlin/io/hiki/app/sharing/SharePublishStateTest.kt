package io.hiki.app.sharing

import io.hiki.app.publish.PublishAvailability
import io.hiki.app.publish.PublishRole
import io.hiki.app.publish.PublishScope
import io.hiki.app.publish.StubPublishBackend
import io.hiki.app.publish.nextLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Publish tab's state (docs/publish.md §1) over the TEMPORARY StubPublishBackend: no Compose here. */
class SharePublishStateTest {
    private val now = 1_764_300_000_000L

    private fun publishState(backend: StubPublishBackend = StubPublishBackend(now = { now }), host: RecordingShareHost = RecordingShareHost()): SharePublishState =
        SharePublishState(backend, "p-docs", "Hiki docs", host, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), now = { now }, slugCheckDelayMillis = 0)
            .also { it.ensureLoaded() }

    @Test
    fun thePublishedSiteShowsItsLiveVersionAndChanges() {
        val publish = publishState()
        assertTrue(publish.published)
        assertEquals("v2.3", publish.liveVersion?.label)
        assertEquals(12, publish.changeCount)
        assertEquals(PublishMode.Status, publish.mode)
        assertEquals(listOf(PublishScope.Page, PublishScope.PageAndSubpages, PublishScope.Workspace), publish.scopes)
    }

    @Test
    fun aNeverPublishedPageOpensOnTheFormWithV1() {
        val publish = publishState(StubPublishBackend(seedPublished = false, now = { now }))
        assertTrue(publish.firstPublish)
        assertEquals(PublishMode.Form, publish.mode)
        val form = assertNotNull(publish.draft)
        assertEquals("v1.0", form.label)
        assertEquals(PublishScope.PageAndSubpages, form.scope)
        assertFalse(form.propertiesShown, "properties hidden by default")
        assertFalse(form.listed, "List in search engines off by default")
        publish.cancelForm()
        assertEquals(PublishMode.Form, publish.mode, "a first publish has no Back")
    }

    @Test
    fun theUpdateFormFillsInTheNextNumberAndRefusesDuplicates() {
        val publish = publishState()
        publish.startForm()
        val form = assertNotNull(publish.draft)
        assertEquals("v2.4", form.label)
        assertNull(publish.labelError(form.label))
        publish.setLabel("V2.2")
        assertEquals("V2.2 is already a version", publish.labelError(form.label))
        assertTrue(publish.formInvalid)
        publish.setLabel("a".repeat(MAX_VERSION_LABEL + 1))
        assertEquals("Use at most 24 characters", publish.labelError(form.label))
        publish.setLabel("")
        assertFalse(publish.formInvalid, "the label is optional")
        assertNotNull(publish.preflight, "Before you publish loads with the form")
    }

    @Test
    fun theAddressIsCheckedLocallyAndByTheServer() {
        val publish = publishState()
        publish.startForm()
        val form = assertNotNull(publish.draft)
        publish.toggleSlugEditing()
        assertTrue(form.slugEditing)
        publish.setSlug("")
        assertEquals("Enter an address", publish.slugError(form))
        publish.setSlug("Hiki Docs")
        assertEquals("Use a–z, 0–9 and hyphens", publish.slugError(form))
        publish.setSlug("docs")
        assertEquals("hronopik.de/p/docs is taken", publish.slugError(form))
        publish.toggleSlugEditing()
        assertTrue(form.slugEditing, "Done is refused while the address is taken")
        publish.setSlug("hiki-handbook")
        assertNull(publish.slugError(form))
        publish.toggleSlugEditing()
        assertFalse(form.slugEditing)
    }

    @Test
    fun publishingAnUpdateMakesItLiveAndShowsTheVersions() {
        val host = RecordingShareHost()
        val publish = publishState(host = host)
        publish.startForm()
        publish.draft!!.note = "Publishing"
        publish.publish()
        assertEquals(PublishMode.Status, publish.mode)
        assertEquals("v2.4", publish.liveVersion?.label)
        assertEquals(0, publish.changeCount)
        assertEquals(PublishSide.Versions, publish.side)
        assertEquals("Published v2.4" to "View live", host.snackbars.last())
    }

    @Test
    fun aTakenAddressReopensTheField() {
        val backend = StubPublishBackend(now = { now })
        val publish = publishState(backend)
        publish.startForm()
        backend.takenSlugs += "hiki-docs-2"
        publish.draft!!.slug = "hiki-docs-2"
        publish.publish()
        val form = assertNotNull(publish.draft)
        assertTrue(form.slugEditing)
        assertEquals("hronopik.de/p/hiki-docs-2 is taken", publish.slugError(form))
    }

    @Test
    fun listingAppliesAtOnceWithUndo() {
        val backend = StubPublishBackend(now = { now })
        val host = RecordingShareHost()
        val publish = publishState(backend, host)
        publish.toggleListed()
        assertEquals(true, publish.tab?.publication?.listed)
        assertEquals("Search engines may list the site now" to "Undo", host.snackbars.last())
        host.useActions = true
        publish.toggleListed()
        assertEquals(true, publish.tab?.publication?.listed, "Undo puts it back")
    }

    /** Publishing off: listing can't go on (it widens exposure), but a listed site can still be unlisted, without Undo. */
    @Test
    fun listingOnlyGoesOffWhilePublishingIsOff() {
        val backend = StubPublishBackend(now = { now })
        val host = RecordingShareHost()
        val publish = publishState(backend, host)
        backend.availability = PublishAvailability.Off("workspaceOff")
        runBlocking { publish.reload() }
        assertTrue(publish.listingLocked)
        publish.toggleListed()
        assertEquals(false, publish.tab?.publication?.listed)
        assertTrue(host.snackbars.isEmpty(), "nothing was asked of the server")

        backend.availability = PublishAvailability.Available
        runBlocking { publish.reload() }
        publish.toggleListed()
        assertEquals(true, publish.tab?.publication?.listed)
        backend.availability = PublishAvailability.Off("serverOff")
        runBlocking { publish.reload() }
        assertFalse(publish.listingLocked, "a listed site can be switched off")
        host.useActions = true
        publish.toggleListed()
        assertEquals(false, publish.tab?.publication?.listed)
        assertEquals("The site asks search engines not to list it" to null, host.snackbars.last(), "no Undo: it would list the site again")
        assertTrue(publish.listingLocked)
    }

    /** Publishing off: Full can still manage (take down) but not publish; rollback asks nothing and changes nothing. */
    @Test
    fun publishingOffKeepsManagingButNotRollback() {
        val backend = StubPublishBackend(role = PublishRole.Full, availability = PublishAvailability.Off("workspaceOff"), now = { now })
        val publish = publishState(backend)
        assertTrue(publish.canManage)
        assertFalse(publish.canPublish)
        val older = publish.tab!!.versions.first { it.label == "v2.2" }
        publish.askMakeLive(older)
        assertNull(publish.dialog)
        assertEquals("v2.3", publish.liveVersion?.label)
        publish.askUnpublish()
        publish.confirmUnpublish()
        assertFalse(publish.published)
        assertFalse(publishState(StubPublishBackend(role = PublishRole.ReadOnly, now = { now })).canManage)
    }

    @Test
    fun propertiesChangeWithTheNextUpdate() {
        val publish = publishState()
        publish.toggleProperties()
        assertTrue(publish.propertiesShown)
        assertTrue(publish.propertiesPending)
        publish.startForm()
        assertTrue(publish.draft!!.propertiesShown, "the form takes the pending value")
    }

    @Test
    fun unpublishAsksFirstAndKeepsTheVersions() {
        val host = RecordingShareHost()
        val publish = publishState(host = host)
        publish.askUnpublish()
        assertEquals(PublishDialog.Unpublish, publish.dialog)
        publish.confirmUnpublish()
        assertNull(publish.dialog)
        assertFalse(publish.published)
        assertEquals(4, publish.tab?.versions?.size)
        assertEquals("Unpublished" to null, host.snackbars.last())
    }

    @Test
    fun makeLiveAgainConfirmsAndCanBeUndone() {
        val host = RecordingShareHost()
        val publish = publishState(host = host)
        val older = publish.tab!!.versions.first { it.label == "v2.2" }
        publish.askMakeLive(older)
        assertEquals(PublishDialog.MakeLive(older), publish.dialog)
        publish.confirmMakeLive(older)
        assertEquals("v2.2", publish.liveVersion?.label)
        assertEquals("v2.2 is live" to "Undo", host.snackbars.last())

        host.useActions = true
        val again = publish.tab!!.versions.first { it.label == "v2.1" }
        publish.askMakeLive(again)
        publish.confirmMakeLive(again)
        assertEquals("v2.2", publish.liveVersion?.label, "Undo goes back to the version live before")
    }

    @Test
    fun deletingAVersionHappensAtOnceWithUndo() {
        val host = RecordingShareHost()
        val publish = publishState(host = host)
        val oldest = publish.tab!!.versions.last()
        publish.deleteVersion(oldest)
        assertEquals(3, publish.tab?.versions?.size)
        assertEquals("Deleted v1.0" to "Undo", host.snackbars.last())
        host.useActions = true
        publish.deleteVersion(publish.tab!!.versions.last())
        assertEquals(3, publish.tab?.versions?.size, "Undo restores it")
    }

    @Test
    fun canEditSeesTheSiteButCantPublish() {
        val publish = publishState(StubPublishBackend(role = PublishRole.ReadOnly, now = { now }))
        assertTrue(publish.published)
        assertFalse(publish.canPublish)
        publish.startForm()
        assertEquals(PublishMode.Status, publish.mode)
    }

    @Test
    fun allowPublishingOffExplainsWhy() {
        val publish = publishState(StubPublishBackend(availability = PublishAvailability.Off("workspaceOff"), seedPublished = false, now = { now }))
        assertFalse(publish.canPublish)
        assertEquals(PublishMode.Status, publish.mode, "no form when publishing is off")
        val (headline, line) = publishOffText("workspaceOff", "Ontic Labs", null)
        assertEquals("Publishing is off", headline)
        assertTrue("Allow publishing" in line)
        assertTrue("on this computer" in publishOffText("localOnly", "Notes", null).second)
    }

    @Test
    fun changingTheScopeReloadsTheChecks() {
        val backend = StubPublishBackend(now = { now })
        val publish = publishState(backend)
        publish.startForm()
        assertEquals(2, publish.preflight?.unpublishedLinks?.size)
        publish.setScope(PublishScope.Page)
        assertEquals(1, publish.preflight?.pageCount)
        assertEquals(2, backend.calls.count { it == "preflight" })
    }

    @Test
    fun theDiffLoadsIntoItsDialog() {
        val publish = publishState()
        val change = publish.tab!!.changes.first { it.title == "Keyboard shortcuts" }
        publish.openDiff(change)
        val dialog = publish.dialog as PublishDialog.Diff
        assertEquals("Title: Shortcuts", dialog.diff?.lines?.first()?.text)
        assertEquals("Renamed from Shortcuts · 4 h ago by Lea", changeSupport(change, publish::ago))
    }

    @Test
    fun theShareDialogShowsPublishOnlyWithABackend() = runBlocking {
        val withPublish = ShareDialogState(
            StubShareBackend(), budgetPage, RecordingShareHost(), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), stubTitles::get,
            publishBackend = StubPublishBackend(now = { now }),
        )
        withPublish.selectTab(ShareTab.Links)
        withPublish.selectTab(ShareTab.Publish)
        assertEquals(ShareTab.Publish, withPublish.tab)
        assertEquals(ShareTab.Links, withPublish.lastShareTab)
        assertNotNull(withPublish.publish?.tab, "the tab loads when first shown")
        val without = stubDialogState()
        without.selectTab(ShareTab.Publish)
        assertEquals(ShareTab.People, without.tab)
    }

    /** A host that opens pages, recording them. */
    private class PageOpeningHost : ShareDialogHost by RecordingShareHost() {
        val opened = mutableListOf<String>()
        override val opensPages: Boolean get() = true
        override fun openPage(pageId: String) {
            opened += pageId
        }
    }

    @Test
    fun theDiffOpensItsPageWhenTheAppCan() {
        val host = PageOpeningHost()
        val publish = SharePublishState(StubPublishBackend(now = { now }), "p-docs", "Hiki docs", host, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), now = { now })
            .also { it.ensureLoaded() }
        val edited = publish.tab!!.changes.first { it.title == "Installation" }
        val trashed = publish.tab!!.changes.first { it.title == "Legacy import" }
        assertTrue(publish.canOpen(edited))
        assertFalse(publish.canOpen(trashed), "a trashed page can't be opened")
        publish.openDiff(edited)
        publish.openPage(edited)
        assertNull(publish.dialog)
        assertEquals(listOf("p-install"), host.opened)
        assertFalse(publishState().canOpen(edited), "hidden when the app doesn't open pages")
    }

    @Test
    fun aFirstPublishSendsTheSiteNameAndLanguage() {
        val backend = StubPublishBackend(seedPublished = false, now = { now })
        val publish = publishState(backend)
        val form = assertNotNull(publish.draft)
        assertEquals("Hiki docs", form.site.name, "the root page's title by default")
        assertEquals("en", form.site.language, "the publisher's app language by default")
        form.site.name = " "
        assertTrue(publish.formInvalid, "a site needs a name")
        form.site.name = "Hiki handbook"
        form.site.language = "de"
        publish.publish()
        assertEquals("Hiki handbook", publish.tab?.publication?.siteName)
        assertEquals("de", publish.tab?.publication?.language)
    }

    @Test
    fun thePublishedSiteChangesNameAndLanguageWithTheNextUpdate() {
        val host = RecordingShareHost()
        val publish = publishState(host = host)
        publish.editSite()
        val dialog = publish.dialog as PublishDialog.EditSite
        dialog.site.name = ""
        publish.saveSite(dialog.site)
        assertEquals(dialog, publish.dialog, "Save is refused without a name")
        dialog.site.name = "Hiki handbook"
        dialog.site.language = "fr"
        publish.saveSite(dialog.site)
        assertNull(publish.dialog)
        assertTrue(publish.sitePending)
        assertEquals("Hiki handbook", publish.siteName)
        assertEquals("Hiki docs", publish.tab?.publication?.siteName, "not applied until the update")
        assertEquals("The site name and language change with the next update" to null, host.snackbars.last())
        publish.startForm()
        assertEquals("fr", publish.draft!!.site.language, "the update form takes the pending values")
        publish.publish()
        assertEquals("Hiki handbook", publish.tab?.publication?.siteName)
        assertFalse(publish.sitePending)
        assertEquals("French", languageName("fr"))
        assertEquals("German (de-AT)", languageName("de-AT"))
        assertEquals("eo", languageName("eo"))
    }

    @Test
    fun nextLabels() {
        assertEquals("v1.0", nextLabel(null))
        assertEquals("v2.4", nextLabel("v2.3"))
        assertEquals("v2.4", nextLabel("2.3.1"))
        assertEquals("", nextLabel("Beta 3"))
    }
}
