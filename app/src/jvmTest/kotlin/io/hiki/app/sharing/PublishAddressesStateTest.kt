package io.hiki.app.sharing

import io.hiki.app.publish.PathClash
import io.hiki.app.publish.PublishRole
import io.hiki.app.publish.PublishScope
import io.hiki.app.publish.StubPublishBackend
import io.hiki.app.publish.siteBaseOf
import io.hiki.app.settings.SettingsController
import io.hiki.app.settings.SettingsDestination
import io.hiki.app.settings.area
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

/**
 * Custom addresses and page addresses (docs/publish.md §11) in the Publish tab's state and Public site's, over the
 * TEMPORARY StubPublishBackend seeded with the mockup's `docs.onticlabs.io` (Protiki/publish/publish-addresses.html).
 */
class PublishAddressesStateTest {
    private val now = 1_764_300_000_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private class Host : ShareDialogHost {
        val snackbars = mutableListOf<String>()
        val openedSites = mutableListOf<String>()

        override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
            snackbars += message
            return false
        }

        override fun copyText(text: String) {}

        override fun viewAs(view: ViewAsSession) {}

        override val opensPublicSite: Boolean get() = true

        override fun openPublicSite(publicationId: String) {
            openedSites += publicationId
        }

        val openedPublishing = mutableListOf<String>()
        val openedAddresses = mutableListOf<String>()

        override fun openPublishingOf(pageId: String) {
            openedPublishing += pageId
        }

