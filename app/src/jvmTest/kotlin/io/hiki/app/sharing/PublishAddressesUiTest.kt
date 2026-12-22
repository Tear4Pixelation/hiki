package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.theme.HikiTheme
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.publish.StubPublishBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Custom addresses and page addresses on screen (docs/publish.md §11): the Publish tab's Address dropdown, Path field
 * and this page's address, and Workspace settings → Public site, over the TEMPORARY StubPublishBackend's mockup seed.
 */
@OptIn(ExperimentalTestApi::class)
class PublishAddressesUiTest {
    private val now = StubShareBackend.NOW
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun dialogState(publishBackend: StubPublishBackend): ShareDialogState =
        ShareDialogState(
            backend = StubShareBackend(),
            page = budgetPage,
            host = RecordingShareHost(),
            scope = scope,
            titleOf = stubTitles::get,
            now = { now },
            publishBackend = publishBackend,
        ).also { it.load() }

    private fun ComposeUiTest.exists(tag: String): Boolean = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theFormPicksAnAddressFromTheDropdownAndNamesAClash() = runDesktopComposeUiTest(width = 1440, height = 1000) {
        val state = dialogState(StubPublishBackend(now = { now }, seedPublished = false, customAddresses = true))
        setContent { ShareDialogForTest(state, dark = false) }
        onNodeWithTag("share-tab-publish").performClick()
        waitForIdle()
        onNodeWithTag("publish-address-picker").assertTextContains("docs.onticlabs.io", substring = true)
        assertTrue(exists("publish-address-last-used"), "Last used in the workspace")
        onNodeWithTag("publish-path").performTextReplacement("changelog")
        waitForIdle()
        // The path is checked 300 ms after typing.
        waitUntil(timeoutMillis = 5_000) { onAllNodes(androidx.compose.ui.test.hasText("changelog is already the address of the site Changelog", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("publish-address-picker").performClick()
        waitForIdle()
        assertTrue(exists("publish-address-menu"))
        onNodeWithTag("publish-address-default", useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithTag("publish-address-picker").assertTextContains("hronopik.de/p/", substring = true)
        onNodeWithText("Readers open https://hronopik.de/p/changelog/", substring = true, useUnmergedTree = true).assertExists()
    }

    @Test
    fun thePublishedSiteShowsThisPagesAddressAndTheOthersRow() = runDesktopComposeUiTest(width = 1440, height = 1000) {
        val state = dialogState(StubPublishBackend(now = { now }, customAddresses = true))
        setContent { ShareDialogForTest(state, dark = false) }
        onNodeWithTag("share-tab-publish").performClick()
        waitForIdle()
        assertTrue(exists("publish-page-address"))
        onNodeWithText("7 more published pages", substring = true, useUnmergedTree = true).assertExists()
    }

    /** The first-publish form: Address and Path right under "What to publish"; `/p/` with the server's own scheme. */
    @Test
    fun theFormPutsTheAddressAboveTheVersionWithTheServersScheme() = runDesktopComposeUiTest(width = 1440, height = 1000) {
        val state = dialogState(StubPublishBackend(now = { now }, seedPublished = false, customAddresses = true, scheme = "http"))
        setContent { ShareDialogForTest(state, dark = false) }
        onNodeWithTag("share-tab-publish").performClick()
        waitForIdle()
        val addressTop = onNodeWithTag("publish-address-picker").fetchSemanticsNode().positionInRoot.y
        val pathTop = onNodeWithTag("publish-path").fetchSemanticsNode().positionInRoot.y
        val versionTop = onNodeWithTag("publish-label").fetchSemanticsNode().positionInRoot.y
        assertTrue(addressTop < versionTop && pathTop < versionTop, "Address $addressTop and Path $pathTop above Version $versionTop")
        onNodeWithTag("publish-address-picker").performClick()
        waitForIdle()
        onNodeWithTag("publish-address-default", useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithText("Readers open http://hronopik.de/p/hiki-docs/", substring = true, useUnmergedTree = true).assertExists()
        assertFalse(exists("publish-address-last-used"), "no line about another address")
        assertTrue(onAllNodes(androidx.compose.ui.test.hasText("Nothing published at", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    /** A published site's Address row: Change opens the update form at the address dropdown and Path field. */
    @Test
    fun aPublishedSitesAddressRowChangesItWithTheNextUpdate() = runDesktopComposeUiTest(width = 1440, height = 1000) {
        val state = dialogState(StubPublishBackend(now = { now }, customAddresses = true))
        setContent { ShareDialogForTest(state, dark = false) }
        onNodeWithTag("share-tab-publish").performClick()
        waitForIdle()
        onNodeWithText("Change moves the site with the next update", substring = true, useUnmergedTree = true).assertExists()
        onNodeWithTag("publish-address-change", useUnmergedTree = true).performClick()
        waitForIdle()
        assertTrue(exists("publish-form") && exists("publish-address-picker") && exists("publish-path"))
        onNodeWithText("Publish an update", useUnmergedTree = true).assertExists()
    }

    /** People and links on a page a published site covers: "Published with" its site, leading to the Publish tab. */
    @Test
    fun aCoveredPagesLinksRowSaysItIsPublishedWithItsSite() = runDesktopComposeUiTest(width = 1440, height = 1000) {
        val backend = StubPublishBackend(now = { now }, customAddresses = true)
        runBlocking { backend.publishTab("p-docs") }
        backend.coveredPages[budgetPage.pageId] = "p-docs" to "Hiki docs"
        val state = dialogState(backend)
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        onNodeWithTag("share-published-row").assertTextContains("Published with Hiki docs · v2.3", substring = true)
        onNodeWithTag("share-published-row").performClick()
        waitForIdle()
        assertEquals(ShareTab.Publish, state.tab)
    }

    /** Public site's "Manage addresses" names where it leads and opens it. */
    @Test
    fun manageAddressesSaysItOpensTheOrganizationsAddresses() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val opened = mutableListOf<String>()
        val state = PublicSiteState(
            StubPublishBackend(now = { now }, customAddresses = true), scope, "Ontic Labs", "Ontic",
            object : PublicSiteHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean = false
                override fun openSite(publicationId: String) {}
                override val organizationAddressesUrl: String get() = "https://hiki.test/admin/publishing/addresses"
                override fun openOrganizationAddresses() {
                    opened += "addresses"
                }
            },
        )
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).verticalScroll(rememberScrollState())) {
                        PublicSitePage(state, compact = false)
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithTag("public-site-manage-addresses").assertTextContains("Organization settings → Addresses, in your browser", substring = true)
        onNodeWithTag("public-site-manage-addresses").performClick()
        assertEquals(listOf("addresses"), opened)
    }

    @Test
    fun withoutAnAddressTheFormKeepsTheDefaultAddressRow() = runDesktopComposeUiTest(width = 1440, height = 1000) {
        val state = dialogState(StubPublishBackend(now = { now }, seedPublished = false))
        setContent { ShareDialogForTest(state, dark = false) }
        onNodeWithTag("share-tab-publish").performClick()
        waitForIdle()
        assertTrue(exists("publish-address") && !exists("publish-address-picker") && !exists("publish-page-address"))
    }

    @Test
    fun publicSiteListsTheAddressesAndOpensASitesPages() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val backend = StubPublishBackend(now = { now }, customAddresses = true)
        runBlocking { backend.publishTab("p-docs") }
        val opened = mutableListOf<String>()
        val state = PublicSiteState(
            backend, scope, "Ontic Labs", "Ontic",
            object : PublicSiteHost {
                override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean = false
                override fun openSite(publicationId: String) {
                    opened += publicationId
                }
            },
        )
        var shownSite by androidx.compose.runtime.mutableStateOf<String?>(null)
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).verticalScroll(rememberScrollState())) {
                        val site = shownSite
                        if (site == null) PublicSitePage(state, compact = false) else PublicSitePagesPage(state, site, compact = false)
                    }
                }
            }
        }
        waitForIdle()
        assertTrue(exists("public-site-whole"), "Publish the whole workspace for Admins")
        assertTrue(exists("public-site-address-a1") && exists("public-site-default") && exists("public-site-offline"))
        onNodeWithTag("public-site-site-pub-api").assertTextContains("https://docs.onticlabs.io/", substring = true)
        onNodeWithTag("public-site-site-pub-api").performClick()
        assertEquals(listOf("pub-api"), opened)
        shownSite = "pub-api"
        waitForIdle()
        assertTrue(exists("public-site-pages-list"))
        onNodeWithText("https://docs.onticlabs.io/authentication", substring = true, useUnmergedTree = true).assertExists()
        onNodeWithTag("page-address-edit-p-pub-api-1").performClick()
        waitForIdle()
        assertTrue(exists("page-address-field"))
    }
}