        override fun openAddress(address: String) {
            openedAddresses += address
        }
    }

    private fun backend(seedPublished: Boolean = true, role: PublishRole = PublishRole.Admin) =
        StubPublishBackend(now = { now }, seedPublished = seedPublished, role = role, customAddresses = true)

    private fun publishState(backend: StubPublishBackend, host: Host = Host(), pageId: String = "p-docs"): SharePublishState =
        SharePublishState(backend, pageId, "Hiki docs", host, scope, now = { now }, slugCheckDelayMillis = 0).also { it.ensureLoaded() }

    @Test
    fun withoutAGrantedAddressTheTabIsAsBefore() {
        val publish = publishState(StubPublishBackend(now = { now }, seedPublished = false))
        assertFalse(publish.choosesAddress)
        assertFalse(publish.pageAddressesShown)
        val form = assertNotNull(publish.draft)
        assertNull(form.addressId)
        assertEquals("hiki-docs", form.slug)
    }

    @Test
    fun aNewSiteStartsOnTheAddressLastUsedAndLeavesTheTakenBareHost() {
        val publish = publishState(backend(seedPublished = false))
        assertTrue(publish.choosesAddress)
        val form = assertNotNull(publish.draft)
        assertEquals("a1", form.addressId)
        // API reference already opens at docs.onticlabs.io/: the form falls back to the title's address.
        assertEquals("hiki-docs", form.slug)
        assertNull(publish.pathError(form))
        assertEquals("Last used in Ontic Labs", publish.lastUsedNote(form, "Ontic Labs"))
        assertEquals("docs.onticlabs.io/hiki-docs/", publish.siteBase(form.addressId, form.slug))
        assertEquals("Sites at /, /changelog, /sdk", publish.addressDescription("a1"))
        assertEquals("The default address", publish.addressDescription(null))
    }

    @Test
    fun pathClashesNameWhatTheyClashWith() {
        val publish = publishState(backend(seedPublished = false))
        val form = assertNotNull(publish.draft)
        publish.setPath("changelog")
        assertEquals("`changelog` is already the address of the site Changelog", publish.pathError(form))
        publish.setPath("sdk/extra")
        assertEquals("`sdk/extra` overlaps the site SDK guide at `sdk`", publish.pathError(form))
        publish.setPath("authentication")
        assertEquals("`authentication` is already the address of the page Authentication (API reference)", publish.pathError(form))
        publish.setPath("")
        assertEquals("The site API reference already opens at `docs.onticlabs.io/`", publish.pathError(form))
        assertTrue(publish.formInvalid)
        publish.setPath("Bad Path")
        assertEquals("Use a–z, 0–9 and hyphens", publish.pathError(form))
        publish.setPath("labs/one")
        assertNull(publish.pathError(form))
        assertFalse(publish.formInvalid)
    }

    @Test
    fun switchingToTheDefaultAddressNeedsAPathAndKeepsATypedOne() {
        val publish = publishState(backend(seedPublished = false))
        val form = assertNotNull(publish.draft)
        publish.pickAddress(null)
        assertNull(form.addressId)
        assertEquals("hiki-docs", form.slug, "an untyped path follows the title on /p/")
        publish.setPath("")
        assertEquals("Enter a path: on hronopik.de/p/ every site has one", publish.pathError(form))
        publish.setPath("guides")
        publish.pickAddress("a1")
        assertEquals("guides", form.slug, "a typed path stays")
        assertEquals("a1", form.addressId)
    }

    @Test
    fun publishingAtAnAddressPutsTheSiteThere() = runBlocking {
        val backend = backend(seedPublished = false)
        val host = Host()
        val publish = publishState(backend, host)
        publish.setPath("one")
        publish.publish(embedsConfirmed = true)
        val publication = assertNotNull(publish.tab?.publication)
        assertEquals("a1", publication.addressId)
        assertEquals("one", publication.slug)
        assertEquals("https://docs.onticlabs.io/one/", publication.address)
        assertEquals("Published v1.0 at docs.onticlabs.io/one/", host.snackbars.last())
        val sites = assertNotNull((backend.publicSites() as ShareCall.Ok).value)
        assertEquals("a1", sites.lastUsedAddressId)
    }

    @Test
    fun anUpdateThatMovesTheSiteSaysTheOldAddressForwards() {
        val publish = publishState(backend())
        publish.startForm()
        val form = assertNotNull(publish.draft)
        assertNull(form.addressId, "the seeded site is on /p/")
        assertEquals("hiki-docs", form.slug)
        assertFalse(publish.siteMoves(form))
        publish.pickAddress("a1")
        // Its bare host is API reference's, so the path falls back to the title's address.
        assertEquals("hiki-docs", form.slug)
        assertTrue(publish.siteMoves(form))
    }

    @Test
    fun thisPageShowsItsAddressAndTheOthersAreOneRowAway() {
        val host = Host()
        val publish = publishState(backend(), host)
        assertTrue(publish.pageAddressesShown)
        val pages = assertNotNull(publish.pageAddresses.pages)
        assertEquals(7, publish.pageAddresses.subpageCount)
        assertEquals("hronopik.de/p/hiki-docs/", publish.currentSiteBase)
        publish.openAllPageAddresses()
        assertEquals(listOf(pages.publicationId), host.openedSites)
    }

    @Test
    fun aPageAddressEditedByHandIsPinnedAndTheOldOneForwards() {
        val host = Host()
        val publish = publishState(backend(), host)
        val editor = publish.pageAddresses
        val page = assertNotNull(editor.pageOf("p-start"))
        assertEquals("getting-started", page.path)
        editor.startEdit(page)
        editor.updateText("FAQ")
        assertEquals("`faq` is already the address of the page FAQ", editor.error(page))
        editor.updateText("bad address")
        assertEquals("Use a–z, 0–9 and hyphens", editor.error(page))
        editor.updateText("start")
        assertNull(editor.error(page))
        assertTrue(publish.formInvalid || publish.draft == null)
        editor.save(publish.currentSiteBase, published = true)
        val saved = assertNotNull(editor.pageOf("p-start"))
        assertEquals("start", saved.path)
        assertTrue(saved.pinned)
        assertEquals("hronopik.de/p/hiki-docs/getting-started", saved.formerAddress)
        assertNull(editor.editingPageId)
        assertEquals("hronopik.de/p/hiki-docs/getting-started now forwards to /start", host.snackbars.last())
        // Clearing it follows the title again.
        editor.startEdit(saved)
        editor.updateText("")
        editor.save(publish.currentSiteBase, published = true)
        val followed = assertNotNull(editor.pageOf("p-start"))
        assertEquals("getting-started", followed.path)
        assertFalse(followed.pinned)
    }

    /**
     * A page another page's site covers: saving its address changes the row and the "Published with" card's "readers
     * find it at" at once from the server's answer; the site's own address stays (it was `…/getting-started/start`).
     */
    @Test
    fun aCoveredPagesSavedAddressShowsAtOnceUnderTheSameSite() {
        val backend = backend()
        runBlocking { backend.publishTab("p-docs") } // seeds Hiki docs on /p/
        backend.coveredPages["p-start"] = "p-docs" to "Hiki docs"
        val host = Host()
        val publish = publishState(backend, host, pageId = "p-start")
        assertEquals("https://hronopik.de/p/hiki-docs/getting-started", publish.tab?.coveredBy?.pageAddress)
        assertEquals("hronopik.de/p/hiki-docs/", publish.currentSiteBase)
        val editor = publish.pageAddresses
        editor.startEdit(assertNotNull(editor.pageOf("p-start")))
        editor.updateText("start")
        editor.save(publish.currentSiteBase, published = true)
        assertEquals("start", editor.pageOf("p-start")?.path)
        assertEquals("hronopik.de/p/hiki-docs/", publish.currentSiteBase)
        assertEquals("https://hronopik.de/p/hiki-docs/start", publish.tab?.coveredBy?.pageAddress)
        // Cleared: it follows the title again, still below the same site.
        editor.startEdit(assertNotNull(editor.pageOf("p-start")))
        editor.updateText("")
        editor.save(publish.currentSiteBase, published = true)
        assertEquals("hronopik.de/p/hiki-docs/", publish.currentSiteBase)
        assertEquals("https://hronopik.de/p/hiki-docs/getting-started", publish.tab?.coveredBy?.pageAddress)
        // People and links says it's published with the site, not "Publish".
        assertEquals(PublishedLinksRowText("Published with Hiki docs · v2.3", "Everyone, no account · a frozen copy", live = true), publish.linksRow)
    }

    @Test
    fun theCoveringSitesAddressComesFromThePageAddressAndItsPath() {
        assertEquals("wiki.localhost/", coveringSiteBase("https://wiki.localhost/first-project", "first-project"))
        assertEquals("localhost:18760/p/projects/", coveringSiteBase("http://localhost:18760/p/projects/intro", "intro"))
        assertEquals("wiki.localhost/labs/", coveringSiteBase("https://wiki.localhost/labs/one/results", "one/results"))
        assertEquals("wiki.localhost/intro/", coveringSiteBase("https://wiki.localhost/intro", ""), "no path known: the address itself")
    }

    @Test
    fun theLastUsedNoteSpeaksOnlyOfTheChosenAddress() {
        val publish = publishState(backend(seedPublished = false))
        val form = assertNotNull(publish.draft)
        assertEquals("Last used in Ontic Labs", publish.lastUsedNote(form, "Ontic Labs"))
        publish.pickAddress(null)
        assertNull(publish.lastUsedNote(form, "Ontic Labs"), "nothing about docs.onticlabs.io under the default address")
    }

    @Test
    fun aPublishedSitesAddressChangesWithTheNextUpdate() {
        val publish = publishState(backend())
        assertTrue(publish.canChangeAddress)
        publish.changeAddress()
        assertEquals(PublishMode.Form, publish.mode)
        val form = assertNotNull(publish.draft)
        assertNull(form.addressId)
        assertNull(publish.siteMovesNote(form))
        publish.pickAddress("a1")
        assertEquals("The old address `https://hronopik.de/p/hiki-docs/` and its pages forward to the new one.", publish.siteMovesNote(form))
        // Without a custom address, Change opens the update form with the /p/ field open.
        val plain = publishState(StubPublishBackend(now = { now }))
        plain.changeAddress()
        assertEquals(true, plain.draft?.slugEditing)
        // Can edit: no Change.
        assertFalse(publishState(backend(role = PublishRole.ReadOnly)).canChangeAddress)
    }

    @Test
    fun theDefaultAddressUsesTheServersSchemeAndCustomAddressesHttps() {
        val publish = publishState(StubPublishBackend(now = { now }, seedPublished = false, customAddresses = true, scheme = "http"))
        assertEquals("http://hronopik.de/p/hiki-docs/", publish.siteUrl(null, "hiki-docs"))
        assertEquals("https://docs.onticlabs.io/one/", publish.siteUrl("a1", "one"))
        assertEquals("http", io.hiki.app.publish.HttpPublishBackend.schemeOf("http://localhost:18760"))
        assertEquals("https", io.hiki.app.publish.HttpPublishBackend.schemeOf(""))
    }

    private fun scopedState(backend: StubPublishBackend, host: Host = Host()): SharePublishState =
        SharePublishState(backend, "p-docs", "Hiki docs", host, scope, now = { now }, slugCheckDelayMillis = 0, workspaceName = { "Ontic Labs" }).also { it.ensureLoaded() }

    /** Item 8: on `/p/` the unedited path and name follow "What to publish"; hand-typed ones stay. */
    @Test
    fun theScopeMovesTheUneditedPathAndNameOnTheDefaultAddress() {
        val publish = scopedState(StubPublishBackend(now = { now }, seedPublished = false))
        val form = assertNotNull(publish.draft)
        assertEquals("hiki-docs" to "Hiki docs", form.slug to form.site.name)
        publish.setScope(PublishScope.Workspace)
        assertEquals("ontic-labs" to "Ontic Labs", form.slug to form.site.name)
        assertEquals("Every page of the Ontic Labs site goes below it.", publish.sitePathNote(form))
        publish.setScope(PublishScope.Page)
        assertEquals("hiki-docs" to "Hiki docs", form.slug to form.site.name, "switching back restores the page's suggestion")
        assertEquals("Every page of the site goes below it.", publish.sitePathNote(form))
        publish.setSlug("guide")
        form.site.name = "Guide"
        form.site.nameEdited = true
        publish.setScope(PublishScope.Workspace)
        assertEquals("guide" to "Guide", form.slug to form.site.name, "typed by hand: kept")
    }

    /** Item 8 on a custom address: the bare host when free, else the scope's path. */
    @Test
    fun theScopeMovesTheUneditedPathOnACustomAddress() {
        val backend = backend(seedPublished = false)
        backend.grantAddress("a4", "w-stub")
        val publish = scopedState(backend)
        val form = assertNotNull(publish.draft)
        assertEquals("a1" to "hiki-docs", form.addressId to form.slug, "docs.onticlabs.io/ is API reference's")
        publish.setScope(PublishScope.Workspace)
        assertEquals("ontic-labs", form.slug, "bare host taken: the workspace's path")
        assertEquals("Site path: docs.onticlabs.io/", publish.sitePathLabel(form))
        assertEquals("Readers open **`https://docs.onticlabs.io/ontic-labs/`** · pages at `https://docs.onticlabs.io/ontic-labs/<page>`", publish.readersLine(form))
        publish.setScope(PublishScope.PageAndSubpages)
        assertEquals("hiki-docs", form.slug)
        publish.pickAddress("a4")
        assertEquals("", form.slug, "wiki.ontic.eu/ is free")
        publish.setScope(PublishScope.Workspace)
        assertEquals("", form.slug, "free bare host: kept for the workspace too")
        assertEquals("Ontic Labs", form.site.name)
        publish.setPath("labs")
        publish.setScope(PublishScope.Page)
        assertEquals("labs", form.slug, "typed by hand: kept")
    }

    /** Item 9: "Open Hiki docs" on a covered page goes to the root and its Publish tab; item 10's note says where to unpublish. */
    @Test
    fun aCoveredPageOpensItsRootsPublishTabAndSaysWhereToUnpublish() {
        val backend = backend()
        runBlocking { backend.publishTab("p-docs") }
        backend.coveredPages["p-start"] = "p-docs" to "Hiki docs"
        val host = Host()
        val publish = publishState(backend, host, pageId = "p-start")
        assertEquals("Open Hiki docs", publish.openRootLabel)
        publish.openRoot()
        assertEquals(listOf("p-docs"), host.openedPublishing)
        assertEquals(
            "Publishing is set on **Hiki docs** and covers its subpages. To update or unpublish it, open **Hiki docs** (Publish tab) or Workspace settings → Public site.",
            publish.coveredNote,
        )
    }

    /** Item 10: a site's page in Public site unpublishes it (whoever manages it), with the Publish tab's confirmation. */
    @Test
    fun publicSiteUnpublishesASiteItsManagersManage() = runBlocking {
        val backend = backend()
        backend.publishTab("p-docs")
        val snackbars = mutableListOf<String>()
        val state = PublicSiteState(
            backend, scope, "Ontic Labs", "Ontic",
            object : PublicSiteHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
                    snackbars += message
                    return false
                }
                override fun openSite(publicationId: String) {}
            },
        )
        state.reload()
        state.loadPages("pub-p-docs")
        val site = assertNotNull(state.site("pub-p-docs"))
        assertTrue(state.mayUnpublish(site))
        state.askUnpublish(site)
        assertEquals(site, state.unpublishing)
        state.confirmUnpublish()
        assertNull(state.unpublishing)
        assertFalse(assertNotNull(state.site("pub-p-docs")).published)
        assertEquals(listOf("Unpublished"), snackbars)
        val readOnly = backend(role = PublishRole.ReadOnly)
        readOnly.publishTab("p-docs")
        val readerState = PublicSiteState(readOnly, scope, "Ontic Labs", null, object : PublicSiteHost {
            override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean = false
            override fun openSite(publicationId: String) {}
        })
        readerState.reload()
        readerState.loadPages("pub-p-docs")
        assertFalse(readerState.mayUnpublish(assertNotNull(readerState.site("pub-p-docs"))), "Can edit: no Unpublish")
    }

    /** Item 12: behind a private http development origin, custom addresses are http with its port. */
    @Test
    fun aDevelopmentServersCustomAddressesKeepItsPort() {
        val publish = publishState(StubPublishBackend(now = { now }, seedPublished = false, customAddresses = true, scheme = "http", publicOrigin = "http://localhost:18760"))
        assertEquals("http://docs.onticlabs.io:18760/one/", publish.siteUrl("a1", "one"))
        assertEquals("docs.onticlabs.io:18760/", publish.prefixOf("a1"))
        assertEquals("http://hronopik.de/p/one/", publish.siteUrl(null, "one"))
    }

    /** Item 13: an Owner or Admin sees the Ready addresses nobody has yet, with the way to grant them. */
    @Test
    fun ungrantedAddressesAreNamedForThoseWhoGrant() {
        val host = Host()
        val url = "https://hiki.test/admin/publishing/addresses"
        val publish = publishState(StubPublishBackend(now = { now }, seedPublished = false, customAddresses = true, organizationAddressesUrl = url), host)
        assertEquals("`wiki.ontic.eu` isn’t granted to a workspace yet", publish.ungrantedAddressText)
        publish.openOrganizationAddresses()
        assertEquals(listOf(url), host.openedAddresses)
        assertNull(publishState(backend(seedPublished = false)).ungrantedAddressText, "anyone else: nothing")
    }

    @Test
    fun canEditReadsPageAddresses() {
        val publish = publishState(backend(role = PublishRole.ReadOnly))
        val editor = publish.pageAddresses
        assertEquals(false, editor.pages?.editable)
        editor.startEdit(assertNotNull(editor.pageOf("p-start")))
        assertNull(editor.editingPageId)
    }

    @Test
    fun losingTheAddressTakesItsSitesOfflineAndPublishAgainStartsThere() = runBlocking {
        val backend = backend(seedPublished = false)
        val publish = publishState(backend)
        publish.setPath("one")
        publish.publish(embedsConfirmed = true)
        val offline = (backend.grantAddress("a1", "w-research") as ShareCall.Ok).value
        assertEquals(listOf("API reference", "Changelog", "SDK guide", "Hiki docs").sorted(), offline.map { it.title }.sorted())
        publish.reload()
        val publication = assertNotNull(publish.tab?.publication)
        assertNull(publication.liveVersionId)
        assertEquals("docs.onticlabs.io", publication.offline?.host)
        assertFalse(publish.choosesAddress, "the workspace has no address any more")
        // Granted again: Publish again starts on the lost address and path.
        backend.grantAddress("a1", "w-stub")
        publish.reload()
        publish.startForm()
        val form = assertNotNull(publish.draft)
        assertEquals("a1", form.addressId)
        assertEquals("one", form.slug)
    }

    @Test
    fun publicSiteListsSitesByAddressWithTheirVersionSpelledOut() = runBlocking {
        val backend = backend()
        backend.publishTab("p-docs") // seeds the mockup's Hiki docs on /p/
        val opened = mutableListOf<Pair<String?, Boolean>>()
        val state = PublicSiteState(
            backend, scope, "Ontic Labs", "Ontic",
            object : PublicSiteHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean = false
                override fun openSite(publicationId: String) {}
                override fun openPublishing(pageId: String?, wholeWorkspace: Boolean) {
                    opened += pageId to wholeWorkspace
                }
            },
        )
        state.reload()
        assertEquals(listOf("API reference", "Changelog", "SDK guide"), state.sitesOn("a1").map { it.title })
        assertEquals(listOf("Hiki docs"), state.sitesOn(null).map { it.title })
        assertEquals(listOf("Field notes"), state.offlineSites.map { it.title })
        val api = state.sitesOn("a1").first()
        assertEquals("docs.onticlabs.io/", api.siteBase)
        assertTrue(state.versionText(api).startsWith("Version 4.1 · published "))
        assertEquals("Where Ontic Labs publishes its sites. Ontic’s Owners and Admins grant the addresses.", state.subtitle)
        assertTrue(state.showsWholeWorkspace)
        assertEquals("docs.onticlabs.io", state.startingAddress)
        state.publishWholeWorkspace()
        assertEquals(listOf<Pair<String?, Boolean>>(null to true), opened)
        state.loadPages(api.publicationId)
        assertEquals(4, state.pageAddresses.pages?.pages?.size)
        state.query = "auth"
        assertEquals(listOf("Authentication"), state.matchingPages().map { it.title })
    }

    @Test
    fun aWorkspaceWithoutAnAddressPublishesAtTheDefaultOne() = runBlocking {
        val state = PublicSiteState(
            StubPublishBackend(now = { now }), scope, "Ontic Labs", null,
            object : PublicSiteHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean = false
                override fun openSite(publicationId: String) {}
            },
        )
        state.reload()
        assertEquals("Ontic Labs publishes at hronopik.de/p/. The organization’s Owners and Admins can grant it an address of its own.", state.subtitle)
        assertEquals("hronopik.de/p/", state.startingAddress)
    }

    @Test
    fun pathClashTextsAndAddresses() {
        assertEquals("hronopik.de/p/`docs` is taken", pathClashText(PathClash.Taken, "docs", "hronopik.de/p/"))
        assertEquals("science.onticlabs.io/one/", siteBaseOf("science.onticlabs.io", "a2", "one"))
        assertEquals("science.onticlabs.io/", siteBaseOf("science.onticlabs.io", "a2", ""))
        assertEquals("hronopik.de/p/hiki-docs/", siteBaseOf("hronopik.de", null, "hiki-docs"))
        assertEquals("lentil-soup", io.hiki.app.publish.addressFromTitle("Lentil soup!"))
        assertEquals("uber-uns", io.hiki.app.publish.addressFromTitle("Über uns"))
    }

    @Test
    fun publicSitePagesAreOneLevelUnderPublicSite() {
        val controller = SettingsController()
        val pages = SettingsDestination.WorkspacePublicSitePages("pub-api")
        controller.open(pages)
        assertEquals(SettingsDestination.WorkspaceSharing, pages.area)
        assertEquals(SettingsDestination.WorkspaceSharing, SettingsDestination.WorkspacePublicSite.area)
        controller.back()
        assertEquals(SettingsDestination.WorkspacePublicSite, controller.destination)
        controller.back()
        assertEquals(SettingsDestination.WorkspaceSharing, controller.destination)
    }

    @Test
    fun theWholeWorkspaceStartScopeIsUsedByTheFirstForm() {
        val publish = SharePublishState(backend(seedPublished = false), "p-docs", "Hiki docs", Host(), scope, now = { now }, slugCheckDelayMillis = 0)
        publish.startScope = PublishScope.Workspace
        publish.ensureLoaded()
        assertEquals(PublishScope.Workspace, publish.draft?.scope)
    }
}
